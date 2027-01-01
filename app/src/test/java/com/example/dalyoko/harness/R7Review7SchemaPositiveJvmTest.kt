package com.example.dalyoko.harness

import org.junit.Assert.assertTrue
import org.junit.Test

/** 非 RED 正对照（后置补充）：验证新边界修复未放宽本应通过的合法输入、未漏掉已正确的拒绝项。 */
class R7Review7SchemaPositiveJvmTest {
    private fun validate(schemaJson: String, argsJson: String): String? =
        validateToolCallArguments(ToolCall("c1", "t", argsJson), ToolSpec("t", "d", schemaJson))

    @Test
    fun requiredNullableMissingFieldStillRejected() {
        val err = validate("""{"type":"object","required":["note"],"properties":{"note":{"type":["string","null"]}}}""", """{}""")
        assertTrue("required + nullable 字段缺失仍必须拒绝，实际=$err", err != null)
    }

    @Test
    fun typeNullWithNullAllowed() {
        val err = validate("""{"type":"object","properties":{"note":{"type":"null"}}}""", """{"note":null}""")
        assertTrue("type=null 传 null 应允许，实际错误=$err", err == null)
    }

    @Test
    fun validAdditionalPropertiesIntegerAndNormalMaxLengthPass() {
        val err = validate(
            """{"type":"object","additionalProperties":{"type":"integer"},"properties":{"s":{"type":"string","maxLength":2}}}""",
            """{"s":"😀a","n":42}""",
        )
        assertTrue("合法整数额外属性与 2 码点字符串应通过，实际错误=$err", err == null)
    }

    @Test
    fun integerWithinDeclaredIntRangePasses() {
        val err = validate(
            """{"type":"object","properties":{"n":{"type":"integer","minimum":-2147483648,"maximum":2147483647}}}""",
            """{"n":2147483647}""",
        )
        assertTrue("Int 范围内整数应允许，实际错误=$err", err == null)
    }
}
