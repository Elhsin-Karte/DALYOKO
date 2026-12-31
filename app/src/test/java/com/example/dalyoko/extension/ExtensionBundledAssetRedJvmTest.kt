package com.example.dalyoko.extension

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.fail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionBundledAssetRedJvmTest {
    private fun loadCatalogFile(): File {
        val candidates = listOf(
            File("src/main/assets/extensions/bundled_extensions_v1.json"),
            File("app/src/main/assets/extensions/bundled_extensions_v1.json"),
        )
        val found = candidates.firstOrNull { it.isFile }
        if (found == null) {
            throw AssertionError("内置扩展目录资产缺失：extensions/bundled_extensions_v1.json 不存在于 APK 源资产目录")
        }
        return found
    }

    @Test
    fun bundledCatalogAssetExistsWithThreePromptSkills() {
        val f = loadCatalogFile()
        val bytes = f.readBytes()
        assertTrue("目录原始字节不得超过 512 KiB，实际 ${bytes.size}", bytes.size <= 512 * 1024)
        val root = Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        assertEquals("1", root["schemaVersion"]?.jsonPrimitive?.content)
        val items = root["items"] as? JsonArray ?: error("items 必须是数组")
        assertEquals(3, items.size)
        val expected = mapOf(
            "dalyoko.handoff" to "dk-handoff",
            "dalyoko.study" to "dk-study",
            "dalyoko.check" to "dk-check",
        )
        val seenIds = hashSetOf<String>()
        val forbiddenKeys = setOf("script", "shell", "commandLine", "exec", "permissions", "url", "remoteUrl", "tools", "entry")
        val byId = linkedMapOf<String, JsonObject>()
        for (el in items) {
            val obj = el.jsonObject
            val id = obj["id"]!!.jsonPrimitive.content
            assertTrue("扩展 ID 重复: $id", seenIds.add(id))
            byId[id] = obj
            assertEquals("prompt", obj["kind"]?.jsonPrimitive?.content)
            val cmd = obj["command"]?.jsonPrimitive?.content.orEmpty()
            assertTrue("非法命令格式: $cmd", cmd.matches(Regex("^dk-[a-z0-9-]+$")) && cmd.length <= 40)
            val body = obj["body"]?.jsonPrimitive?.content.orEmpty()
            assertTrue("正文不能为空: $id", body.isNotBlank())
            assertTrue("正文不能超过 12000 字符: $id", body.length <= 12_000)
            assertTrue("作者不能为空", obj["author"]?.jsonPrimitive?.content?.isNotBlank() == true)
            assertTrue("标题不能为空", obj["title"]?.jsonPrimitive?.content?.isNotBlank() == true)
            assertTrue("说明不能为空", obj["description"]?.jsonPrimitive?.content?.isNotBlank() == true)
            assertEquals(1, obj["minHostApi"]?.jsonPrimitive?.intOrNull)
            assertNotNull(obj["version"]?.jsonPrimitive?.content)
            for (bad in forbiddenKeys) {
                assertTrue("首版不允许携带脚本/远程/权限/工具字段 $bad (扩展 $id)", bad !in obj)
            }
        }
        assertEquals(expected.keys, byId.keys)
        for ((id, cmd) in expected) {
            assertEquals(cmd, byId[id]!!["command"]!!.jsonPrimitive.content)
        }
    }
}
