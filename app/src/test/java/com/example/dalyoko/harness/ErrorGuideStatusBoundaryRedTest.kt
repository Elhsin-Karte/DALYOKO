package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorGuideStatusBoundaryRedTest {
    @Test
    fun c19ContextLengthErrorWithTokenCountContaining401IsNotMisclassifiedAsAuth() {
        val raw1 = "This model's maximum context length is 65536 tokens. However, your messages resulted in 67401 tokens."
        val g1 = guideForError(raw1)
        assertEquals("token count 67401 contains 401 substring but is NOT HTTP 401", "COMPACT_CONTEXT", g1.kind)
        assertEquals("去压缩上下文", g1.actionLabel)

        val raw2 = "HTTP 400 invalid request: tokens=2401 exceeds context length"
        assertEquals("COMPACT_CONTEXT", guideForError(raw2).kind)
    }

    @Test
    fun c19NumericRunsContaining402Or429NotMisclassifiedAsBillingOrRateLimit() {
        val raw402 = "Backup write failed: unexpected EOF at byte 1402 while reading archive"
        assertEquals("byte offset 1402 contains 402 but is not billing error", "GENERIC", guideForError(raw402).kind)

        val raw429 = "HTTP 400 invalid parameter: max_tokens=14290 exceeds limit"
        assertEquals("max_tokens=14290 contains 429 substring but is not rate limit", "GENERIC", guideForError(raw429).kind)

        val raw404 = "model file chunk 14045 missing"
        assertTrue(guideForError(raw404).kind != "MODEL_UNAVAILABLE")
    }

    @Test
    fun c19UnbalancedOrCompoundBalanceWordsNotMisclassifiedAsInsufficientBalance() {
        val raw1 = "Unbalanced parentheses or brackets in JSON tool arguments: expected closing bracket"
        assertEquals("unbalanced contains balance as substring, not account balance", "GENERIC", guideForError(raw1).kind)

        val raw2 = "counterbalance value out of range in physics calculation"
        assertEquals("GENERIC", guideForError(raw2).kind)
    }

    @Test
    fun c19StandardHttpCodesAndRealKeywordsPositiveControl() {
        assertEquals("OPEN_API_SETTINGS", guideForError("HTTP 401 Unauthorized key invalid").kind)
        assertEquals("OPEN_API_SETTINGS", guideForError("HTTP/1.1 401 Unauthorized").kind)
        assertEquals("BALANCE_INSUFFICIENT", guideForError("HTTP 402 insufficient balance").kind)
        assertEquals("BALANCE_INSUFFICIENT", guideForError("HTTP/1.1 402 Payment Required").kind)
        val g429 = guideForError("HTTP 429 Too Many Requests retry-after: 45")
        assertEquals("RETRY_AFTER_WAIT", g429.kind)
        assertTrue(g429.detail.contains("45"))
        assertEquals("MODEL_UNAVAILABLE", guideForError("model deepseek-foo not found 404").kind)
        assertEquals("MODEL_UNAVAILABLE", guideForError("model xxx 404").kind)
        assertEquals("COMPACT_CONTEXT", guideForError("context_length_exceeded maximum context").kind)
        assertEquals("STORAGE_FULL", guideForError("java.io.IOException: ENOSPC no space left on device").kind)
        assertEquals("NETWORK_INTERRUPTED", guideForError("java.net.SocketTimeoutException: connection reset").kind)
    }
}
