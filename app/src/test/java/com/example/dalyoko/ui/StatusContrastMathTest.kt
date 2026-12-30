package com.example.dalyoko.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusContrastMathTest {
    @Test
    fun statusColorsMeetWcagAaOnDarkAndLightSurfaces() {
        val darkSurface = 0xFF141218L
        val lightSurface = 0xFFFFFFFFL
        assertTrue("深色背景成功色对比度必须 >= 4.5，实际 ${contrastRatioArgb(statusSuccessArgb(true), darkSurface)}",
            contrastRatioArgb(statusSuccessArgb(true), darkSurface) >= 4.5)
        assertTrue("深色背景警告色对比度必须 >= 4.5，实际 ${contrastRatioArgb(statusWarningArgb(true), darkSurface)}",
            contrastRatioArgb(statusWarningArgb(true), darkSurface) >= 4.5)
        assertTrue("浅色背景成功色对比度必须 >= 4.5",
            contrastRatioArgb(statusSuccessArgb(false), lightSurface) >= 4.5)
        assertTrue("浅色背景警告色对比度必须 >= 4.5",
            contrastRatioArgb(statusWarningArgb(false), lightSurface) >= 4.5)
        // Sanity: old hardcoded dark green fails AA on dark surface (proves audit basis real)
        assertTrue(contrastRatioArgb(0xFF1B7A3DL, darkSurface) < 4.5)
        assertEquals(contrastRatioArgb(statusSuccessArgb(true), darkSurface), contrastRatioArgb(darkSurface, statusSuccessArgb(true)), 1e-9)
    }
}
