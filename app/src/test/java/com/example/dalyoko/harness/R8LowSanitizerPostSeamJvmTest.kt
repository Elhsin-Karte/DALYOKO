package com.example.dalyoko.harness

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 后置补充验证测试（明确标注为修复后接缝/边界验证，不冒充 TDD RED）。 */
class R8LowSanitizerPostSeamJvmTest {

    @Test
    fun windowsForwardSlashAndSingleSegmentPathsRedactedWithoutBreakingUrls() {
        val raw = "p1=C:/Users/bob/private-notes/secret.txt p2=C:\\topsecret.txt url=https://example.com/public/page version=8.6.2"
        val out = sanitizeDiagnosticText(raw)
        for (leak in listOf("bob", "private-notes", "secret.txt", "topsecret.txt")) {
            assertFalse("路径明文残留 [$leak]：$out", out.contains(leak))
        }
        assertTrue("应含路径脱敏占位符：$out", out.contains("<path-redacted>"))
        assertTrue("普通 https URL 不应被盘符正则误切碎：$out", out.contains("https://example.com/public/page"))
        assertTrue("非敏感 version 字段保留：$out", out.contains("version=8.6.2"))
    }

    @Test
    fun unclosedQuotedAuthorizationAndSingleQuotedHeadersRedactedWithMatchingQuotes() {
        val raw = "line1 Authorization: \"Bearer unclosed-token-abcdef999\n" +
            "line2 x-api-key: 'single-quote-secret-777'\n" +
            "line3 {\"Authorization\": \"Bearer closed-json-888\"}\n"
        val out = sanitizeDiagnosticText(raw)
        for (leak in listOf("unclosed-token-abcdef999", "single-quote-secret-777", "closed-json-888")) {
            assertFalse("头密钥残留 [$leak]：$out", out.contains(leak))
        }
        assertTrue("单引号输入应保持单引号占位：$out", out.contains("'<REDACTED>'"))
        assertTrue("双引号输入保持双引号占位：$out", out.contains("\"<REDACTED>\""))
        assertTrue("下一行普通文本保留：$out", out.contains("line2") && out.contains("line3"))
    }
}
