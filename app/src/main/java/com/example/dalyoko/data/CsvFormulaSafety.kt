package com.example.dalyoko.data

/** Prevents CSV/Excel formula injection while preserving numeric values and standard CSV quoting. */
object CsvFormulaSafety {
    private val numericPattern = Regex("^-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?$")

    fun neutralizeFormula(raw: String): String {
        if (raw.isEmpty()) return raw
        if (numericPattern.matches(raw)) return raw // -3.5, 42, 1e-5 stay plain numbers
        val trimmedStart = raw.trimStart(' ', '\t')
        val risky = trimmedStart.startsWith("=") || trimmedStart.startsWith("+") ||
            trimmedStart.startsWith("-") || trimmedStart.startsWith("@") ||
            raw[0] == '\t' || raw[0] == '\r' || raw[0] == '\n'
        return if (risky) "'$raw" else raw
    }

    fun escapeField(raw: String, alreadyNumericType: Boolean = false): String {
        val safe = if (alreadyNumericType) raw else neutralizeFormula(raw)
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else safe
    }
}
