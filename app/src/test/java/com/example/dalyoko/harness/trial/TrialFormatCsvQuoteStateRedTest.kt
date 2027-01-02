package com.example.dalyoko.harness.trial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialFormatCsvQuoteStateRedTest {
    private val q = 34.toChar()
    private val cr = 13.toChar()
    private val lf = 10.toChar()

    @Test
    fun c14GarbageAfterClosingQuoteIsRejectedNotMergedIntoField() {
        val malformed = "${q}a${q}b,1" + lf
        assertNull("garbage right after closing quote must be rejected, not merged into field", parseCsv(malformed))
        val gate = TrialFormatChecks.verifyNonPdf("CSV", ("名称,数值" + lf + "${q}甲${q}尾巴,1" + lf).toByteArray(Charsets.UTF_8))
        assertFalse("verifyNonPdf must reject text after closing quote, got $gate", gate.first)
        assertTrue(gate.second.contains("引号"))
        assertNull(parseCsv("${q}a${q} ,1" + lf))
        assertNull(parseCsv("${q}${q}x,1" + lf))
    }

    @Test
    fun c14QuotedTrailingCarriageReturnInLastColumnPreserved() {
        val text = listOf("k,v", "${q}a${cr}${q},1", "${q}x${q},${q}尾行${cr}${q}", "").joinToString(lf.toString())
        val rows = TrialFormatChecks.parseCsvRecords(text)
        assertNotNull(rows)
        assertEquals(listOf("a${cr}", "1"), rows!![1])
        assertEquals("尾行${cr}", rows[2][1])
        assertEquals(listOf(listOf("k", "v"), listOf("a${cr}", "1"), listOf("x", "尾行${cr}")), rows)
        val atEof = TrialFormatChecks.parseCsvRecords(listOf("k,v", "${q}x${q},${q}尾行${cr}${q}").joinToString(lf.toString()))
        assertEquals("尾行${cr}", atEof!![1][1])
    }

    @Test
    fun c14LoneCarriageReturnSeparatorAndEofEmptyQuotedRecord() {
        assertEquals(listOf(listOf("a", "b"), listOf("1", "2")), TrialFormatChecks.parseCsvRecords("a,b${cr}1,2${cr}"))
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", "a,b${cr}1,2${cr}".toByteArray(Charsets.UTF_8)).first)
        assertEquals(listOf(listOf("a", "b"), listOf("1", "2")), TrialFormatChecks.parseCsvRecords("a,b${cr}${lf}1,2${lf}"))
        val eofEmptyQuoted = TrialFormatChecks.parseCsvRecords("h${lf}${q}${q}")
        assertEquals(listOf(listOf("h"), listOf("")), eofEmptyQuoted)
        assertEquals("CSV 格式检查通过（共 2 行 × 1 列）", TrialFormatChecks.verifyNonPdf("CSV", "h${lf}${q}${q}".toByteArray(Charsets.UTF_8)).second)
    }

    @Test
    fun c14StandardQuotedEscapedMultilineAndSafetyPositiveControl() {
        val basic = listOf("${q}a,b${q},c", "${q}1${q}${q}2${q},3").joinToString(lf.toString()) + lf
        assertEquals(listOf(listOf("a,b", "c"), listOf("1${q}2", "3")), TrialFormatChecks.parseCsvRecords(basic))
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", "名称,数值${cr}${lf}A,1${cr}${lf}B,2${cr}${lf}".toByteArray(Charsets.UTF_8)).first)
        val multiline = listOf("a,b${cr}", "${q}x${cr}", "y${q},2${cr}", "").joinToString(lf.toString())
        assertEquals(listOf(listOf("a", "b"), listOf("x${cr}${lf}y", "2")), TrialFormatChecks.parseCsvRecords(multiline))
        assertNull(TrialFormatChecks.parseCsvRecords("A,B${lf}${q}未闭合,1${lf}"))
        assertNull(TrialFormatChecks.parseCsvRecords("a${q}b,c${lf}"))
        val mdTable = "| 名称 | 数量 |${lf}| --- | --- |${lf}| 甲 | 1 |${lf}| 乙 | 2 |${lf}"
        assertTrue(TrialFormatChecks.verifyNonPdf("CSV", TrialFormatChecks.markdownToCsv(mdTable).toByteArray(Charsets.UTF_8)).first)
    }

    private fun parseCsv(text: String) = TrialFormatChecks.parseCsvRecords(text)
}
