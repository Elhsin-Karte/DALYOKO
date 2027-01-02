package com.example.dalyoko.ui.markdown

enum class CodeTokenType { KEYWORD, STRING, COMMENT, NUMBER, ANNOTATION }

data class CodeHighlightSpan(val start: Int, val end: Int, val type: CodeTokenType)

/** Pure Kotlin ARGB palette values so highlighting logic is directly testable on the JVM. */
data class CodeSyntaxColors(
    val keyword: Int,
    val string: Int,
    val comment: Int,
    val number: Int,
    val annotation: Int,
)

object CodeHighlightPalettes {
    val Light = CodeSyntaxColors(
        keyword = 0xFF6D28D9.toInt(),
        string = 0xFF0F766E.toInt(),
        comment = 0xFF64748B.toInt(),
        number = 0xFFB45309.toInt(),
        annotation = 0xFFBE123C.toInt(),
    )
    val Dark = CodeSyntaxColors(
        keyword = 0xFFC4B5FD.toInt(),
        string = 0xFF86EFAC.toInt(),
        comment = 0xFF94A3B8.toInt(),
        number = 0xFFFDBA74.toInt(),
        annotation = 0xFFFDA4AF.toInt(),
    )
}

object CodeHighlighter {
    fun highlight(code: String, language: String): List<CodeHighlightSpan> {
        if (code.isEmpty()) return emptyList()
        val kind = normalizeLanguage(language)
        if (kind == LanguageKind.PLAIN) return emptyList()

        val keywords = keywordsFor(kind)
        val spans = ArrayList<CodeHighlightSpan>()
        var index = 0
        while (index < code.length) {
            // Comments always win over strings/keywords inside their bodies.
            if (kind.lineCommentSlash && code.startsWith("//", index)) {
                val end = lineEnd(code, index + 2)
                spans += CodeHighlightSpan(index, end, CodeTokenType.COMMENT)
                index = end
                continue
            }
            if (kind.hashComment && code[index] == '#') {
                val end = lineEnd(code, index + 1)
                spans += CodeHighlightSpan(index, end, CodeTokenType.COMMENT)
                index = end
                continue
            }
            if (kind.blockComment && code.startsWith("/*", index)) {
                val end = if (kind == LanguageKind.KOTLIN) {
                    nestedBlockCommentEnd(code, index)
                } else {
                    val close = code.indexOf("*/", index + 2)
                    if (close < 0) code.length else close + 2
                }
                spans += CodeHighlightSpan(index, end, CodeTokenType.COMMENT)
                index = end
                continue
            }

            if (kind.tripleQuotes && code.startsWith("\"\"\"", index)) {
                val end = tripleQuoteEnd(code, index, "\"\"\"", kind != LanguageKind.KOTLIN)
                spans += CodeHighlightSpan(index, end, CodeTokenType.STRING)
                index = end
                continue
            }
            if (kind.tripleQuotes && kind == LanguageKind.PYTHON &&
                code.startsWith("'''", index)
            ) {
                val end = tripleQuoteEnd(code, index, "'''", escapeAware = true)
                spans += CodeHighlightSpan(index, end, CodeTokenType.STRING)
                index = end
                continue
            }
            val char = code[index]
            if (char == '"' || char == '\'' && kind.singleQuotes) {
                val end = quotedStringEnd(code, index, char, !(kind == LanguageKind.BASH && char == '\''))
                spans += CodeHighlightSpan(index, end, CodeTokenType.STRING)
                index = end
                continue
            }

            if (char == '@' && (index == 0 ||
                !code[index - 1].isLetterOrDigit() && code[index - 1] != '_') &&
                index + 1 < code.length && isIdentifierStart(code[index + 1])
            ) {
                val end = annotationEnd(code, index)
                spans += CodeHighlightSpan(index, end, CodeTokenType.ANNOTATION)
                index = end
                continue
            }

            if (char.isDigit() && (index == 0 ||
                !code[index - 1].isLetterOrDigit() && code[index - 1] != '_')
            ) {
                val end = numberEnd(code, index)
                spans += CodeHighlightSpan(index, end, CodeTokenType.NUMBER)
                index = end
                continue
            }

            if (isIdentifierStart(char)) {
                var end = index + 1
                while (end < code.length &&
                    (code[end].isLetterOrDigit() || code[end] == '_')
                ) {
                    end++
                }
                if (code.substring(index, end) in keywords) {
                    spans += CodeHighlightSpan(index, end, CodeTokenType.KEYWORD)
                }
                index = end
                continue
            }

            index++
        }
        return spans
    }

    private fun normalizeLanguage(language: String): LanguageKind {
        val name = language.trim().lowercase().substringBefore(' ').substringBefore('\t')
        return when (name) {
            "kotlin", "kt", "kts" -> LanguageKind.KOTLIN
            "python", "py", "python3" -> LanguageKind.PYTHON
            "java" -> LanguageKind.JAVA
            "json", "json5" -> LanguageKind.JSON
            "c", "h" -> LanguageKind.C
            "cpp", "c++", "cc", "cxx", "hpp" -> LanguageKind.CPP
            "bash", "sh", "shell", "zsh" -> LanguageKind.BASH
            else -> LanguageKind.PLAIN
        }
    }

    private enum class LanguageKind(
        val lineCommentSlash: Boolean,
        val hashComment: Boolean,
        val blockComment: Boolean,
        val tripleQuotes: Boolean,
        val singleQuotes: Boolean,
    ) {
        KOTLIN(true, false, true, true, true),
        PYTHON(false, true, false, true, true),
        JAVA(true, false, true, true, true),
        JSON(true, false, true, false, false),
        C(true, false, true, false, true),
        CPP(true, false, true, false, true),
        BASH(false, true, false, false, true),
        PLAIN(false, false, false, false, false),
    }

    private fun keywordsFor(kind: LanguageKind): Set<String> = when (kind) {
        LanguageKind.KOTLIN -> KOTLIN_KEYWORDS
        LanguageKind.PYTHON -> PYTHON_KEYWORDS
        LanguageKind.JAVA -> JAVA_KEYWORDS
        LanguageKind.JSON -> JSON_KEYWORDS
        LanguageKind.C -> C_KEYWORDS
        LanguageKind.CPP -> CPP_KEYWORDS
        LanguageKind.BASH -> BASH_KEYWORDS
        LanguageKind.PLAIN -> emptySet()
    }

    private fun lineEnd(code: String, start: Int): Int {
        val newline = code.indexOf('\n', start)
        return if (newline < 0) code.length else newline
    }

    private fun tripleQuoteEnd(
        code: String,
        start: Int,
        delimiter: String,
        escapeAware: Boolean,
    ): Int {
        var index = start + 3
        while (index < code.length) {
            if (escapeAware && code[index] == '\\') {
                index += 2
                continue
            }
            if (code.startsWith(delimiter, index)) return index + 3
            index++
        }
        return code.length
    }

    private fun quotedStringEnd(code: String, start: Int, quote: Char, escapeAware: Boolean = true): Int {
        var index = start + 1
        while (index < code.length) {
            val c = code[index]
            if (escapeAware && c == '\\' && index + 1 < code.length) {
                index += 2
                continue
            }
            if (c == quote) return index + 1
            if (c == '\n') return index
            index++
        }
        return code.length
    }

    private fun nestedBlockCommentEnd(code: String, start: Int): Int {
        var depth = 1
        var cursor = start + 2
        while (cursor < code.length && depth > 0) {
            when {
                code.startsWith("/*", cursor) -> {
                    depth++
                    cursor += 2
                }
                code.startsWith("*/", cursor) -> {
                    depth--
                    cursor += 2
                }
                else -> cursor++
            }
        }
        return cursor
    }

    private fun isIdentifierStart(c: Char): Boolean = c.isLetter() || c == '_'

    private fun annotationEnd(code: String, start: Int): Int {
        var index = start + 2 // '@' plus first identifier character (validated by caller)
        while (index < code.length) {
            val c = code[index]
            if (c.isLetterOrDigit() || c == '_') {
                index++
            } else if ((c == '.' || c == ':') && index + 1 < code.length &&
                isIdentifierStart(code[index + 1])
            ) {
                index += 2
            } else {
                break
            }
        }
        return index
    }

    private fun numberEnd(code: String, start: Int): Int {
        var index = start
        if (index + 1 < code.length && code[index] == '0' &&
            (code[index + 1] == 'x' || code[index + 1] == 'X')
        ) {
            index += 2
            while (index < code.length &&
                (code[index].digitToIntOrNull(16) != null || code[index] == '_')
            ) {
                index++
            }
            return index
        }
        if (index + 1 < code.length && code[index] == '0' &&
            (code[index + 1] == 'b' || code[index + 1] == 'B')
        ) {
            index += 2
            while (index < code.length &&
                (code[index] == '0' || code[index] == '1' || code[index] == '_')
            ) {
                index++
            }
            return index
        }

        while (index < code.length && (code[index].isDigit() || code[index] == '_')) index++
        if (index + 1 < code.length && code[index] == '.' && code[index + 1].isDigit()) {
            index++
            while (index < code.length && (code[index].isDigit() || code[index] == '_')) index++
        }
        if (index < code.length && (code[index] == 'e' || code[index] == 'E')) {
            var exponent = index + 1
            if (exponent < code.length && (code[exponent] == '+' || code[exponent] == '-')) exponent++
            val digitsStart = exponent
            while (exponent < code.length && code[exponent].isDigit()) exponent++
            if (exponent > digitsStart) index = exponent
        }
        while (index < code.length && code[index] in "fFdDlLuU") index++
        return index
    }

    private val KOTLIN_KEYWORDS = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in",
        "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true",
        "try", "typealias", "typeof", "val", "var", "when", "while", "by", "catch", "constructor",
        "delegate", "dynamic", "field", "file", "finally", "get", "import", "init", "param",
        "property", "receiver", "set", "setparam", "where", "actual", "abstract", "annotation",
        "companion", "const", "crossinline", "data", "enum", "expect", "external", "final",
        "infix", "inline", "inner", "internal", "lateinit", "noinline", "open", "operator", "out",
        "override", "private", "protected", "public", "reified", "sealed", "suspend", "tailrec",
        "vararg",
    )

    private val PYTHON_KEYWORDS = setOf(
        "False", "None", "True", "and", "as", "assert", "async", "await", "break", "class",
        "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
        "if", "import", "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return",
        "try", "while", "with", "yield", "match", "case",
    )

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
        "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
        "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
        "interface", "long", "native", "new", "package", "private", "protected", "public",
        "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
        "null", "record", "var", "sealed", "permits",
    )

    private val JSON_KEYWORDS = setOf("true", "false", "null")

    private val C_KEYWORDS = setOf(
        "auto", "break", "case", "char", "const", "continue", "default", "do", "double", "else",
        "enum", "extern", "float", "for", "goto", "if", "inline", "int", "long", "register",
        "restrict", "return", "short", "signed", "sizeof", "static", "struct", "switch", "typedef",
        "union", "unsigned", "void", "volatile", "while", "_Bool", "_Complex", "bool", "true", "false",
    )

    private val CPP_KEYWORDS = C_KEYWORDS + setOf(
        "alignas", "alignof", "and", "and_eq", "asm", "bitand", "bitor", "catch", "class",
        "compl", "concept", "constexpr", "const_cast", "co_await", "co_return", "co_yield",
        "decltype", "delete", "dynamic_cast", "explicit", "export", "false", "friend",
        "mutable", "namespace", "new", "noexcept", "not", "not_eq", "nullptr",
        "operator", "or", "or_eq", "private", "protected", "public", "reinterpret_cast",
        "requires", "static_assert", "static_cast", "template", "this", "thread_local", "throw",
        "true", "try", "typeid", "typename", "using", "virtual", "xor", "xor_eq", "nullptr_t",
    )

    private val BASH_KEYWORDS = setOf(
        "if", "then", "else", "elif", "fi", "for", "while", "do", "done", "case", "esac",
        "function", "in", "select", "until", "time", "export", "local", "return", "readonly",
        "declare", "typeset", "unset", "source",
    )
}

fun highlightCode(code: String, language: String): List<CodeHighlightSpan> =
    CodeHighlighter.highlight(code, language)
