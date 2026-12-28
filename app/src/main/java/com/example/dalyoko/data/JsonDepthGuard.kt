package com.example.dalyoko.data

/**
 * Linear, string-literal-aware nesting depth guard run BEFORE recursive JSON parsers.
 * Prevents StackOverflowError (an Error not caught by catch(Exception)/runCatching) on deeply nested corrupt input.
 */
object JsonDepthGuard {
    const val DEFAULT_MAX_DEPTH = 64

    fun ensureWithin(raw: String, maxDepth: Int = DEFAULT_MAX_DEPTH) {
        if (raw.isEmpty()) return
        var depth = 0
        var inString = false
        var escaped = false
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '[', '{' -> {
                        depth++
                        if (depth > maxDepth) {
                            throw IllegalArgumentException("JSON 嵌套深度超过安全上限（$maxDepth 层），已拒绝解析")
                        }
                    }
                    ']', '}' -> if (depth > 0) depth--
                }
            }
            i++
        }
    }
}
