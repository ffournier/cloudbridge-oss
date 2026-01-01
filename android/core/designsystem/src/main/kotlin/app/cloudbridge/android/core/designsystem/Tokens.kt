// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Spacing and layout tokens (docs/UX_FOLD.md §Tokens). A 4 dp base grid; page margins follow the window width so the
 * cover display stays dense and the inner display breathes.
 */
object Spacing {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val xxxl = 48.dp

    /** Horizontal page margin: compact (cover) vs medium+ (inner display, tablets, DeX). */
    val pageCompact = 16.dp
    val pageWide = 28.dp

    /** Gap between photo cells: hairline, so the grid reads as one surface. */
    val gridGap = 2.dp
}

object LayoutTokens {
    /** Longest comfortable line for settings and prose; wider windows centre the column. */
    val readableWidth = 720.dp

    /** Hairline between panes (when no physical hinge separates them). */
    val paneDivider = 1.dp
}

/**
 * The darkroom: surfaces that hold photos are always near-black and neutral, whatever the app theme, so colour
 * judgement is not skewed by tinted chrome. Text on the stage uses [onStage] variants.
 */
object PhotoStage {
    val background = Color(0xFF050607)
    val deck = Color(0xFF0E1114)
    val deckRaised = Color(0xFF161A1E)
    val onStage = Color(0xFFF1EEE9)
    val onStageMuted = Color(0xFFA9B0B6)
    val scrim = Color(0xB3000000)
    val hairline = Color(0x33FFFFFF)
}

/** Horizontal page margin for the current window width: dense on the cover display, generous on the inner one. */
@Composable
fun pageMargin(): Dp = if (LocalConfiguration.current.screenWidthDp >= 600) Spacing.pageWide else Spacing.pageCompact

/**
 * Title block of every top-level destination: serif title (a TalkBack heading) and an optional supporting line.
 * Wraps at any font scale; nothing has a fixed height.
 */
@Composable
fun PageHeader(title: String, modifier: Modifier = Modifier, supporting: String? = null) {
    Column(modifier.fillMaxWidth().padding(bottom = Spacing.s)) {
        Text(title, style = MaterialTheme.typography.headlineLarge, modifier = Modifier.semantics { heading() })
        if (supporting != null) {
            Text(
                supporting,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xs),
            )
        }
    }
}

/** Centres [content] in a column no wider than [maxWidth] (readable measure on wide windows). */
@Composable
fun ReadableColumn(
    modifier: Modifier = Modifier,
    maxWidth: Dp = LayoutTokens.readableWidth,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = maxWidth).fillMaxWidth(), content = content)
    }
}
