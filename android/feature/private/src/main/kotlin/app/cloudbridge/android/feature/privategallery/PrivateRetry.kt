// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.privategallery

import app.cloudbridge.android.core.network.HubHttpException
import app.cloudbridge.android.core.network.findTlsFailure
import kotlinx.coroutines.delay
import java.io.IOException
import java.net.ProtocolException
import javax.net.ssl.SSLException
import kotlin.random.Random

/**
 * Retries a private thumbnail/preview request a few times with exponential backoff when the failure is transient:
 * `503 busy` (the hub relay or the Mac's private job queue was full), `504 timeout`, `429`, or a transport error.
 *
 * It never retries a denial ([PrivateDeniedException]: 401/403/423/`503 connector_offline` lock the gallery at once),
 * a protocol violation, a TLS/pinning failure, or any other status. Nothing is persisted: a retry only re-issues the
 * same in-memory request through the same session-bound client, which re-checks the grant before every call.
 */
internal class PrivateRetry(
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val baseDelayMs: Long = BASE_DELAY_MS,
    private val maxDelayMs: Long = MAX_DELAY_MS,
    private val random: Random = Random.Default,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun <T> run(block: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: Exception) {
                if (attempt >= maxAttempts || !isRetryable(e)) throw e
                sleep(delayMs(attempt, (e as? HubHttpException)?.retryAfterSeconds))
                attempt++
            }
        }
    }

    /** Backoff after the [attempt]-th failure: base·2^(attempt-1) with up to 25 % jitter, at least the hub's
     *  `Retry-After` (capped at [MAX_RETRY_AFTER_S]), never above [maxDelayMs]. */
    internal fun delayMs(attempt: Int, retryAfterSeconds: Long?): Long {
        val backoff = (baseDelayMs shl (attempt - 1).coerceIn(0, 16)).coerceAtMost(maxDelayMs)
        val jittered = backoff + random.nextLong(backoff / 4 + 1)
        val hinted = (retryAfterSeconds ?: 0L).coerceIn(0L, MAX_RETRY_AFTER_S) * 1000L
        return maxOf(jittered, hinted).coerceAtMost(maxDelayMs)
    }

    companion object {
        const val MAX_ATTEMPTS = 4
        const val BASE_DELAY_MS = 400L
        const val MAX_DELAY_MS = 3_000L
        const val MAX_RETRY_AFTER_S = 3L

        fun isRetryable(e: Throwable): Boolean = when (e) {
            is PrivateDeniedException -> false
            is HubHttpException -> e.status == 503 || e.status == 504 || e.status == 429
            is ProtocolException, is SSLException -> false
            // A pin or certificate failure on one address can surface as "connection refused" from another
            // (findTlsFailure). It is never retried.
            is IOException -> e.findTlsFailure() == null
            else -> false
        }
    }
}
