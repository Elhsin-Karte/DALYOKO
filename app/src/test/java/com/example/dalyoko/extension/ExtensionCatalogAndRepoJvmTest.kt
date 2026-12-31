package com.example.dalyoko.extension

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class InMemoryExtensionStateStore : ExtensionStateStore {
    private val flow = MutableStateFlow<Map<String, String>>(emptyMap())
    override val updates: Flow<Map<String, String>> = flow.map { it.toMap() }
    override suspend fun readAll(): Map<String, String> = flow.value.toMap()
    override suspend fun put(key: String, value: String) { flow.value = flow.value + (key to value) }
    override suspend fun remove(key: String) { flow.value = flow.value - key }
}

class ExtensionCatalogAndRepoJvmTest {
    private val json = Json

    private fun itemEl(
        id: String = "dalyoko.test",
        command: String = "dk-test",
        body: String = "这是测试模板正文",
        version: String = "1.0.0",
        minHostApi: Int = 1,
        kind: String = "prompt",
        extra: Pair<String, JsonElement>? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("version", version)
        put("minHostApi", minHostApi)
        put("kind", kind)
        put("title", "测试模板")
        put("author", "DALЁKO")
        put("category", "测试")
        put("command", command)
        put("description", "用于单元测试的模板")
        put("body", body)
        put("exampleArgs", "示例参数")
        if (extra != null) put(extra.first, extra.second)
    }

    private fun catalogText(vararg items: JsonObject): String =
        buildString {
            append("{\"schemaVersion\":1,\"items\":")
            append(json.encodeToString(JsonArray.serializer(), JsonArray(items.toList())))
            append("}")
        }

    private fun expectCatalogError(block: () -> Unit): ExtensionCatalogException {
        try {
            block()
            fail("预期应抛出 ExtensionCatalogException，但成功返回了")
            throw AssertionError("unreachable")
        } catch (e: ExtensionCatalogException) {
            assertTrue("错误信息应具体非空", !e.message.isNullOrBlank())
            return e
        }
    }

    @Test
    fun validCatalogAcceptsExactBodyLimitAndOptionalExampleFields() {
        val body12000 = "正".repeat(12_000)
        val text = catalogText(itemEl(body = body12000))
        val parsed = ExtensionCatalogParser.parse(text)
        assertEquals(1, parsed.size)
        assertEquals(12_000, parsed[0].body.length)
        assertEquals("", parsed[0].exampleInput)
        assertEquals("", parsed[0].exampleOutput)
        assertEquals(sha256HexUtf8(body12000), parsed[0].bodySha256)
        assertTrue(parsed[0].hostSupported)
    }

    @Test
    fun rejectsSizeAndCountAndBodyOverflowWithoutTruncation() {
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl()), rawByteCount = MAX_CATALOG_BYTES + 1) }
        expectCatalogError {
            ExtensionCatalogParser.parse(ByteArray(MAX_CATALOG_BYTES + 1) { 'a'.code.toByte() })
        }
        val many = (1..(MAX_CATALOG_ITEMS + 1)).map { itemEl(id = "dalyoko.item$it") }.toTypedArray()
        val eCount = expectCatalogError { ExtensionCatalogParser.parse(catalogText(*many)) }
        assertTrue(eCount.message!!.contains("100"))
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(body = "长".repeat(MAX_BODY_CHARS + 1)))) }
        expectCatalogError {
            val longTitleObj = buildJsonObject {
                itemEl().forEach { (k, v) -> put(k, v) }
                put("title", "标".repeat(81))
            }
            ExtensionCatalogParser.parse(catalogText(longTitleObj))
        }
    }

    @Test
    fun rejectsInvalidSchemaDuplicateIdKindCommandIdVersionAndHostApi() {
        expectCatalogError {
            val s = catalogText(itemEl()).replace("\"schemaVersion\":1", "\"schemaVersion\":2")
            ExtensionCatalogParser.parse(s)
        }
        expectCatalogError {
            val s = catalogText(itemEl()).replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\"")
            ExtensionCatalogParser.parse(s)
        }
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(id = "dalyoko.a"), itemEl(id = "dalyoko.a", command = "dk-other"))) }
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(kind = "script"))) }
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(kind = "tool"))) }
        for (badCmd in listOf("handoff", "DK-HANDOFF", "dk_bad", "dk-", "dk-has space", "dk-" + "a".repeat(38))) {
            expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(command = badCmd))) }
        }
        for (badId in listOf("handoff", "Dalyoko.handoff", "dalyoko.", "dalyoko..x")) {
            expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(id = badId))) }
        }
        for (badVer in listOf("1", "1.0", "v1.0.0", "01.0.0", "1.0.0;rm")) {
            expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(version = badVer))) }
        }
        assertEquals(1, ExtensionCatalogParser.parse(catalogText(itemEl(version = "1.2.3-beta.1"))).size)
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(minHostApi = 0))) }
        expectCatalogError {
            val s = catalogText(itemEl()).replace("\"minHostApi\":1", "\"minHostApi\":\"1\"")
            ExtensionCatalogParser.parse(s)
        }
        assertEquals(2, ExtensionCatalogParser.parse(catalogText(itemEl(minHostApi = 2))).first().minHostApi)
        expectCatalogError { ExtensionCatalogParser.parse(catalogText(itemEl(body = "   "))) }
        expectCatalogError { ExtensionCatalogParser.parse("not-json{") }
    }

    @Test
    fun rejectsScriptPermissionRemoteAndToolFields() {
        for (key in listOf("script", "shell", "commandLine", "url", "remoteUrl", "permissions", "tools", "entry", "exec")) {
            val obj = itemEl(extra = key to kotlinx.serialization.json.JsonPrimitive("anything"))
            expectCatalogError { ExtensionCatalogParser.parse(catalogText(obj)) }
        }
    }

    private fun sampleItems(): List<ExtensionItem> = ExtensionCatalogParser.parse(
        catalogText(
            itemEl(id = "dalyoko.handoff", command = "dk-handoff", body = "交接正文"),
            itemEl(id = "dalyoko.study", command = "dk-study", body = "复盘正文"),
        ),
    )

    @Test
    fun repositoryStateMachineAndEnvironmentWorkspaceIsolation() = runBlocking {
        val store = InMemoryExtensionStateStore()
        val repo = ExtensionRepository(store, initialCatalogItems = sampleItems())
        val realA = ExtensionScope("real", "ws-A")
        val realB = ExtensionScope("real", "ws-B")
        val demoA = ExtensionScope("demo", "ws-A")

        assertEquals(ExtensionStatus.NOT_ADDED, repo.stateOf("dalyoko.handoff", realA)!!.status)
        assertTrue(repo.enabledItems(realA).isEmpty())

        assertNull(repo.add("dalyoko.handoff", realA))
        assertEquals(ExtensionStatus.ADDED_DISABLED, repo.stateOf("dalyoko.handoff", realA)!!.status)
        assertFalse(repo.stateOf("dalyoko.handoff", realA)!!.enabledEffective)
        assertTrue("添加后默认未启用", repo.enabledItems(realA).isEmpty())

        assertNull(repo.enable("dalyoko.handoff", realA))
        assertEquals(ExtensionStatus.ENABLED, repo.stateOf("dalyoko.handoff", realA)!!.status)
        assertEquals(listOf("dalyoko.handoff"), repo.enabledItems(realA).map { it.id })

        assertEquals(ExtensionStatus.NOT_ADDED, repo.stateOf("dalyoko.handoff", realB)!!.status)
        assertEquals(ExtensionStatus.NOT_ADDED, repo.stateOf("dalyoko.handoff", demoA)!!.status)
        assertTrue(repo.enabledItems(realB).isEmpty())
        assertTrue(repo.enabledItems(demoA).isEmpty())

        assertNull(repo.disable("dalyoko.handoff", realA))
        assertEquals(ExtensionStatus.ADDED_DISABLED, repo.stateOf("dalyoko.handoff", realA)!!.status)
        assertNull(repo.enable("dalyoko.handoff", realA))

        store.put("unrelated_non_extension_key", "preserve-me")
        assertNull(repo.remove("dalyoko.handoff", realA))
        assertEquals(ExtensionStatus.NOT_ADDED, repo.stateOf("dalyoko.handoff", realA)!!.status)
        assertEquals("preserve-me", store.readAll()["unrelated_non_extension_key"])
        assertTrue(repo.items.none { it.id != "dalyoko.handoff" && it.id != "dalyoko.study" })

        // Remove must NOT touch the other extension's added state
        repo.add("dalyoko.study", realA)
        assertTrue(repo.stateOf("dalyoko.study", realA)!!.isAdded)
        assertFalse(repo.stateOf("dalyoko.handoff", realA)!!.isAdded)

        // Restart with same store restores enabled flags
        assertNull(repo.add("dalyoko.handoff", realA))
        assertNull(repo.enable("dalyoko.handoff", realA))
        val repo3 = ExtensionRepository(store, initialCatalogItems = sampleItems())
        assertTrue(repo3.stateOf("dalyoko.handoff", realA)!!.enabledEffective)
    }

    @Test
    fun upgradeNeedsReviewBlocksUntilAcknowledgedAndRespectsIntent() = runBlocking {
        val store = InMemoryExtensionStateStore()
        val scope = ExtensionScope("real", "ws")
        val v1 = sampleItems()
        val r1 = ExtensionRepository(store, initialCatalogItems = v1)
        r1.add("dalyoko.handoff", scope)
        r1.enable("dalyoko.handoff", scope)
        assertTrue(r1.stateOf("dalyoko.handoff", scope)!!.enabledEffective)

        val bodyChanged = v1.map { if (it.id == "dalyoko.handoff") it.copy(body = "升级后的新正文") else it }
        val r2 = ExtensionRepository(store, initialCatalogItems = bodyChanged)
        val s2 = r2.stateOf("dalyoko.handoff", scope)!!
        assertEquals(ExtensionStatus.NEEDS_REVIEW, s2.status)
        assertTrue(s2.enabledIntent)
        assertFalse(s2.enabledEffective)
        assertTrue(r2.enabledItems(scope).isEmpty())
        assertNotNull(r2.enable("dalyoko.handoff", scope))
        assertNull(r2.acknowledgeReview("dalyoko.handoff", scope))
        assertEquals(ExtensionStatus.ENABLED, r2.stateOf("dalyoko.handoff", scope)!!.status)

        val verChanged = bodyChanged.map { if (it.id == "dalyoko.handoff") it.copy(version = "1.1.0") else it }
        val r3 = ExtensionRepository(store, initialCatalogItems = verChanged)
        assertEquals(ExtensionStatus.NEEDS_REVIEW, r3.stateOf("dalyoko.handoff", scope)!!.status)
        assertNull(r3.reviewAndEnable("dalyoko.handoff", scope))
        assertTrue(r3.stateOf("dalyoko.handoff", scope)!!.enabledEffective)

        // Disabled intent stays disabled after review acknowledgment
        r3.disable("dalyoko.handoff", scope)
        val verChanged2 = verChanged.map { if (it.id == "dalyoko.handoff") it.copy(version = "1.2.0") else it }
        val r4 = ExtensionRepository(store, initialCatalogItems = verChanged2)
        assertEquals(ExtensionStatus.NEEDS_REVIEW, r4.stateOf("dalyoko.handoff", scope)!!.status)
        assertFalse(r4.stateOf("dalyoko.handoff", scope)!!.enabledIntent)
        assertNull(r4.acknowledgeReview("dalyoko.handoff", scope))
        assertEquals(ExtensionStatus.ADDED_DISABLED, r4.stateOf("dalyoko.handoff", scope)!!.status)
    }

    @Test
    fun hostUnsupportedAndCorruptStoredStateCannotRun() = runBlocking {
        val store = InMemoryExtensionStateStore()
        val scope = ExtensionScope("real", "ws")
        val items = listOf(sampleItems()[0].copy(minHostApi = 2))
        val repo = ExtensionRepository(store, initialCatalogItems = items, hostApi = 1)
        assertNull(repo.add("dalyoko.handoff", scope))
        val s = repo.stateOf("dalyoko.handoff", scope)!!
        assertEquals(ExtensionStatus.HOST_UNSUPPORTED, s.status)
        assertFalse(s.hostSupported)
        assertNotNull(s.reason)
        assertNotNull(repo.enable("dalyoko.handoff", scope))
        assertTrue(repo.enabledItems(scope).isEmpty())
        assertNull(repo.remove("dalyoko.handoff", scope))
        assertEquals(ExtensionStatus.NOT_ADDED, repo.stateOf("dalyoko.handoff", scope)!!.status)

        repo.add("dalyoko.handoff", scope)
        val storeKey = store.readAll().keys.first()
        store.put(storeKey, "garbage|not-valid")
        val corruptSnap = repo.stateOf("dalyoko.handoff", scope)!!
        assertFalse(corruptSnap.enabledEffective)
        assertTrue(corruptSnap.needsReview)
    }

    @Test
    fun commandConflictsCaseInsensitiveAndNeverOverwriteExisting() = runBlocking {
        val scope = ExtensionScope("real", "ws")
        // 1. Built-in command conflict
        val items1 = listOf(sampleItems()[0])
        val store1 = InMemoryExtensionStateStore()
        val r1 = ExtensionRepository(store1, initialCatalogItems = items1, builtInCommandNames = setOf("DK-HANDOFF"))
        r1.add("dalyoko.handoff", scope)
        val err1 = r1.enable("dalyoko.handoff", scope)
        assertNotNull(err1)
        assertTrue(r1.enabledItems(scope).isEmpty())

        // 2. Workspace user skill conflict (uppercase variant)
        val r2 = ExtensionRepository(store1, initialCatalogItems = items1, userSkillNamesProvider = { setOf("DK-HANDOFF") })
        val err2 = r2.enable("dalyoko.handoff", scope)
        assertNotNull(err2)
        assertFalse(r2.stateOf("dalyoko.handoff", scope)!!.enabledEffective)
        assertTrue(r2.enabledItems(scope).isEmpty())

        // 3. Two added extensions sharing same command: parser allows distinct IDs with same command, enable guards conflict
        val dupCatalog = ExtensionCatalogParser.parse(
            catalogText(
                itemEl(id = "dalyoko.a", command = "dk-dup", body = "A正文"),
                itemEl(id = "dalyoko.b", command = "dk-dup", body = "B正文"),
            ),
        )
        assertEquals(2, dupCatalog.size)
        val store3 = InMemoryExtensionStateStore()
        val r3 = ExtensionRepository(store3, initialCatalogItems = dupCatalog)
        r3.add("dalyoko.a", scope)
        r3.add("dalyoko.b", scope)
        assertNull(r3.enable("dalyoko.a", scope))
        val err3 = r3.enable("dalyoko.b", scope)
        assertNotNull(err3)
        assertTrue(r3.stateOf("dalyoko.a", scope)!!.enabledEffective)
        assertFalse(r3.stateOf("dalyoko.b", scope)!!.enabledEffective)
        assertEquals(listOf("dalyoko.a"), r3.enabledItems(scope).map { it.id })

        // Disable a, then b can be enabled (no silent takeover while a active)
        r3.disable("dalyoko.a", scope)
        assertNull(r3.enable("dalyoko.b", scope))
        assertEquals(listOf("dalyoko.b"), r3.enabledItems(scope).map { it.id })
    }
}
