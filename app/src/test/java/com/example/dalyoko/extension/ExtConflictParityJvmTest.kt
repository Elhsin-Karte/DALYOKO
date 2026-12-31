package com.example.dalyoko.extension

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class ParityMemStore : ExtensionStateStore {
    private val flow = MutableStateFlow<Map<String, String>>(emptyMap())
    override val updates: Flow<Map<String, String>> = flow.map { it.toMap() }
    override suspend fun readAll(): Map<String, String> = flow.value.toMap()
    override suspend fun put(key: String, value: String) { flow.update { cur -> cur + (key to value) } }
    override suspend fun remove(key: String) { flow.update { cur -> cur - key } }
}

/** 修正版等价 parity 测试（补齐 repo.add(B) 前置，使冲突判断真正被执行；RED 在 b8c0ca58 未修生产代码上实测）。 */
class ExtConflictParityJvmTest {
    private val json = Json

    private fun itemEl(id: String, command: String = "dk-dup", body: String = "正文", version: String = "1.0.0", minHostApi: Int = 1): JsonObject =
        buildJsonObject {
            put("id", id)
            put("version", version)
            put("minHostApi", minHostApi)
            put("kind", "prompt")
            put("title", "标题")
            put("author", "作者")
            put("category", "测试")
            put("command", command)
            put("description", "描述")
            put("body", body)
        }

    private fun catalogText(vararg items: JsonObject): String =
        "{\"schemaVersion\":1,\"items\":" + json.encodeToString(JsonArray.serializer(), JsonArray(items.toList())) + "}"

    @Test
    fun extBug1NeedsReviewOtherParityAllowsCommandEnable() = runBlocking {
        val scope = ExtensionScope("real", "ws")
        val v1 = ExtensionCatalogParser.parse(catalogText(itemEl(id = "dalyoko.a"), itemEl(id = "dalyoko.b", body = "B正文")))
        val store = ParityMemStore()
        val repo1 = ExtensionRepository(store, initialCatalogItems = v1)
        assertNull(repo1.add("dalyoko.a", scope))
        assertNull(repo1.add("dalyoko.b", scope))
        assertNull(repo1.enable("dalyoko.a", scope))

        val v2 = ExtensionCatalogParser.parse(
            catalogText(itemEl(id = "dalyoko.a", version = "2.0.0", body = "A正文v2"), itemEl(id = "dalyoko.b", version = "1.0.0", body = "B正文")),
        )
        val repo2 = ExtensionRepository(store, initialCatalogItems = v2)
        val aSnap = repo2.stateOf("dalyoko.a", scope)!!
        assertEquals(ExtensionStatus.NEEDS_REVIEW, aSnap.status)
        assertTrue(aSnap.enabledIntent)
        assertFalse(aSnap.enabledEffective)
        assertTrue(repo2.stateOf("dalyoko.b", scope)!!.isAdded)

        val errB = repo2.enable("dalyoko.b", scope)
        assertNull("对方未有效启用时不得按旧 enabledIntent 拦截 B：$errB", errB)
        assertTrue(repo2.stateOf("dalyoko.b", scope)!!.enabledEffective)
        Unit
    }

    @Test
    fun extBug1HostUnsupportedOtherParityAllowsCommandEnable() = runBlocking {
        val scope = ExtensionScope("real", "ws")
        val v1 = ExtensionCatalogParser.parse(catalogText(itemEl(id = "dalyoko.a"), itemEl(id = "dalyoko.b", body = "B正文")))
        val store = ParityMemStore()
        val repo1 = ExtensionRepository(store, initialCatalogItems = v1)
        assertNull(repo1.add("dalyoko.a", scope))
        assertNull(repo1.add("dalyoko.b", scope))
        assertNull(repo1.enable("dalyoko.a", scope))

        val v2 = ExtensionCatalogParser.parse(
            catalogText(itemEl(id = "dalyoko.a", minHostApi = 99), itemEl(id = "dalyoko.b", body = "B正文")),
        )
        val repo2 = ExtensionRepository(store, initialCatalogItems = v2, hostApi = 1)
        val aSnap = repo2.stateOf("dalyoko.a", scope)!!
        assertEquals(ExtensionStatus.HOST_UNSUPPORTED, aSnap.status)
        assertFalse(aSnap.enabledEffective)
        assertTrue(repo2.stateOf("dalyoko.b", scope)!!.isAdded)

        val errB = repo2.enable("dalyoko.b", scope)
        assertNull("对方未有效启用（HOST_UNSUPPORTED）时不得拦截 B：$errB", errB)
        Unit
    }
}
