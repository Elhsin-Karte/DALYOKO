package com.example.dalyoko.harness

import com.example.dalyoko.AppVersionInfo
import com.example.dalyoko.versionDisplayLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V832GuidesAndStopJvmTest {
    @Test
    fun reversibilityMappingCoversAllSevenReviewerCategories() {
        val edit = describeOperationReversibility("files_edit", """{"path":"a.txt"}""", overwrites = true)
        assertEquals("较高", edit.level)
        assertTrue(edit.hint.contains("修改前") || edit.hint.contains("快照"))

        val createNew = describeOperationReversibility("files_write", """{"path":"new.txt"}""", overwrites = false)
        assertEquals("有条件", createNew.level)
        assertTrue(createNew.hint.contains("后续"))

        val writeExisting = describeOperationReversibility("files_write", """{"path":"a.txt"}""", overwrites = true)
        assertEquals("较高", writeExisting.level)

        val externalWrite = describeOperationReversibility("files_write", """{"path":"/sdcard/outside.txt"}""", overwrites = true)
        assertEquals("视具体实现", externalWrite.level)
        assertTrue(externalWrite.hint.contains("无法") || externalWrite.hint.contains("外部"))

        val terminal = describeOperationReversibility(TerminalRunTool.TOOL_NAME, """{"command":"rm x"}""")
        assertEquals("不确定", terminal.level)
        assertTrue(terminal.hint.contains("快照外"))

        val externalApp = describeOperationReversibility("device_compose_message", """{}""")
        assertEquals("不确定", externalApp.level)
        assertTrue(externalApp.hint.contains("外部应用"))

        val sendDoc = describeOperationReversibility("model_file_upload")
        assertEquals("无法通过本地撤销追回", sendDoc.level)
        assertTrue(sendDoc.hint.contains("服务商"))

        val apiSpend = describeOperationReversibility("api_budget_spend")
        assertEquals("通常无法由客户端撤回", apiSpend.level)
        assertTrue(apiSpend.hint.contains("费用"))
        assertTrue(reversibilityBadgeText(edit).contains("可恢复程度"))
    }

    @Test
    fun stopSummaryBeforeAnyNetworkRequestStatesNotSentAndRemainingSteps() {
        val text = buildStopSummaryText(
            StopSummaryInput(
                generatedChars = 0, modelRequestsStarted = 0, lastModelRequestCompleted = false,
                committedFileOpsCount = 0, filesTouchedCount = 0, remainingPlannedSteps = 3,
            ),
        )
        assertTrue(text.contains("任务已停止"))
        assertTrue("未发送请求时应明确说明尚未发送：$text", text.contains("尚未发送") || text.contains("未发送"))
        assertTrue("应说明未执行剩余步骤数：$text", text.contains("3") && text.contains("剩余"))
        assertFalse("未发请求不得声称服务商已计费：$text", text.contains("已经计费"))
    }

    @Test
    fun stopSummaryAfterPartialStreamAndFileEditsReportsCharsBillingAndRollbackScope() {
        val text = buildStopSummaryText(
            StopSummaryInput(
                generatedChars = 1284, modelRequestsStarted = 2, lastModelRequestCompleted = false,
                committedFileOpsCount = 2, filesTouchedCount = 2, remainingPlannedSteps = 3,
                cancelledDuringToolExecution = false,
            ),
        )
        assertTrue(text.contains("1284"))
        assertTrue("部分生成 + 请求已发送未结束需提示可能计费：$text", text.contains("服务商") && text.contains("计费"))
        assertTrue(text.contains("2") && (text.contains("文件") || text.contains("修改")))
        assertTrue("文件修改说明需提及可撤销/快照：$text", text.contains("撤销") || text.contains("快照"))
        assertTrue(text.contains("剩余"))
    }

    @Test
    fun errorGuideMapsAllEightReviewerCategoriesWithoutLeakingRawSecrets() {
        val cases = listOf(
            Triple("HTTP 401 Unauthorized key sk-canarysecretvalue123456", "OPEN_API_SETTINGS", "设置"),
            Triple("HTTP 429 Too Many Requests retry-after: 45", "RETRY_AFTER_WAIT", "45"),
            Triple("context length exceeded maximum tokens", "COMPACT_CONTEXT", "压缩"),
            Triple("java.net.SocketTimeoutException: network connection reset", "NETWORK_INTERRUPTED", "保留"),
            Triple("java.io.IOException: ENOSPC No space left on device", "STORAGE_FULL", "空间"),
            Triple("部分备份：3 个附件缺失", "MISSING_ATTACHMENTS", "缺失"),
            Triple("当前内容与本轮最终内容不一致：文件被外部修改", "EXTERNAL_FILE_CONFLICT", "副本"),
            Triple("当前模型不支持图片输入", "IMAGE_MODEL_UNSUPPORTED", "图片"),
        )
        for ((raw, expectedKind, expectedText) in cases) {
            val g = guideForError(raw)
            assertEquals("原始错误=$raw", expectedKind, g.kind)
            assertTrue("$raw 详情或按钮应包含 $expectedText：${g.detail}|${g.actionLabel}", (g.detail + g.actionLabel).contains(expectedText))
            assertFalse("不得原样回显可能含密钥/敏感正文的原始错误：${g.detail}", g.detail.contains("sk-canarysecretvalue123456"))
            assertTrue(g.title.isNotBlank() && g.actionLabel.isNotBlank())
        }
        assertTrue(guideForError(null).title.isNotBlank())
    }

    @Test
    fun diagnosticSanitizerStripsKeysBearerUrlQueriesAndUserPaths() {
        val raw = buildString {
            appendLine("版本 versionName=8.3.2 Database 11")
            appendLine("key=sk-live-abcdef1234567890XYZ Authorization: Bearer tok_secret_999abc")
            appendLine("url=https://api.example.com/v1/upload?api_key=querysecret777&sig=abc999")
            appendLine("path1=/storage/emulated/0/Android/data/private-dir/私人文档秘密.txt")
            appendLine("path2=C:\\Users\\ASUS\\Desktop\\我的密码本.txt")
            appendLine("extra=EXTRA_SECRET_XYZ_999 body=CANARY_CHAT_BODY_555")
        }
        val out = sanitizeDiagnosticText(raw, extraSecrets = listOf("EXTRA_SECRET_XYZ_999", "CANARY_CHAT_BODY_555"))
        assertTrue(out.contains("versionName=8.3.2") && out.contains("Database 11"))
        for (forbidden in listOf(
            "sk-live-abcdef1234567890XYZ", "tok_secret_999abc", "querysecret777", "api_key=querysecret777",
            "私人文档秘密", "private-dir", "我的密码本", "Users\\ASUS", "EXTRA_SECRET_XYZ_999", "CANARY_CHAT_BODY_555",
        )) {
            assertFalse("脱敏后不得包含 $forbidden：\n$out", out.contains(forbidden))
        }
        assertFalse("不得残留明文 Authorization Bearer 头值：\n$out", Regex("Authorization\\s*:\\s*Bearer\\s+(?!REDACTED|<)\\S+").containsMatchIn(out))
    }

    @Test
    fun diagnosticFormatterIncludesRequiredSectionsAndVersionLinesExact() {
        val input = DiagnosticReportInput(
            versionName = "8.3.2", versionCode = 80302L, gitSha = "abc1234", channelLabel = "Beta", signatureLabel = "Debug 签名证书",
            androidRelease = "16", sdkInt = 36, abi = "x86_64", availableStorageMb = 6_800L, databaseVersion = 11,
            runStatusCounts = mapOf("COMPLETED" to 12, "FAILED" to 2), activeTasks = 0, recentErrorCategory = "HTTP_401",
            providerTypeLabel = "DEEPSEEK", backupHealthSummary = "上次备份完整性：已验证", appMemoryUsedMb = 210L,
            processRecoveryNote = "启动恢复已完成，未自动重跑付费任务",
        )
        val text = formatDiagnosticReport(input)
        for (needle in listOf("8.3.2", "80302", "abc1234", "36", "x86_64", "可用存储", "11", "COMPLETED", "HTTP_401", "DEEPSEEK", "备份", "内存", "恢复")) {
            assertTrue("诊断报告应包含 $needle：\n$text", text.contains(needle))
        }
        assertTrue("报告需声明默认排除敏感数据", text.contains("默认排除") || text.contains("已脱敏"))

        val lines = versionDisplayLines(
            AppVersionInfo("8.3.2", 80302L, "abc1234", "2026-12-28", "Beta", 11, isDebuggable = true, signatureLabel = "Debug 签名证书"),
        )
        assertEquals("DALЁKO 8.3.2 Beta", lines[0])
        assertEquals("Build 80302 · abc1234", lines[1])
        assertEquals("Database 11", lines[2])
        assertEquals("更新日期 2026-12-28", lines[3])
    }
}
