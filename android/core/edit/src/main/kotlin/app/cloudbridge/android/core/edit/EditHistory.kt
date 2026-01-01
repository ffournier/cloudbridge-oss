// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.edit

/**
 * Undo/redo for the editor. Immutable: every operation returns a new history. A slider drag is one step: call
 * [preview] while dragging (replaces the current state without recording) and [commit] when the drag ends.
 */
data class EditHistory<T>(
    private val past: List<T>,
    val current: T,
    private val future: List<T>,
    /** The last committed state; [preview] changes [current] but not this. */
    private val committed: T,
    private val limit: Int = DEFAULT_LIMIT,
) {
    val canUndo: Boolean get() = past.isNotEmpty() || current != committed
    val canRedo: Boolean get() = future.isNotEmpty()
    val depth: Int get() = past.size

    /** Shows [value] without creating an undo step (live slider movement). */
    fun preview(value: T): EditHistory<T> = copy(current = value)

    /** Records [value] (or the current preview when null) as a new undo step; clears redo. No-op if unchanged. */
    fun commit(value: T = current): EditHistory<T> {
        if (value == committed) return copy(current = value)
        val nextPast = (past + committed).takeLast(limit)
        return EditHistory(nextPast, value, emptyList(), value, limit)
    }

    fun undo(): EditHistory<T> {
        // An uncommitted preview is discarded first.
        if (current != committed) return copy(current = committed)
        if (past.isEmpty()) return this
        val prev = past.last()
        return EditHistory(past.dropLast(1), prev, listOf(committed) + future, prev, limit)
    }

    fun redo(): EditHistory<T> {
        if (future.isEmpty()) return this
        val next = future.first()
        return EditHistory(past + committed, next, future.drop(1), next, limit)
    }

    companion object {
        const val DEFAULT_LIMIT = 100
        fun <T> of(initial: T, limit: Int = DEFAULT_LIMIT) = EditHistory(emptyList(), initial, emptyList(), initial, limit)
    }
}
