package com.example.dalyoko.ui

fun relativeLuminanceFromArgb(argb: Long): Double {
    fun channel(shift: Int): Double {
        val s = ((argb shr shift) and 0xFFL).toDouble() / 255.0
        return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
}

fun contrastRatioArgb(fgArgb: Long, bgArgb: Long): Double {
    val l1 = relativeLuminanceFromArgb(fgArgb)
    val l2 = relativeLuminanceFromArgb(bgArgb)
    val hi = maxOf(l1, l2)
    val lo = minOf(l1, l2)
    return (hi + 0.05) / (lo + 0.05)
}

fun statusSuccessArgb(dark: Boolean): Long = if (dark) 0xFF81C784L else 0xFF1B7A3DL

fun statusWarningArgb(dark: Boolean): Long = if (dark) 0xFFFFCC80L else 0xFF9A5B00L
