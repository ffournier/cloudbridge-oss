// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import androidx.paging.PagingSource
import androidx.paging.PagingState
import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.findTlsFailure
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.coroutines.cancellation.CancellationException

/** One hidden item, in memory only. [toString] never prints the id. */
class PrivateItem(
    val id: String,
    val createdAtMs: Long?,
    val isVideo: Boolean,
    val width: Int,
    val height: Int,
) {
    override fun toString(): String = "PrivateItem(video=$isVideo)"

    companion object {
        fun from(a: PrivateAsset): PrivateItem = PrivateItem(
            id = a.id,
            createdAtMs = a.createdAt?.let(::parseTime),
            isVideo = a.mediaType == "video",
            width = a.width,
            height = a.height,
        )

        private fun parseTime(s: String): Long? = runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(s).toEpochMilli() }
            .getOrNull()
    }
}

/**
 * The effective private scope shown to the user (the Test mode banner). Only `synthetic` and `all` exist; anything
 * else is treated as the stricter `synthetic` at the start and ignored afterwards. It can only narrow.
 */
object PrivateScope {
    const val SYNTHETIC = "synthetic"
    const val ALL = "all"

    /** The session's starting scope: `all` only if the grant says exactly `all`. */
    fun initial(grantScope: String?): String = if (grantScope == ALL) ALL else SYNTHETIC

    /** [current] after a list response reported [reported]: may go from all to synthetic, never the other way. */
    fun narrow(current: String, reported: String?): String = when {
        current == SYNTHETIC -> SYNTHETIC
        reported == SYNTHETIC -> SYNTHETIC
        else -> current // `all` (or garbage) never widens or changes it
    }
}

/** What the UI should show for a failed private request. */
enum class PrivateErrorKind {
    /** 503 `connector_offline`: the Mac is not connected. Not retried automatically. */
    OFFLINE,
    /** 504 or a socket timeout: the Mac did not answer in time. Retry. */
    TIMEOUT,
    /** 502 `private_unavailable` or another 5xx: the Mac could not read the hidden album. Retry. */
    UNAVAILABLE,
    /** 401/403: the device token is no longer accepted. */
    UNAUTHORIZED,
    /** Hub unreachable. Retry. */
    NETWORK,
    OTHER,
}

/** Carries only the classification: no URL, no id, no body. */
class PrivateLoadException(val kind: PrivateErrorKind) : Exception("Private gallery request failed: $kind")

fun classifyPrivateError(e: Throwable): PrivateErrorKind = when (e) {
    is PrivateLoadException -> e.kind
    is PrivateDeniedException -> when (e.denial) {
        PrivateDenial.MAC_OFFLINE -> PrivateErrorKind.OFFLINE
        else -> PrivateErrorKind.UNAUTHORIZED
    }
    is HubHttpException -> when {
        e.status == 503 && e.code == "connector_offline" -> PrivateErrorKind.OFFLINE
        e.status == 504 -> PrivateErrorKind.TIMEOUT
        e.status == 401 || e.status == 403 -> PrivateErrorKind.UNAUTHORIZED
        e.status >= 500 -> PrivateErrorKind.UNAVAILABLE
        else -> PrivateErrorKind.OTHER
    }
    // A TLS or pin failure is not "hub unreachable, retry", even behind a refused fallback address (findTlsFailure).
    is IOException -> if (e.findTlsFailure() != null) PrivateErrorKind.OTHER
        else if (e is SocketTimeoutException) PrivateErrorKind.TIMEOUT
        else PrivateErrorKind.NETWORK
    else -> PrivateErrorKind.OTHER
}

/**
 * Offset/limit paging straight from the hub relay. Deliberately no RemoteMediator and no Room: pages live only in
 * Paging's in-memory cache, scoped to the unlocked session.
 */
class PrivatePagingSource(
    private val api: PrivateContentApi,
    /** The effective scope the hub reports in each list body (`synthetic` | `all`), for the Test mode banner. */
    private val onScope: (String) -> Unit = {},
) : PagingSource<Int, PrivateItem>() {

    // Always restart from the top: a refresh never resumes from a remembered position.
    override fun getRefreshKey(state: PagingState<Int, PrivateItem>): Int? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, PrivateItem> {
        val offset = params.key ?: 0
        return try {
            val page = api.assets(offset, params.loadSize)
            page.scope?.takeIf { it == PrivateScope.SYNTHETIC || it == PrivateScope.ALL }?.let(onScope)
            val items = page.items.filter { PrivateIds.isValid(it.id) }.map(PrivateItem::from)
            val nextOffset = offset + page.items.size
            val next = if (page.items.isEmpty() || nextOffset >= page.total) null else nextOffset
            LoadResult.Page(data = items, prevKey = null, nextKey = next)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(PrivateLoadException(classifyPrivateError(e)))
        }
    }

    companion object {
        const val PAGE_SIZE = 120
    }
}
