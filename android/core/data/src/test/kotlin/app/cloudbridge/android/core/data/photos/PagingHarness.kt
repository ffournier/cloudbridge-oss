// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.data.photos

import androidx.paging.CombinedLoadStates
import androidx.paging.LoadState
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import app.cloudbridge.android.core.network.model.AssetPage
import app.cloudbridge.android.core.network.model.AssetSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random

/** Consecutive 400 ms pauses over which an end of the list must hold (see `GridHarness.atEndStable`). */
private const val END_STABLE_CHECKS = 3

/**
 * Synthetic hub library with the hub's exact keyset semantics (docs/api-reference.md §3, `hub/cloudbridge_hub/app.py`
 * `list_assets`): order `created_at DESC, id DESC` (UTC `…Z` strings, so text order is time order), a cursor naming
 * the last item of the previous page, `limit + 1` probing for `next_cursor`, tombstoned ids never listed. Also the
 * timeline additions: `start_at` (strictly older than an instant) and `after` (strictly newer than a cursor).
 *
 * All data is synthetic: ids `t0000001…`, generated timestamps, no real library content.
 */
class FakeHub(count: Int, seed: Int = 7, private val idPrefix: String = "t") {
    val items: List<AssetSummary>
    val tombstoned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Every list request, in order: `cursor` / `start_at` / `after` as sent. */
    val requests = CopyOnWriteArrayList<Request>()

    data class Request(val cursor: String?, val startAt: String? = null, val after: String? = null)

    init {
        val rnd = Random(seed)
        var t = Instant.parse("2026-11-27T12:00:00Z")
        val out = ArrayList<AssetSummary>(count)
        for (i in 0 until count) {
            // A few ancient scans at the very end (the library's oldest items are dated 1789), otherwise a photo every
            // ~2 h on average, with bursts that share one second (ties exercise the id tie-break).
            t = when {
                i == count - 3 -> Instant.parse("1789-07-14T10:00:00Z")
                i > count - 3 -> t
                rnd.nextInt(10) == 0 -> t
                else -> t.minus(rnd.nextLong(1, 14_000), ChronoUnit.SECONDS)
            }
            val id = idPrefix + ((i.toLong() * 7_919L) % 1_000_003L).toString().padStart(7, '0')
            out += AssetSummary(id = id, createdAt = t.toString(), mediaType = "image", width = 4, height = 3, hasThumb = true)
        }
        items = out.sortedWith(ORDER)
    }

    fun visible(): List<AssetSummary> = items.filterNot { it.id in tombstoned }

    /** The mediator's view of the hub (what PhotosRepository.fetchPage sends). */
    fun fetch(request: PageRequest, limit: Int): AssetPage = when (request) {
        is PageRequest.Top -> request.startAt?.let { pageStartAt(it, limit) } ?: page(null, limit)
        is PageRequest.Older -> page(request.cursor, limit)
        is PageRequest.Newer -> pageAfter(request.after, limit)
    }

    /** Index of the first item strictly older than ([createdAt], [id]) in [items]. */
    private fun firstOlder(createdAt: String, id: String): Int {
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val m = items[mid]
            val newerOrSame = m.createdAt > createdAt || (m.createdAt == createdAt && m.id >= id)
            if (newerOrSame) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun page(cursor: String?, limit: Int): AssetPage {
        requests += Request(cursor)
        val start = cursor?.let { decode(it).let { (c, i) -> firstOlder(c, i) } } ?: 0
        return olderFrom(start, limit)
    }

    /** `start_at`: items with `created_at < startAt`, newest first, plus `prev_cursor` when newer items exist. */
    fun pageStartAt(startAt: String, limit: Int): AssetPage {
        requests += Request(null, startAt = startAt)
        // created_at < startAt: skip every item whose created_at >= startAt.
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (items[mid].createdAt >= startAt) lo = mid + 1 else hi = mid
        }
        val page = olderFrom(lo, limit)
        val first = page.items.firstOrNull()
        val newerExists = (0 until lo).any { items[it].id !in tombstoned }
        return page.copy(prevCursor = if (first != null && newerExists) encode(first) else null)
    }

    /** `after`: the [limit] items immediately newer than the cursor, newest first, with `prev_cursor` to go on. */
    fun pageAfter(after: String, limit: Int): AssetPage {
        requests += Request(null, after = after)
        val (c, i) = decode(after)
        // Items strictly newer than the cursor are items[0 until firstNewerOrSameEnd).
        var end = firstOlder(c, i)
        // Exclude the cursor item itself (it is "same", which firstOlder counts as newer-or-same).
        while (end > 0 && items[end - 1].createdAt == c && items[end - 1].id == i) end--
        val picked = ArrayList<AssetSummary>()
        var k = end - 1
        while (k >= 0 && picked.size < limit + 1) {
            if (items[k].id !in tombstoned) picked += items[k]
            k--
        }
        val more = picked.size > limit
        val chunk = picked.take(limit).reversed()
        return AssetPage(items = chunk, nextCursor = null, prevCursor = if (more && chunk.isNotEmpty()) encode(chunk.first()) else null)
    }

    private fun olderFrom(start: Int, limit: Int): AssetPage {
        val out = ArrayList<AssetSummary>(limit + 1)
        var k = start
        while (k < items.size && out.size < limit + 1) {
            if (items[k].id !in tombstoned) out += items[k]
            k++
        }
        val more = out.size > limit
        val page = out.take(limit)
        return AssetPage(items = page, nextCursor = if (more && page.isNotEmpty()) encode(page.last()) else null)
    }

    companion object {
        val ORDER: Comparator<AssetSummary> = compareByDescending<AssetSummary> { it.createdAt }.thenByDescending { it.id }
        fun encode(s: AssetSummary): String = "${s.createdAt}|${s.id}"
        fun decode(cursor: String): Pair<String, String> = cursor.split('|').let { it[0] to it[1] }
    }
}

/**
 * Drives a PagingData flow exactly as `LazyPagingItems` does: one presenter, `collectLatest` over generations, and
 * `get(i)` (which sends the access hint that makes Paging prefetch) for every item the grid composes. A real
 * single-thread "main" dispatcher, real Room executors; nothing is mocked.
 */
class GridHarness<T : Any>(
    flow: Flow<PagingData<T>>,
    /** When given, the production stall watchdog runs exactly as the grid runs it ([PagingStall.watch]). */
    invalidate: (() -> Unit)? = null,
    /** What the grid reports as the item at its top (PhotosRoute → AssetPager.setVisible). */
    private val onVisible: (T) -> Unit = {},
    private val keyOf: (T) -> String,
) : AutoCloseable {
    private val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").apply { isDaemon = true } }
    val main = mainExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)

    val presenter = object : PagingDataPresenter<T>(main) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<T>) = Unit
    }

    private val job: Job = scope.launch { flow.collectLatest { presenter.collectFrom(it) } }

    init {
        if (invalidate != null) scope.launch { PagingStall.watch(presenter.loadStateFlow.filterNotNull(), invalidate = invalidate) }
    }

    /** Largest presented list seen so far (memory bound check). */
    @Volatile var maxPresented = 0
        private set

    suspend fun snapshot(): List<T> = withContext(main) {
        presenter.snapshot().items.also { maxPresented = maxOf(maxPresented, it.size) }
    }

    suspend fun loadStates(): CombinedLoadStates? = withContext(main) { presenter.loadStateFlow.value }

    /**
     * What the grid does while composing the visible cells. [range] indexes the loaded items of [snapshot]; with
     * placeholders the presenter's index is offset by the placeholders before them.
     */
    suspend fun compose(range: IntRange) = withContext(main) {
        val before = presenter.snapshot().placeholdersBefore
        val size = presenter.size
        for (i in range) if (i + before in 0 until size) presenter[i + before]
    }

    /** Composes presenter positions directly (placeholders included). */
    suspend fun composeAbsolute(range: IntRange) = withContext(main) {
        val size = presenter.size
        for (i in range) if (i in 0 until size) presenter[i]
    }

    suspend fun refresh() = withContext(main) { presenter.refresh() }

    suspend fun retry() = withContext(main) { presenter.retry() }

    /** Key of the item at the top of the viewport (what the grid reports), or null before the first composition. */
    @Volatile private var visibleKey: String? = null

    /**
     * Waits until no load is running (source and mediator) and something was presented. Meanwhile the grid keeps
     * showing its viewport (the visible item, or the top), as a real grid does while it waits.
     */
    suspend fun awaitIdle(timeoutMs: Long = 30_000, window: Int = 60) = withTimeout(timeoutMs) {
        while (true) {
            val snap = snapshot()
            if (snap.isNotEmpty()) {
                val key = visibleKey?.takeIf { k -> snap.any { keyOf(it) == k } }
                val start = viewStart(snap, key, window)
                compose(start until start + window)
            }
            val ls = loadStates()
            if (ls != null && !ls.isLoading() && presenter.size >= 0) {
                delay(20)
                val again = loadStates()
                if (again != null && !again.isLoading()) return@withTimeout
            }
            delay(5)
        }
    }

    data class ScrollResult<T>(val order: List<T>, val reachedEnd: Boolean, val windows: Int)

    /**
     * Flings through the list towards the end like a user: the grid shows [window] cells, moves by [step] cells, and
     * whenever it is at the end of what is loaded, keeps composing the visible cells (as recomposition on every
     * page update does) until more items arrive or the end of pagination is reported. The visible range is tracked
     * by item key, as LazyGrid does, so dropped pages (maxSize) never make it skip or repeat.
     *
     * [onWindow] sees every snapshot (for per-step invariants); [stopWhen] stops early.
     */
    suspend fun scrollToEnd(
        window: Int = 60,
        step: Int = 45,
        timeoutPerWaitMs: Long = 30_000,
        startKey: String? = null,
        onWindow: (List<T>) -> Unit = {},
        stopWhen: (List<T>) -> Boolean = { false },
    ): ScrollResult<T> {
        val seen = HashSet<String>()
        val order = ArrayList<T>()
        var anchor: String? = startKey
        var windows = 0
        while (true) {
            var snap = snapshot()
            var start = viewStart(snap, anchor, window)
            compose(start until start + window)
            snap = snapshot()
            start = viewStart(snap, anchor, window)
            anchor = snap.getOrNull(start)?.let(keyOf)
            val end = minOf(start + window, snap.size)
            for (i in start until end) {
                val item = snap[i]
                if (seen.add(keyOf(item))) order += item
            }
            onWindow(snap)
            windows++
            if (stopWhen(snap)) return ScrollResult(order, reachedEnd = false, windows = windows)
            if (end >= snap.size) {
                // At the end of the loaded items: wait for more, re-composing on every page update.
                val lastKey = snap.lastOrNull()?.let(keyOf)
                val grew = withTimeout(timeoutPerWaitMs) {
                    var lastSnap = snap
                    while (true) {
                        val s = snapshot()
                        if (s.lastOrNull()?.let(keyOf) != lastKey) return@withTimeout true
                        val ls = loadStates()
                        val append = ls?.append
                        if (append is LoadState.Error) throw AssertionError("append failed", append.error)
                        if (atEnd(ls) { it.append } && atEndStable { it.append }) {
                            return@withTimeout false
                        }
                        if (s !== lastSnap) {
                            lastSnap = s
                            val a = anchor?.let { k -> s.indexOfFirst { keyOf(it) == k } } ?: 0
                            if (a >= 0) compose(a until a + window)
                        }
                        delay(2)
                    }
                    @Suppress("UNREACHABLE_CODE") false
                }
                if (!grew) return ScrollResult(order, reachedEnd = true, windows = windows)
            }
            val next = snapshot()
            val idx = viewStart(next, anchor, window)
            anchor = keyOf(next[minOf(idx + step, next.size - 1)])
        }
    }

    /** Both the mediator and the presented source report the end of [side], and nothing is loading. */
    private fun atEnd(ls: CombinedLoadStates?, side: (androidx.paging.LoadStates) -> LoadState): Boolean {
        if (ls == null || ls.isLoading()) return false
        val mediatorDone = ls.mediator?.let { side(it).endOfPaginationReached } ?: true
        return mediatorDone && side(ls.source).endOfPaginationReached
    }

    /**
     * The end must still hold, with the same last/first item, after a pause: right after the mediator's last page is
     * saved, the old generation (already at its end) is still presented until the new one arrives. On a loaded CI
     * machine that hand-over can take longer than one pause, so the end must hold over [END_STABLE_CHECKS]
     * consecutive pauses (a single 400 ms pause made `filterSwitch_…` stop 34 items early under CPU load).
     */
    private suspend fun atEndStable(side: (androidx.paging.LoadStates) -> LoadState): Boolean {
        repeat(END_STABLE_CHECKS) { if (!atEndStableOnce(side)) return false }
        return true
    }

    private suspend fun atEndStableOnce(side: (androidx.paging.LoadStates) -> LoadState): Boolean {
        val before = snapshot().let { it.firstOrNull()?.let(keyOf) to it.lastOrNull()?.let(keyOf) }
        delay(400)
        val after = snapshot().let { it.firstOrNull()?.let(keyOf) to it.lastOrNull()?.let(keyOf) }
        return before == after && atEnd(loadStates(), side)
    }

    /**
     * Index of the first visible cell: where [anchor] is now (LazyGrid keeps the first visible item by key), clamped
     * so the viewport is full when the list is shorter than the remaining space (a grid can't scroll past its end).
     * Losing the anchor would be a visible jump on the phone, so it fails the test.
     */
    private fun viewStart(snap: List<T>, anchor: String?, window: Int): Int {
        val idx = if (anchor == null) 0 else snap.indexOfFirst { keyOf(it) == anchor }
        check(idx >= 0) {
            "visible item $anchor vanished from the presented list (size ${snap.size}, " +
                "first ${snap.firstOrNull()?.let(keyOf)}, last ${snap.lastOrNull()?.let(keyOf)})"
        }
        val start = minOf(idx, maxOf(0, snap.size - window))
        snap.getOrNull(start)?.let {
            visibleKey = keyOf(it)
            onVisible(it)
        }
        return start
    }

    /** Scrolls towards the top (PREPEND direction) until the first item is visible and nothing more loads. */
    suspend fun scrollToTop(window: Int = 60, step: Int = 45, startKey: String, timeoutPerWaitMs: Long = 30_000): List<T> {
        val seen = HashSet<String>()
        val order = ArrayList<T>() // newest-last while collecting, reversed at the end
        var anchor = startKey
        while (true) {
            var snap = snapshot()
            var start = viewStart(snap, anchor, window)
            compose(start until start + window)
            snap = snapshot()
            start = viewStart(snap, anchor, window)
            anchor = keyOf(snap[start])
            for (i in minOf(start + window, snap.size) - 1 downTo start) {
                if (seen.add(keyOf(snap[i]))) order += snap[i]
            }
            if (start == 0) {
                val firstKey = keyOf(snap.first())
                val grew = withTimeout(timeoutPerWaitMs) {
                    var lastSnap = snap
                    while (true) {
                        val s = snapshot()
                        if (keyOf(s.first()) != firstKey) return@withTimeout true
                        val ls = loadStates()
                        val prepend = ls?.prepend
                        if (prepend is LoadState.Error) throw AssertionError("prepend failed", prepend.error)
                        if (atEnd(ls) { it.prepend } && atEndStable { it.prepend }) {
                            return@withTimeout false
                        }
                        if (s !== lastSnap) {
                            lastSnap = s
                            val a = s.indexOfFirst { keyOf(it) == anchor }
                            if (a >= 0) compose(a until a + window)
                        }
                        delay(2)
                    }
                    @Suppress("UNREACHABLE_CODE") false
                }
                if (!grew) return order.reversed()
            }
            val next = snapshot()
            val idx = viewStart(next, anchor, window)
            anchor = keyOf(next[maxOf(idx - step, 0)])
        }
    }

    override fun close() {
        job.cancel()
        scope.cancel()
        mainExecutor.shutdownNow()
    }
}

private fun CombinedLoadStates.isLoading(): Boolean =
    refresh is LoadState.Loading || append is LoadState.Loading || prepend is LoadState.Loading ||
        source.refresh is LoadState.Loading || source.append is LoadState.Loading || source.prepend is LoadState.Loading ||
        mediator?.refresh is LoadState.Loading || mediator?.append is LoadState.Loading || mediator?.prepend is LoadState.Loading
