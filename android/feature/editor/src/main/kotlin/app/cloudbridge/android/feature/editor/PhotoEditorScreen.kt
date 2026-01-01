// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.editor

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Flip
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.window.core.layout.WindowWidthSizeClass
import app.cloudbridge.android.core.data.photos.MediaLoad
import app.cloudbridge.android.core.designsystem.SecureDialogProperties
import app.cloudbridge.android.core.designsystem.SecurePopupProperties
import app.cloudbridge.android.core.edit.Adjustment
import app.cloudbridge.android.core.edit.AspectRatio
import app.cloudbridge.android.core.edit.BuiltInLuts
import app.cloudbridge.android.core.edit.EditSession
import app.cloudbridge.android.core.edit.GeometryPlan
import app.cloudbridge.android.core.edit.Ranges
import java.util.Locale
import kotlin.math.abs

private enum class Tool(val label: String) { ADJUST("Adjust"), CROP("Crop"), FILTERS("Filters") }

@Composable
internal fun PhotoEditorScreen(assetId: String, deps: EditorDependencies, onClose: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val vm: PhotoEditorViewModel = viewModel(
        key = "photo-editor:$assetId",
        factory = viewModelFactory { initializer { PhotoEditorViewModel(appContext, assetId, deps) } },
    )
    val load by vm.load.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    val save by vm.save.collectAsStateWithLifecycle()
    var confirmDiscard by remember { mutableStateOf(false) }
    var savedSinceEdit by remember { mutableStateOf<Any?>(null) }
    val requestClose = {
        val s = session
        if (s != null && s.isEdited && savedSinceEdit != s.recipe) confirmDiscard = true else onClose()
    }
    androidx.activity.compose.BackHandler(onBack = requestClose)
    LaunchedEffect(save) { (save as? SaveState.Saved)?.let { savedSinceEdit = session?.recipe } }

    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        when (val l = load) {
            is LoadState.Loading -> LoadingState(l.load, onClose)
            is LoadState.Failed -> FailedState(l.message, onClose)
            LoadState.Ready -> session?.let { s -> EditorLayout(vm, s, onClose = requestClose) }
        }
    }

    SaveDialogs(save, vm)
    if (confirmDiscard) {
        AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard edits?") },
            text = { Text("Your edits have not been saved as a copy. The original photo is never changed.") },
            confirmButton = { TextButton(onClick = { confirmDiscard = false; onClose() }) { Text("Discard") } },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep editing") } },
        )
    }
}

@Composable
private fun LoadingState(load: MediaLoad?, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        CircularProgressIndicator(color = Color.White)
        Spacer(Modifier.height(16.dp))
        Text(
            when (load) {
                is MediaLoad.WaitingForMac -> "The hub is fetching the photo from the Mac…"
                is MediaLoad.Downloading -> "Downloading…"
                else -> "Opening the editor…"
            },
            color = Color.White,
        )
        TextButton(onClick = onClose) { Text("Cancel", color = Color.White) }
    }
}

@Composable
private fun FailedState(message: String, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(message, color = Color.White, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onClose) { Text("Close") }
    }
}

@Composable
private fun EditorLayout(vm: PhotoEditorViewModel, s: EditSession, onClose: () -> Unit) {
    var tool by rememberSaveable { mutableStateOf(Tool.ADJUST) }
    var comparing by remember { mutableStateOf(false) }
    var showHistogram by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(tool, comparing) { vm.setView(cropTool = tool == Tool.CROP, comparing = comparing) }
    // Fold inner screen and tablets: image and a larger side panel next to each other.
    val wide = currentWindowAdaptiveInfo().windowSizeClass.windowWidthSizeClass != WindowWidthSizeClass.COMPACT

    Column(Modifier.fillMaxSize()) {
        TopBar(
            vm = vm,
            session = s,
            showHistogram = showHistogram,
            onToggleHistogram = { showHistogram = !showHistogram },
            onCompare = { comparing = it },
            onClose = onClose,
        )
        if (wide) {
            Row(Modifier.fillMaxSize()) {
                ImageArea(vm, s, tool, comparing, showHistogram, onCompare = { comparing = it }, modifier = Modifier.weight(1f).fillMaxHeight())
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.width(400.dp).fillMaxHeight()) {
                    ToolPanel(vm, s, tool, onTool = { tool = it }, wide = true)
                }
            }
        } else {
            ImageArea(vm, s, tool, comparing, showHistogram, onCompare = { comparing = it }, modifier = Modifier.weight(1f).fillMaxWidth())
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                ToolPanel(vm, s, tool, onTool = { tool = it }, wide = false)
            }
        }
    }
}

@Composable
private fun TopBar(
    vm: PhotoEditorViewModel,
    session: EditSession,
    showHistogram: Boolean,
    onToggleHistogram: () -> Unit,
    onCompare: (Boolean) -> Unit,
    onClose: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var showRendererInfo by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, contentDescription = "Close editor", tint = Color.White) }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = { vm.edit { it.undo() } }, enabled = session.canUndo) {
            Icon(Icons.AutoMirrored.Outlined.Undo, contentDescription = "Undo", tint = if (session.canUndo) Color.White else Color.Gray)
        }
        IconButton(onClick = { vm.edit { it.redo() } }, enabled = session.canRedo) {
            Icon(Icons.AutoMirrored.Outlined.Redo, contentDescription = "Redo", tint = if (session.canRedo) Color.White else Color.Gray)
        }
        // Press and hold to see the photo before the edit.
        Box(
            Modifier.size(48.dp).semantics { contentDescription = "Hold to compare with the original" }
                .pointerInput(Unit) { detectTapGestures(onPress = { onCompare(true); tryAwaitRelease(); onCompare(false) }) },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Outlined.Compare, contentDescription = null, tint = Color.White) }
        IconButton(onClick = onToggleHistogram) {
            Icon(Icons.Outlined.BarChart, contentDescription = if (showHistogram) "Hide histogram" else "Show histogram", tint = Color.White)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More", tint = Color.White) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, properties = SecurePopupProperties) {
                DropdownMenuItem(text = { Text("Reset all edits") }, onClick = { menu = false; vm.edit { it.resetAll() } }, enabled = session.isEdited)
                DropdownMenuItem(text = { Text("Preview renderer") }, onClick = { menu = false; showRendererInfo = true })
            }
        }
        Button(onClick = { vm.saveCopy() }, enabled = session.isEdited, modifier = Modifier.padding(start = 4.dp, end = 8.dp)) {
            Text("Save copy")
        }
    }
    if (showRendererInfo) RendererInfoDialog(vm) { showRendererInfo = false }
}

@Composable
private fun RendererInfoDialog(vm: PhotoEditorViewModel, onDismiss: () -> Unit) {
    val parity by vm.parity.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    AlertDialog(
        properties = SecureDialogProperties,
        onDismissRequest = onDismiss,
        title = { Text("Preview renderer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Live preview: " + if (engine == PreviewEngine.GPU) "GPU (AGSL)" else "CPU reference renderer")
                Text("Saved copies are always rendered at full resolution by the CPU reference renderer.")
                val p = parity
                if (p == null) {
                    Text("Checking the GPU against the reference renderer…")
                } else {
                    Text(p.summary())
                    p.cases.forEach { c ->
                        Text(
                            "${if (c.passed) "✓" else "✗"} ${c.name}: ${c.diff?.toString() ?: c.error ?: ""}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ImageArea(
    vm: PhotoEditorViewModel,
    s: EditSession,
    tool: Tool,
    comparing: Boolean,
    showHistogram: Boolean,
    onCompare: (Boolean) -> Unit,
    modifier: Modifier,
) {
    val engine by vm.engine.collectAsStateWithLifecycle()
    val cpuPreview by vm.cpuPreview.collectAsStateWithLifecycle()
    val histogram by vm.histogram.collectAsStateWithLifecycle()
    val source = vm.source ?: return
    val display = PhotoEditorViewModel.ViewMode(tool == Tool.CROP, comparing).display(s.recipe)
    val plan = GeometryPlan(display.geometry, source.width, source.height)
    val aspect = plan.outWidth.toFloat() / plan.outHeight.toFloat()
    val gpu = engine == PreviewEngine.GPU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val pipeline = remember(source, gpu) {
        if (gpu && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) GpuPipeline(source) else null
    }

    BoxWithConstraints(modifier.padding(12.dp), contentAlignment = Alignment.Center) {
        val density = LocalDensity.current
        val maxW = constraints.maxWidth.toFloat()
        val maxH = constraints.maxHeight.toFloat()
        val (boxW, boxH) = if (maxW / maxH > aspect) (maxH * aspect) to maxH else maxW to (maxW / aspect)
        val boxMod = with(density) { Modifier.size(boxW.toDp(), boxH.toDp()) }
        Box(boxMod) {
            val imageMod = Modifier.fillMaxSize().then(
                if (tool != Tool.CROP) Modifier.pointerInput(Unit) {
                    detectTapGestures(onLongPress = { onCompare(true) }, onPress = { tryAwaitRelease(); onCompare(false) })
                } else Modifier,
            )
            if (pipeline != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                GpuPreview(pipeline, display, imageMod.semantics { contentDescription = "Edited photo" })
            } else {
                cpuPreview?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Edited photo",
                        contentScale = ContentScale.Fit,
                        modifier = imageMod,
                    )
                } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Color.White) }
            }
            if (tool == Tool.CROP && !comparing) {
                CropOverlay(
                    crop = s.recipe.geometry.crop,
                    onDrag = { handle, dx, dy -> vm.edit { it.dragCrop(handle, dx, dy, preview = true) } },
                    onDragEnd = { vm.edit { it.commit() } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        if (comparing) {
            Surface(color = Color.Black.copy(alpha = 0.6f), shape = RoundedCornerShape(8.dp), modifier = Modifier.align(Alignment.TopCenter)) {
                Text("Original", color = Color.White, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            }
        }
        if (showHistogram) {
            histogram?.let { HistogramView(it, Modifier.align(Alignment.TopStart).size(132.dp, 72.dp)) }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ToolPanel(vm: PhotoEditorViewModel, s: EditSession, tool: Tool, onTool: (Tool) -> Unit, wide: Boolean) {
    Column(Modifier.fillMaxWidth()) {
        PrimaryTabRow(selectedTabIndex = tool.ordinal) {
            Tool.entries.forEach { t -> Tab(selected = t == tool, onClick = { onTool(t) }, text = { Text(t.label) }) }
        }
        val body = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
        when (tool) {
            Tool.ADJUST -> if (wide) AdjustAll(vm, s, body.verticalScroll(rememberScrollState())) else AdjustOne(vm, s, body)
            Tool.CROP -> CropTools(vm, s, if (wide) body.verticalScroll(rememberScrollState()) else body)
            Tool.FILTERS -> FilterTools(vm, s, body)
        }
    }
}

/** Compact: one slider for the selected adjustment, chips to pick it. */
@Composable
private fun AdjustOne(vm: PhotoEditorViewModel, s: EditSession, modifier: Modifier) {
    var selected by rememberSaveable { mutableStateOf(Adjustment.EXPOSURE) }
    Column(modifier) {
        AdjustmentSlider(vm, s, selected)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(Adjustment.entries) { a ->
                val v = s.recipe.adjust.get(a)
                FilterChip(
                    selected = a == selected,
                    onClick = { selected = a },
                    label = { Text(if (v == 0f) a.label else "${a.label} ${format(a, v)}") },
                )
            }
        }
    }
}

/** Wide (inner screen): every slider at once, grouped. */
@Composable
private fun AdjustAll(vm: PhotoEditorViewModel, s: EditSession, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Adjustment.Group.entries.forEach { g ->
            Text(g.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            Adjustment.entries.filter { it.group == g }.forEach { a -> AdjustmentSlider(vm, s, a) }
        }
        TextButton(onClick = { vm.edit { it.resetAdjustments() } }, enabled = !s.recipe.adjust.isIdentity) { Text("Reset adjustments") }
    }
}

@Composable
private fun AdjustmentSlider(vm: PhotoEditorViewModel, s: EditSession, a: Adjustment) {
    val value = s.recipe.adjust.get(a)
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(a.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(format(a, value), style = MaterialTheme.typography.bodyMedium)
            IconButton(onClick = { vm.edit { it.resetAdjustment(a) } }, enabled = value != a.range.neutral) {
                Icon(Icons.Outlined.RestartAlt, contentDescription = "Reset ${a.label}")
            }
        }
        Slider(
            value = value,
            onValueChange = { v -> vm.edit { it.adjust(a, snap(a, v), preview = true) } },
            onValueChangeFinished = { vm.edit { it.commit() } },
            valueRange = a.range.min..a.range.max,
            modifier = Modifier.semantics { contentDescription = a.label },
        )
    }
}

@Composable
private fun CropTools(vm: PhotoEditorViewModel, s: EditSession, modifier: Modifier) {
    val g = s.recipe.geometry
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AspectRatio.entries.forEach { a ->
                FilterChip(selected = g.aspect == a.key, onClick = { vm.edit { it.aspect(a) } }, label = { Text(a.label) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Straighten", modifier = Modifier.weight(1f))
            Text(String.format(Locale.ROOT, "%+.1f°", g.straighten))
        }
        StraightenDial(
            degrees = g.straighten,
            onChange = { d -> vm.edit { it.straighten(d, preview = true) } },
            onDone = { vm.edit { it.commit() } },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.edit { it.rotateClockwise() } }) {
                Icon(Icons.Outlined.Rotate90DegreesCw, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Rotate")
            }
            OutlinedButton(onClick = { vm.edit { it.flipHorizontal() } }) {
                Icon(Icons.Outlined.Flip, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("Flip")
            }
            OutlinedButton(onClick = { vm.edit { it.flipVertical() } }) { Text("Flip vertical") }
        }
        TextButton(onClick = { vm.edit { it.resetGeometry() } }, enabled = !g.isIdentity) { Text("Reset crop and rotation") }
    }
}

@Composable
private fun FilterTools(vm: PhotoEditorViewModel, s: EditSession, modifier: Modifier) {
    val thumbs by vm.filterThumbs.collectAsStateWithLifecycle()
    val current = s.recipe.filter
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            item { FilterTile("Original", thumbs["none"], selected = current == null) { vm.edit { it.filter(null) } } }
            items(BuiltInLuts.all) { look ->
                FilterTile(look.label, thumbs[look.id], selected = current?.id == look.id) { vm.edit { it.filter(look.id, 100f) } }
            }
        }
        if (current != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Strength", modifier = Modifier.weight(1f))
                Text("${current.strength.toInt()}")
            }
            Slider(
                value = current.strength,
                onValueChange = { v -> vm.edit { it.filter(current.id, v, preview = true) } },
                onValueChangeFinished = { vm.edit { it.commit() } },
                valueRange = Ranges.POSITIVE.min..Ranges.POSITIVE.max,
            )
        }
    }
}

@Composable
private fun FilterTile(label: String, thumb: android.graphics.Bitmap?, selected: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp).clickable(onClick = onClick)) {
        val shape = RoundedCornerShape(8.dp)
        Box(
            Modifier.size(72.dp).clip(shape).background(Color.DarkGray)
                .then(if (selected) Modifier.border(BorderStroke(3.dp, MaterialTheme.colorScheme.primary), shape) else Modifier),
        ) {
            thumb?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@Composable
private fun SaveDialogs(save: SaveState, vm: PhotoEditorViewModel) {
    when (save) {
        SaveState.Idle -> Unit
        is SaveState.FetchingOriginal, is SaveState.Rendering, SaveState.Writing -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = {},
            title = { Text("Saving a copy") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (save) {
                        is SaveState.FetchingOriginal -> {
                            val l = save.load
                            Text(
                                when (l) {
                                    is MediaLoad.WaitingForMac -> "The hub is fetching the original from the Mac…"
                                    is MediaLoad.Downloading -> "Downloading the original…"
                                    else -> "Contacting the hub…"
                                },
                            )
                            val total = (l as? MediaLoad.Downloading)?.total
                            if (l is MediaLoad.Downloading && total != null && total > 0) {
                                LinearProgressIndicator(progress = { l.bytes.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        is SaveState.Rendering -> {
                            Text("Rendering at full resolution… ${save.percent}%")
                            LinearProgressIndicator(progress = { save.percent / 100f }, modifier = Modifier.fillMaxWidth())
                        }
                        else -> { Text("Writing to Pictures/CloudBridge…"); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { vm.cancelSave() }) { Text("Cancel") } },
        )
        SaveState.ConfirmFraming -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { vm.cancelSave() },
            title = { Text("The original is framed differently") },
            text = {
                Text(
                    "This photo was edited in Apple Photos: the hub's original is the unedited file, so your crop would " +
                        "land on different content. Save from the preview you edited (lower resolution), or render the " +
                        "unedited original anyway?",
                )
            },
            confirmButton = { TextButton(onClick = { vm.saveFromPreview() }) { Text("Use preview") } },
            dismissButton = { TextButton(onClick = { vm.confirmOriginal() }) { Text("Use original") } },
        )
        is SaveState.Saved -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { vm.dismissSaveResult() },
            title = { Text("Copy saved") },
            text = {
                Text(
                    "Saved to Pictures/CloudBridge on this phone (${save.width} × ${save.height}" +
                        (if (save.fromPreview) ", from the preview" else "") + "). The photo in your Apple library was not changed.",
                )
            },
            confirmButton = { TextButton(onClick = { vm.dismissSaveResult() }) { Text("OK") } },
        )
        is SaveState.Failed -> AlertDialog(
            properties = SecureDialogProperties,
            onDismissRequest = { vm.dismissSaveResult() },
            title = { Text("Copy not saved") },
            text = { Text(save.message) },
            confirmButton = {
                if (save.canUsePreview) TextButton(onClick = { vm.saveFromPreview() }) { Text("Save from preview") }
                else TextButton(onClick = { vm.dismissSaveResult() }) { Text("OK") }
            },
            dismissButton = if (save.canUsePreview) ({ TextButton(onClick = { vm.dismissSaveResult() }) { Text("Cancel") } }) else null,
        )
    }
}

private fun format(a: Adjustment, v: Float): String = when (a) {
    Adjustment.EXPOSURE -> String.format(Locale.ROOT, "%+.2f EV", v)
    Adjustment.SHARPEN -> v.toInt().toString()
    else -> String.format(Locale.ROOT, "%+d", v.toInt())
}

/** Sliders snap to whole steps (0.05 EV for exposure) and stick to zero near the neutral point. */
private fun snap(a: Adjustment, v: Float): Float {
    val step = if (a == Adjustment.EXPOSURE) 0.05f else 1f
    val snapped = Math.round(v / step) * step
    val stick = if (a == Adjustment.EXPOSURE) 0.1f else 2f
    return if (abs(snapped - a.range.neutral) < stick) a.range.neutral else snapped
}
