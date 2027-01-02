package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticSanitizerBoundaryRedTest {
    private val lf = 10.toChar()
    private val bs = 92.toChar()
    private val q = 34.toChar()

    @Test
    fun c33UrlUserInfoPasswordIsRedactedBeforeQueryStrippingAndPlainUrl() {
        val raw = "p1=https://alice:Sup3rSecretPass@example.com/v1/models?api_key=querysecret888 end" + lf +
            "p2=http://bob:AnotherPass99@example.org/simple"
        val out = sanitizeDiagnosticText(raw)
        assertFalse("userinfo 密码不得泄漏：$out", out.contains("Sup3rSecretPass"))
        assertFalse("userinfo 密码不得泄漏：$out", out.contains("AnotherPass99"))
        assertFalse(out.contains("alice"))
        assertFalse(out.contains("bob"))
        assertFalse(out.contains("querysecret888"))
        assertTrue(out.contains("example.com"))
        assertTrue(out.contains("example.org"))
        assertTrue(out.contains("<userinfo-redacted>@"))
    }

    @Test
    fun c33AndroidStoragePathWithSpacesDoesNotLeakFilenameTail() {
        val out = sanitizeDiagnosticText("path=/storage/emulated/0/Download/我的 秘密笔记.txt" + lf + "next=plain")
        assertFalse("含空格路径后半段不得残留：$out", out.contains("秘密笔记"))
        assertEquals("path=/storage/emulated/<path-redacted>" + lf + "next=plain", out)
    }

    @Test
    fun c33HomeUsersPathWithSpaceInUsernameRedactsWholeUsernameAndTail() {
        val out = sanitizeDiagnosticText("u=/Users/jing yi/私有 目录/密码 清单.txt" + lf + "status=OK")
        assertFalse("含空格用户名后半与目录不得残留：$out", out.contains("私有"))
        assertFalse(out.contains("密码"))
        assertEquals("u=/Users/<path-redacted>" + lf + "status=OK", out)
    }

    @Test
    fun c33StandardSanitizerRulesPositiveControl() {
        val quoted = sanitizeDiagnosticText("apiKey=" + q + "secret-value-123" + q + " versionName=8.6.2 status=OK")
        assertFalse(quoted.contains("secret-value-123"))
        assertTrue(quoted.contains("versionName=8.6.2"))
        assertTrue(quoted.contains("status=OK"))

        val urlOut = sanitizeDiagnosticText("url=https://example.com/public/page version=8.6.2")
        assertTrue(urlOut.contains("https://example.com/public/page"))
        assertTrue(urlOut.contains("version=8.6.2"))

        assertEquals("p=/storage/emulated/<path-redacted>", sanitizeDiagnosticText("p=/storage/emulated/0/a.txt"))

        val win = sanitizeDiagnosticText("win=C:" + bs + "Users" + bs + "bob" + bs + "secret.txt")
        assertFalse(win.contains("bob"))
        assertFalse(win.contains("secret.txt"))
        assertTrue(win.contains("<path-redacted>"))
    }
}
