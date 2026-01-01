// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.sync

import kotlin.random.Random

/**
 * Exponential backoff with full jitter in the upper half: attempt 1 waits ~[baseMs], each further attempt doubles,
 * capped at [maxMs]. A server `Retry-After` is honoured when longer.
 */
class Backoff(
    private val baseMs: Long = 30_000,
    private val maxMs: Long = 6 * 60 * 60_000L,
    private val random: Random = Random.Default,
) {
    fun ceilingMs(attempt: Int): Long {
        if (attempt <= 0) return 0
        val shift = (attempt - 1).coerceAtMost(30)
        val raw = baseMs shl shift
        return if (raw <= 0 || raw > maxMs) maxMs else raw
    }

    fun delayMs(attempt: Int, retryAfterMs: Long? = null): Long {
        val ceiling = ceilingMs(attempt)
        val jittered = if (ceiling == 0L) 0L else ceiling / 2 + random.nextLong(ceiling / 2 + 1)
        return maxOf(jittered, retryAfterMs ?: 0L)
    }
}
