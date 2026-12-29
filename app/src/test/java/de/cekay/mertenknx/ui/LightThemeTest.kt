package de.cekay.mertenknx.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import de.cekay.mertenknx.MertenKnxLightColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LightThemeTest {
    @Test
    fun whiteSurfacesKeepTextAndDeviceBadgesLegible() = with(MertenKnxLightColors) {
        assertEquals(Color.White, background)
        assertEquals(Color.White, surface)
        fun checkText(ink: Color, paper: Color) {
            val a = ink.luminance()
            val b = paper.luminance()
            val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
            assertTrue("$ink on $paper has contrast $ratio", ratio >= 4.5f)
        }
        checkText(onPrimary, primary)
        checkText(onPrimaryContainer, primaryContainer)
        checkText(onTertiaryContainer, tertiaryContainer)
        checkText(error, errorContainer)
        checkText(onSurface, surface)
        for (ink in listOf(onSurfaceVariant, primary, secondary, tertiary, error)) {
            checkText(ink, surface)
            checkText(ink, surfaceVariant)
            checkText(ink, ink.copy(alpha = 0.1f).compositeOver(surface))
        }
    }
}
