package com.example.dalyoko.data

import com.example.dalyoko.data.budget.PricingStatuses
import com.example.dalyoko.data.budget.SettlementStates
import com.example.dalyoko.data.budget.UsageCsvExporter
import com.example.dalyoko.data.local.UsageLedgerEntryEntity
import com.example.dalyoko.harness.trial.TrialFormatChecks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvFormulaSafetyTest {
    private fun ledgerRow(label: String, fxSource: String = "人民币原币", model: String = "deepseek-flash") = UsageLedgerEntryEntity(
        attemptId = "a1", logicalRequestId = "l1", parentAttemptId = null, poolKey = "pool",
        runId = "r1", conversationId = "c1", workspaceKey = "default", kind = "MAIN",
        providerProfileId = "deepseek", providerLabel = label, baseUrl = "https://api.deepseek.com/",
        endpointHost = "api.deepseek.com", model = model, currency = "CNY",
        pricingStatus = PricingStatuses.PRICED, settlementState = SettlementStates.SETTLED,
        promptTokens = 100, cacheHitTokens = 50, cacheMissTokens = 50, cacheWriteTokens = 0,
        completionTokens = 20, reasoningTokens = 5, originalAmountMicros = -100,
        settledCostMicros = -100, reservedCostMicros = 1000, maxTokensReserved = 512,
        dayKey = "2026-12-28", priceSnapshotJson = "{}", estimateBreakdownJson = "{}",
        createdAt = 1000L, updatedAt = 2000L, settledAt = 2000L,
    )

    @Test
    fun neutralizerEscapesFormulasAndKeepsNumbersPlain() {
        assertEquals("'=1+1", CsvFormulaSafety.neutralizeFormula("=1+1"))
        assertEquals("'+HYPERLINK(\"http://evil\")", CsvFormulaSafety.neutralizeFormula("+HYPERLINK(\"http://evil\")"))
        assertEquals("'@SUM(A1)", CsvFormulaSafety.neutralizeFormula("@SUM(A1)"))
        assertEquals("'-2+3", CsvFormulaSafety.neutralizeFormula("-2+3"))
        assertEquals("'  =cmd", CsvFormulaSafety.neutralizeFormula("  =cmd"))
        assertEquals("'\t=x", CsvFormulaSafety.neutralizeFormula("\t=x"))
        // Pure numeric strings must NOT get apostrophe so spreadsheet keeps numeric sorting/math.
        assertEquals("-3.5", CsvFormulaSafety.neutralizeFormula("-3.5"))
        assertEquals("42", CsvFormulaSafety.neutralizeFormula("42"))
        assertEquals("普通标签", CsvFormulaSafety.neutralizeFormula("普通标签"))
    }

    @Test
    fun ledgerCsvExportNeutralizesFormulaStringsAndKeepsNumericColumnsNumeric() {
        val csv = UsageCsvExporter.export(listOf(ledgerRow(label = "=WEBSERVICE(\"http://evil\")")))
        assertTrue("恶意公式 providerLabel 必须以单引号前缀失效：$csv", csv.contains("'=WEBSERVICE("))
        assertFalse("未加引号的裸公式单元格不得出现在行首或逗号后", csv.split(',').any { it.startsWith("=") })

        val csv2 = UsageCsvExporter.export(listOf(ledgerRow(label = "正常标签", model = "m")))
        assertTrue("负数金额列必须保持纯数字不被加单引号", csv2.contains(",-100,"))

        val csv3 = UsageCsvExporter.export(listOf(ledgerRow(label = "DeepSeek,官方")))
        assertTrue("含逗号常规标签保持标准 CSV 引号转义", csv3.contains("\"DeepSeek,官方\""))
    }

    @Test
    fun markdownTableCsvNeutralizesModelGeneratedFormulaCells() {
        val md = """
            | 名称 | 数值 |
            | --- | --- |
            | =1+1 | -2.5 |
            | +cmd | 正常 |
            | @exec | "引号,逗号" |
        """.trimIndent()
        val csv = TrialFormatChecks.markdownToCsv(md)
        val lines = csv.trim().lines()
        assertEquals(4, lines.size)
        assertTrue("模型输出 '=1+1' 必须被中和：${lines[1]}", lines[1].startsWith("'=1+1,"))
        assertTrue("负数字符串数值 -2.5 保持数值不加单引号", lines[1].contains(",-2.5"))
        assertTrue(lines[2].startsWith("'+cmd,"))
        assertTrue(lines[3].startsWith("'@exec,"))
        assertTrue("含引号逗号的 CSV 标准转义保持正确：${lines[3]}", lines[3] == "'@exec,\"\"\"引号,逗号\"\"\"")
    }
}
