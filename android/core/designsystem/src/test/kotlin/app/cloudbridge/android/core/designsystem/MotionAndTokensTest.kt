// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.designsystem

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Motion tokens and the reduced-motion contract. */
class MotionAndTokensTest {
    @Test
    fun reducedMotionFollowsEitherSystemScale() {
        assertFalse(isReducedMotion(1f, 1f))
        assertFalse(isReducedMotion(0.5f, 1f))
        assertTrue(isReducedMotion(0f, 1f))
        assertTrue(isReducedMotion(1f, 0f))
    }

    @Test
    fun reducedSchemeSnapsEverything() {
        val r = MotionScheme.Reduced
        assertTrue(r.spatial<Float>() is SnapSpec)
        assertTrue(r.effects<Float>() is SnapSpec)
        assertTrue(r.enter<Float>() is SnapSpec)
        assertTrue(r.exit<Float>() is SnapSpec)
        assertEquals(EnterTransition.None, r.paneEnter(fromStart = true))
        assertEquals(ExitTransition.None, r.paneExit(toStart = false))
        assertEquals(EnterTransition.None, r.viewerEnter())
        assertEquals(ExitTransition.None, r.viewerExit())
    }

    @Test
    fun defaultSchemeMovesWithoutBounce() {
        val d = MotionScheme.Default
        val spatial = d.spatial<Float>() as SpringSpec
        assertEquals(1f, spatial.dampingRatio, 0f) // no bounce
        assertEquals(MotionTokens.SPATIAL_STIFFNESS, spatial.stiffness, 0f)
        val enter = d.enter<Float>() as TweenSpec
        assertEquals(MotionTokens.LONG, enter.durationMillis)
        assertEquals(MotionTokens.EmphasizedDecelerate, enter.easing)
        assertEquals(MotionTokens.EmphasizedAccelerate, (d.exit<Float>() as TweenSpec).easing)
        assertNotEquals(EnterTransition.None, d.paneEnter(fromStart = true))
    }

    @Test
    fun durationsAreOrdered() {
        assertTrue(MotionTokens.SHORT < MotionTokens.MEDIUM)
        assertTrue(MotionTokens.MEDIUM < MotionTokens.LONG)
        assertTrue(MotionTokens.LONG < MotionTokens.EXTRA_LONG)
        assertTrue(MotionTokens.BACK_MIN_SCALE in 0.8f..0.95f)
    }

    @Test
    fun sharedKeysAreNamespacedAndCarryOnlyTheId() {
        assertEquals("cb-photo-abc", photoSharedKey("abc"))
    }

    @Test
    fun touchTargetsAndSpacingFollowTheGrid() {
        assertTrue(MinTouchTarget.value >= 48f)
        listOf(Spacing.xs, Spacing.s, Spacing.m, Spacing.l, Spacing.xl, Spacing.xxl, Spacing.xxxl).forEach {
            assertEquals(0f, it.value % 4f, 0f)
        }
    }

    /** WCAG AA (4.5:1) for body text on every surface it is used on, in both themes and on the photo stage. */
    @Test
    fun textContrastMeetsWcagAa() {
        for (dark in listOf(true, false)) {
            val c = cloudBridgeColorScheme(dark)
            listOf(c.background, c.surface, c.surfaceContainerLow, c.surfaceContainer, c.surfaceContainerHigh).forEach { bg ->
                assertTrue("onSurface dark=$dark", contrast(c.onSurface, bg) >= 4.5)
                assertTrue("onSurfaceVariant dark=$dark", contrast(c.onSurfaceVariant, bg) >= 4.5)
            }
            assertTrue("primary on background dark=$dark", contrast(c.primary, c.background) >= 4.5)
            assertTrue("onPrimary dark=$dark", contrast(c.onPrimary, c.primary) >= 4.5)
        }
        listOf(PhotoStage.background, PhotoStage.deck, PhotoStage.deckRaised).forEach { bg ->
            assertTrue(contrast(PhotoStage.onStage, bg) >= 7.0)
            assertTrue(contrast(PhotoStage.onStageMuted, bg) >= 4.5)
        }
    }

    private fun contrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Double {
        fun lum(c: androidx.compose.ui.graphics.Color): Double {
            fun ch(v: Float): Double = if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
            return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
        }
        val (hi, lo) = listOf(lum(a), lum(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }
}
