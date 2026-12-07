// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.photos

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.designsystem.Formats
import app.cloudbridge.android.core.designsystem.SecureSheetProperties
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

/** One month of the library, from the hub's per-month summary (`months` in Room). */
internal data class TimelineMonth(val year: Int, val month: Int, val count: Long)

/**
 * Pure model behind the scrubber and the picker: maps between a month and its position in the library, using the
 * hub's per-month counts (newest first). Positions are fractions of the whole library, so the scrubber represents
 * every photo even though only a window is loaded.
 */
internal class Timeline(months: List<TimelineMonth>) {
    val months: List<TimelineMonth> = months.filter { it.count > 0 }
        .sortedWith(compareByDescending<TimelineMonth> { it.year }.thenByDescending { it.month })
    val total: Long = this.months.sumOf { it.count }
    private val starts: LongArray = LongArray(this.months.size).also { a ->
        var acc = 0L
        this.months.forEachIndexed { i, m -> a[i] = acc; acc += m.count }
    }

    val isEmpty: Boolean get() = months.isEmpty()

    /** The month at [fraction] (0 = newest photo, 1 = oldest). */
    fun monthAt(fraction: Float): TimelineMonth? {
        if (months.isEmpty()) return null
        val target = (fraction.coerceIn(0f, 1f) * total).toLong().coerceAtMost(total - 1)
        var lo = 0
        var hi = months.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= target) lo = mid else hi = mid - 1
        }
        return months[lo]
    }

    /** Where [year]/[month] starts (fraction of the library); months missing from the summary map to the next older one. */
    fun fractionOf(year: Int, month: Int): Float {
        if (total == 0L) return 0f
        val key = year * 12 + month
        val i = months.indexOfFirst { it.year * 12 + it.month <= key }
        return if (i < 0) 1f else starts[i].toFloat() / total
    }

    /** Years newest first, with their photo counts. */
    fun years(): List<Pair<Int, Long>> = months.groupBy { it.year }.map { (y, ms) -> y to ms.sumOf { it.count } }

    fun monthsOf(year: Int): List<TimelineMonth> = months.filter { it.year == year }

    /** Up to [max] year labels with their positions, for the scrubber track. */
    fun yearMarks(max: Int): List<Pair<Int, Float>> {
        val firsts = months.withIndex().filter { (i, m) -> i == 0 || months[i - 1].year != m.year }
            .map { (i, m) -> m.year to starts[i].toFloat() / total.coerceAtLeast(1) }
        if (firsts.size <= max) return firsts
        val step = (firsts.size + max - 1) / max
        return firsts.filterIndexed { i, _ -> i % step == 0 }
    }

    companion object {
        /**
         * Anchor of a jump to [year]/[month]: the first instant of the following month in [zone], so the anchored
         * list (`start_at`, items strictly older) begins with the month's newest photo, matching the grid's headers.
         */
        fun anchorFor(year: Int, month: Int, zone: ZoneId = ZoneId.systemDefault()): Long =
            LocalDate.of(year, month, 1).plusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli()

        fun label(year: Int, month: Int, style: TextStyle = TextStyle.FULL): String =
            "${Month.of(month).getDisplayName(style, Locale.getDefault())} $year"
    }
}

/**
 * Draggable scrubber on the grid's edge. Dragging shows the month under the finger (from the hub's per-month
 * summary); releasing jumps there. The thumb follows the month at the top of the grid ([currentFraction]).
 */
@Composable
internal fun TimelineScrubber(
    timeline: Timeline,
    currentFraction: Float,
    onJump: (TimelineMonth) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (timeline.isEmpty) return
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxHeight().width(TRACK_WIDTH)) {
        val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val thumbFraction = dragFraction ?: currentFraction
        val dragging = dragFraction != null
        Box(
            Modifier.fillMaxHeight().width(TRACK_WIDTH)
                .semantics { contentDescription = "Timeline: drag to jump to a month" }
                .pointerInput(timeline) {
                    detectVerticalDragGestures(
                        onDragStart = { o -> dragFraction = (o.y / heightPx).coerceIn(0f, 1f) },
                        onVerticalDrag = { change, _ ->
                            change.consume()
                            dragFraction = (change.position.y / heightPx).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            dragFraction?.let { f -> timeline.monthAt(f)?.let(onJump) }
                            dragFraction = null
                        },
                        onDragCancel = { dragFraction = null },
                    )
                }
                .pointerInput(timeline) {
                    detectTapGestures { o -> timeline.monthAt((o.y / heightPx).coerceIn(0f, 1f))?.let(onJump) }
                },
        ) {
            if (dragging) {
                timeline.yearMarks(max = 12).forEach { (year, f) ->
                    Text(
                        "$year",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (f * heightPx).roundToInt()) }
                            .padding(end = 4.dp),
                    )
                }
            }
            Box(
                Modifier.align(Alignment.TopEnd)
                    .offset { IntOffset(0, (thumbFraction * (heightPx - with(density) { THUMB_HEIGHT.toPx() })).roundToInt()) }
                    .padding(end = 4.dp)
                    .size(width = 6.dp, height = THUMB_HEIGHT)
                    .background(
                        if (dragging) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        RoundedCornerShape(3.dp),
                    ),
            )
        }
        val shown = dragFraction?.let { timeline.monthAt(it) }
        if (shown != null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                tonalElevation = 3.dp,
                modifier = Modifier.align(Alignment.TopEnd)
                    .offset {
                        IntOffset(
                            -with(density) { (TRACK_WIDTH + 8.dp).roundToPx() },
                            (dragFraction!! * heightPx).roundToInt().coerceAtMost((heightPx - with(density) { 40.dp.toPx() }).roundToInt()),
                        )
                    },
            ) {
                Text(
                    Timeline.label(shown.year, shown.month),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** Year → month picker (years newest first; each opens its months with counts). Uses the secure sheet properties. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun TimelinePickerSheet(timeline: Timeline, onPick: (TimelineMonth) -> Unit, onDismiss: () -> Unit) {
    var openYear by rememberSaveable { mutableStateOf<Int?>(null) }
    ModalBottomSheet(onDismissRequest = onDismiss, properties = SecureSheetProperties) {
        Text("Go to", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        if (timeline.isEmpty) {
            Text(
                "The month summary isn't available yet.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(24.dp),
            )
            return@ModalBottomSheet
        }
        LazyColumn(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            items(timeline.years(), key = { it.first }) { (year, count) ->
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().clickable { openYear = if (openYear == year) null else year }
                            .padding(horizontal = 24.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("$year", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Text("${Formats.count(count)} items", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (openYear == year) {
                        FlowRow(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            timeline.monthsOf(year).forEach { m ->
                                AssistChip(
                                    onClick = { onPick(m) },
                                    label = {
                                        Text("${Month.of(m.month).getDisplayName(TextStyle.SHORT, LocalLocale.current.platformLocale)} · ${Formats.count(m.count)}")
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Shown above the grid while a jump is active. */
@Composable
internal fun JumpBar(year: Int, month: Int, onClear: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "From ${Timeline.label(year, month)}",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onClear) { Text("Back to latest") }
    }
}

private val TRACK_WIDTH = 28.dp
private val THUMB_HEIGHT = 44.dp
