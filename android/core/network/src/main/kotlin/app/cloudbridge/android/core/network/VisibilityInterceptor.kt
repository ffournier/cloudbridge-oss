// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Signals that the device must act on (docs/api-reference.md §5b, device obligations). Implementations must be cheap and
 * non-blocking: they are called on OkHttp threads.
 */
/** Which asset route answered. */
enum class AssetRoute { DETAIL, THUMB, PREVIEW, ORIGINAL }

interface HubAssetEvents {
    /**
     * The hub answered `404` for this ordinary asset id. On detail, preview or original the asset is gone: purge it.
     * On thumb it may simply not be indexed yet: evict that cache key only (review NEW-5).
     */
    fun onAssetNotFound(id: String, route: AssetRoute)

    /** The hub answered `423` on any route: visibility is expired until the next successful verification. */
    fun onVisibilityExpired()
}

/**
 * Observes every response of the pinned client (API calls, Coil thumbnails, Media3 streaming) and reports `404` on
 * an asset route and any `423`. It never changes the request or the response.
 */
class VisibilityInterceptor(private val events: HubAssetEvents) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        when (response.code) {
            VisibilityExpiredException.STATUS -> runCatching { events.onVisibilityExpired() }
            404 -> assetRouteOf(response.request.url)?.let { (id, route) -> runCatching { events.onAssetNotFound(id, route) } }
        }
        return response
    }

    companion object {
        private val MEDIA_SUFFIXES = mapOf("thumb" to AssetRoute.THUMB, "preview" to AssetRoute.PREVIEW, "original" to AssetRoute.ORIGINAL)
        private val NOT_IDS = setOf("summary", "revoked")

        /** `/api/v1/assets/{id}` or `/api/v1/assets/{id}/(thumb|preview|original)`; null for any other path. */
        fun assetRouteOf(url: HttpUrl): Pair<String, AssetRoute>? {
            val s = url.pathSegments
            if (s.size !in 4..5 || s[0] != "api" || s[1] != "v1" || s[2] != "assets") return null
            val route = if (s.size == 5) MEDIA_SUFFIXES[s[4]] ?: return null else AssetRoute.DETAIL
            val id = s[3]
            if (id in NOT_IDS || !HubIds.isValid(id)) return null
            return id to route
        }
    }
}
