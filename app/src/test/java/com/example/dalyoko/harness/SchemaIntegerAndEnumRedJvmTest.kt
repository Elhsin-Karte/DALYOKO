package com.example.dalyoko.harness

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SchemaIntegerAndEnumRedJvmTest {
    private fun validate(schemaJson: String, argsJson: String): String? =
        validateToolCallArguments(ToolCall("c1", "t", argsJson), ToolSpec("t", "d", schemaJson))

    @Test
    fun c4_integerTypeAcceptsZeroFractionDecimalAndExponent() {
        val schema = """{"type":"object","properties":{"n":{"type":"integer"}}}"""
        assertNull("JSON Schema integer 应接受零小数部分数值 3.0", validate(schema, """{"n":3.0}"""))
        assertNull("JSON Schema integer 应接受指数整数形式 1e2", validate(schema, """{"n":1e2}"""))
        assertNull("JSON Schema integer 应接受 -2.0", validate(schema, """{"n":-2.0}"""))
        assertNotNull("非整数值 3.5 仍必须拒绝", validate(schema, """{"n":3.5}"""))
    }

    @Test
    fun c4_enumNumericEqualityMatchesByValueNotStringFormatting() {
        val schema = """{"type":"object","properties":{"mode":{"enum":[1,2,5]}}}"""
        assertNull("enum [1,2,5] 应按数值相等接受 1.0", validate(schema, """{"mode":1.0}"""))
        assertNull("enum [1,2,5] 应按数值相等接受 2.0", validate(schema, """{"mode":2.0}"""))
        assertNotNull("enum 越界值 3 仍必须拒绝", validate(schema, """{"mode":3}"""))
    }

    @Test
    fun c4_nonIntegralStringBoolAndEnumStringContractUnchanged() {
        val intSchema = """{"type":"object","properties":{"n":{"type":"integer"}}}"""
        assertNotNull("字符串 \"3\" 不能当 integer", validate(intSchema, """{"n":"3"}"""))
        assertNotNull("布尔 true 不能当 integer", validate(intSchema, """{"n":true}"""))
        assertNotNull("3.5 不能当 integer", validate(intSchema, """{"n":3.5}"""))
        val enumSchema = """{"type":"object","properties":{"s":{"enum":["a","b"]}}}"""
        assertNull("字符串枚举命中应通过", validate(enumSchema, """{"s":"a"}"""))
        assertNotNull("字符串枚举大小写不同仍拒绝", validate(enumSchema, """{"s":"A"}"""))
    }
}
