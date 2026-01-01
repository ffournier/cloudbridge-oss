// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.feature.settings

import android.content.res.AssetManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.cloudbridge.android.core.designsystem.LayoutTokens
import app.cloudbridge.android.core.designsystem.PageHeader
import app.cloudbridge.android.core.designsystem.Panel
import app.cloudbridge.android.core.designsystem.SectionTitle
import app.cloudbridge.android.core.designsystem.Spacing
import app.cloudbridge.android.core.designsystem.pageMargin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface CatalogState {
    data object Loading : CatalogState
    data class Loaded(val catalog: LicenceCatalog) : CatalogState
    data object Failed : CatalogState
}

/** Selection inside the screen, saveable as a string: null (list), "app", or "lib:<index>". */
private const val APP_SELECTION = "app"
private const val LIB_PREFIX = "lib:"

/**
 * Settings > Open-source licences: CloudBridge's own licence and source location, then every third-party library
 * in the APK with its licence; tapping an entry shows its details and the full licence texts. Present in every build
 * type. Back returns from a detail to the list, and from the list to Settings.
 */
@Composable
fun OpenSourceLicencesScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val assets = LocalContext.current.assets
    var state by remember { mutableStateOf<CatalogState>(CatalogState.Loading) }
    LaunchedEffect(assets) {
        state = withContext(Dispatchers.IO) {
            runCatching { LicenceCatalog.parse(readAsset(assets, LicenceCatalog.ASSET)) }
                .fold(onSuccess = { CatalogState.Loaded(it) }, onFailure = { CatalogState.Failed })
        }
    }
    var selection by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler { if (selection != null) selection = null else onBack() }

    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = LayoutTokens.readableWidth).fillMaxWidth()) {
            when (val s = state) {
                CatalogState.Loading -> Header("Open-source licences", onBack)
                CatalogState.Failed -> Column(Modifier.padding(horizontal = pageMargin(), vertical = Spacing.xl)) {
                    Header("Open-source licences", onBack, inline = false)
                    Text("The licence list could not be loaded.", style = MaterialTheme.typography.bodyMedium)
                }
                is CatalogState.Loaded -> {
                    val catalog = s.catalog
                    val sel = selection
                    val library = sel?.removePrefix(LIB_PREFIX)?.takeIf { sel.startsWith(LIB_PREFIX) }?.toIntOrNull()
                        ?.let { catalog.libraries.getOrNull(it) }
                    when {
                        sel == APP_SELECTION -> AppLicenceDetail(catalog, assets, onBack = { selection = null })
                        library != null -> LibraryDetail(catalog, library, assets, onBack = { selection = null })
                        else -> LicenceList(catalog, onBack, onOpenApp = { selection = APP_SELECTION }) { index ->
                            selection = "$LIB_PREFIX$index"
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Header(title: String, onBack: () -> Unit, inline: Boolean = true, supporting: String? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (inline) Modifier.padding(horizontal = pageMargin(), vertical = Spacing.xl) else Modifier),
        verticalAlignment = Alignment.Top,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back") }
        PageHeader(title, modifier = Modifier.padding(start = Spacing.xs), supporting = supporting)
    }
}

@Composable
private fun LicenceList(catalog: LicenceCatalog, onBack: () -> Unit, onOpenApp: () -> Unit, onOpenLibrary: (Int) -> Unit) {
    val app = catalog.app
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = pageMargin(), vertical = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        item { Header("Open-source licences", onBack, inline = false, supporting = "${catalog.libraries.size} third-party components") }
        item {
            Panel {
                Text(app.name, style = MaterialTheme.typography.titleMedium)
                Text(catalog.licence(app.licenseKey)?.name ?: app.licenseKey, style = MaterialTheme.typography.bodyMedium)
                Text(app.notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SourceLine(app)
                TextButton(onClick = onOpenApp) { Text("Read the licence") }
            }
        }
        item { SectionTitle("Third-party components") }
        itemsIndexed(catalog.libraries, key = { i, lib -> "$i:${lib.coordinates}:${lib.name}" }) { index, lib ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClickLabel = "Show licence") { onOpenLibrary(index) }
                    .padding(vertical = Spacing.s),
            ) {
                Text(lib.name, style = MaterialTheme.typography.bodyLarge)
                val sub = listOf(lib.coordinates, lib.version).filter { it.isNotBlank() }.joinToString(" · ")
                if (sub.isNotBlank()) {
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(catalog.licenceLine(lib), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun SourceLine(app: AppLicence) {
    // The public source location (AGPL-3.0 section 13) comes from SOURCE_URL in tools/licenses/generate.py
    // (regenerate the asset after changing it).
    SelectionContainer {
        Text(
            "Source code: ${app.sourceUrl}" + if (app.sourceUrlIsPlaceholder) " (placeholder)" else "",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun AppLicenceDetail(catalog: LicenceCatalog, assets: AssetManager, onBack: () -> Unit) {
    val app = catalog.app
    DetailPage(app.name, onBack) {
        Text(app.notice, style = MaterialTheme.typography.bodyMedium)
        SourceLine(app)
        catalog.licence(app.licenseKey)?.let { LicenceBody(it, assets) }
    }
}

@Composable
private fun LibraryDetail(catalog: LicenceCatalog, library: LibraryLicence, assets: AssetManager, onBack: () -> Unit) {
    DetailPage(library.name, onBack) {
        if (library.coordinates.isNotBlank()) Text(library.coordinates, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Text("Version ${library.version}", style = MaterialTheme.typography.bodySmall)
        if (library.copyright.isNotBlank()) Text(library.copyright, style = MaterialTheme.typography.bodyMedium)
        if (library.notice.isNotBlank()) Text(library.notice, style = MaterialTheme.typography.bodyMedium)
        if (library.url.isNotBlank()) SelectionContainer { Text(library.url, style = MaterialTheme.typography.bodySmall) }
        catalog.licencesOf(library).forEach { LicenceBody(it, assets) }
    }
}

@Composable
private fun DetailPage(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = pageMargin(), vertical = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Header(title, onBack, inline = false)
        content()
    }
}

@Composable
private fun LicenceBody(licence: LicenceText, assets: AssetManager) {
    SectionTitle(licence.name)
    SelectionContainer { Text(licence.url, style = MaterialTheme.typography.bodySmall) }
    val path = licence.textAsset ?: return
    var text by remember(path) { mutableStateOf<String?>(null) }
    LaunchedEffect(path) {
        text = withContext(Dispatchers.IO) { runCatching { readAsset(assets, path) }.getOrNull() }
    }
    Text(
        text ?: "…",
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun readAsset(assets: AssetManager, path: String): String =
    assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
