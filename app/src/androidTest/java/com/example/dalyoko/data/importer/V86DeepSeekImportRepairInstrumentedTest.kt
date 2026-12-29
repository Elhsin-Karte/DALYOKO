package com.example.dalyoko.data.importer

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.AppContainer
import com.example.dalyoko.data.DEEPSEEK_PROFILE_ID
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.reconstructPath
import com.example.dalyoko.harness.AgentPermissionMode
import com.example.dalyoko.harness.AgentRole
import com.example.dalyoko.harness.planTurn
import com.example.dalyoko.harness.toRequestMessages
import com.example.dalyoko.ui.importer.ImportViewModel
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V86DeepSeekImportRepairInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun writeZip(entryName: String, text: String, zout: ZipOutputStream) {
        zout.putNextEntry(ZipEntry(entryName))
        zout.write(text.toByteArray(Charsets.UTF_8))
        zout.closeEntry()
    }

    private fun buildFixtureZip(): File {
        val file = File(context.cacheDir, "d05-d06-${UUID.randomUUID().toString().take(8)}.zip")
        val brokenJson = """
            {
              "id": "s-broken",
              "title": "断链会话",
              "current_message_id": 888,
              "inserted_at": "2026-01-01T00:00:00Z",
              "updated_at": "2026-01-02T00:00:00Z",
              "messages": [
                {"id": 1, "parent_id": null, "role": "USER", "content": "问题1", "inserted_at": "2026-01-01T00:00:01Z",
                 "fragments": [{"type":"REQUEST","content":"问题1"}, {"type":"FILE","files":[{"id":"file-missing-1","file_name":"missing-doc.pdf","file_size":123,"export_path":"chat_sessions/s-broken_files/missing-doc.pdf"}]}]},
                {"id": 5, "parent_id": 1, "role": "TOOL", "content": "工具来源原文保留", "inserted_at": "2026-01-01T00:00:02Z",
                 "fragments": [{"type":"RESPONSE","content":"工具来源原文保留"},{"type":"FUTURE_KIND","content":"未来片段内容"}]},
                {"id": 6, "parent_id": 5, "role": "SYSTEM", "content": "系统通知原文", "inserted_at": "2026-01-01T00:00:03Z",
                 "fragments": [{"type":"RESPONSE","content":"系统通知原文"}]},
                {"id": 7, "parent_id": 6, "role": "USER", "content": "后续问题", "inserted_at": "2026-01-01T00:00:04Z",
                 "fragments": [{"type":"REQUEST","content":"后续问题"}]},
                {"id": 2, "parent_id": 999, "role": "ASSISTANT", "content": "孤儿回答2", "inserted_at": "2026-01-01T00:00:05Z",
                 "fragments": [{"type":"RESPONSE","content":"孤儿回答2"}]},
                {"id": 3, "parent_id": 4, "role": "ASSISTANT", "content": "环内回答3", "inserted_at": "2026-01-01T00:00:06Z",
                 "fragments": [{"type":"RESPONSE","content":"环内回答3"}]},
                {"id": 4, "parent_id": 3, "role": "ASSISTANT", "content": "环内回答4", "inserted_at": "2026-01-01T00:00:07Z",
                 "fragments": [{"type":"RESPONSE","content":"环内回答4"}]}
              ]
            }
        """.trimIndent()
        val dupJson = """
            {
              "id": "s-dup", "title": "重复ID会话", "current_message_id": 10,
              "messages": [
                {"id": 10, "parent_id": null, "role": "USER", "content": "第一条10号", "fragments":[{"type":"REQUEST","content":"第一条10号"}]},
                {"id": 10, "parent_id": null, "role": "ASSISTANT", "content": "第二条10号", "fragments":[{"type":"RESPONSE","content":"第二条10号"}]}
              ]
            }
        """.trimIndent()
        ZipOutputStream(FileOutputStream(file)).use { zout ->
            writeZip("manifest.json", """{"export_format_version":3}""", zout)
            writeZip("chat_session_index.json", """[{"id":"s-broken","title":"断链会话"},{"id":"s-dup","title":"重复ID会话"}]""", zout)
            writeZip("chat_sessions/s-broken.json", brokenJson, zout)
            writeZip("chat_sessions/s-dup.json", dupJson, zout)
            writeZip("chat_sessions/badjson.json", "{not-valid-json", zout)
        }
        return file
    }

    @Test
    fun d05_previewDisclosesStructureIssuesAndKeepsNonBlockingAndBadJsonContract(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val importer = container.deepSeekImporter
        val zipFile = buildFixtureZip()
        try {
            val preview = importer.preview(android.net.Uri.fromFile(zipFile))
            val broken = preview.sessions.first { it.sourceId == "s-broken" }
            assertNull("缺父/环/未知角色属于可披露警告，不得像解析失败一样标 error", broken.error)
            assertTrue("结构问题数量应>=5，实际 ${broken.issueCount}: ${broken.issues}", broken.issueCount >= 5)
            val allIssues = broken.issues.joinToString("\n")
            for (keyword in listOf("缺失父节点", "环形父链", "非法当前叶节点", "未识别角色", "未识别片段类型")) {
                assertTrue("issues 应包含「$keyword」，实际：$allIssues", allIssues.contains(keyword))
            }
            assertEquals(7, broken.messageCount)

            val dup = preview.sessions.first { it.sourceId == "s-dup" }
            assertNotNull(dup.error)
            assertTrue(dup.error!!.contains("重复"))
            assertTrue(dup.issueCount >= 1)
            assertFalse(preview.validSessions.any { it.sourceId == "s-dup" })

            val bad = preview.sessions.first { it.sourceId == "badjson" }
            assertEquals("无法读取的会话", bad.title)
            assertNotNull(bad.error)
            assertTrue("坏 JSON 会话 error 必须含「无法解析」：${bad.error}", bad.error!!.contains("无法解析"))

            val badImport = importer.importSelected(android.net.Uri.fromFile(zipFile), setOf("badjson"), ImportDuplicatePolicy.SKIP)
            assertEquals(1, badImport.failed)
            assertEquals(0, badImport.conversations)

            // Default SKIP policy still imports conversation with localPath == null attachment rows.
            val imp = importer.importSelected(android.net.Uri.fromFile(zipFile), setOf("s-broken"), ImportDuplicatePolicy.SKIP)
            assertEquals(1, imp.conversations)
            assertEquals(0, imp.failed)
            val atts = db.attachmentDao().getByConversation("s-broken")
            assertEquals(1, atts.size)
            assertNull("导出包内缺失文件的附件行按原契约保留 localPath=null 并披露警告", atts[0].localPath)
        } finally {
            db.close()
            zipFile.delete()
        }
        Unit
    }

    @Test
    fun d06_unknownRoleArchivalNotSentToModelAndKnownSystemMapped(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val importer = container.deepSeekImporter
        val zipFile = buildFixtureZip()
        try {
            importer.importSelected(android.net.Uri.fromFile(zipFile), setOf("s-broken"), ImportDuplicatePolicy.SKIP)
            val msgs = db.messageDao().getByConversation("s-broken")
            assertEquals(7, msgs.size)

            val unknown = msgs.single { it.sourceMessageId == "5" }
            assertEquals(MessageRoles.SYSTEM, unknown.role)
            assertEquals(MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE, unknown.source)
            assertEquals("工具来源原文保留", unknown.content)
            val fragArr = JSONArray(unknown.fragmentsJson)
            var hasSourceRole = false
            for (i in 0 until fragArr.length()) {
                val o = fragArr.getJSONObject(i)
                if (o.optString("type") == "SOURCE_ROLE" && o.optString("content") == "TOOL") hasSourceRole = true
            }
            assertTrue("fragmentsJson JSON 数组内必须保留 SOURCE_ROLE=TOOL 原始角色", hasSourceRole)
            assertTrue(unknown.fragmentsJson!!.contains("FUTURE_KIND"))

            val knownSys = msgs.single { it.sourceMessageId == "6" }
            assertEquals(MessageRoles.SYSTEM, knownSys.role)
            assertEquals("IMPORT", knownSys.source)

            val conv = db.conversationDao().get("s-broken")!!.copy(currentLeafId = "s-broken:7")
            val plan = planTurn(
                "s-broken", conv, msgs, emptyList(), "模型新问题", emptyList(),
                "deepseek-chat", "off", false, null, null, AgentPermissionMode.CHAT, DEEPSEEK_PROFILE_ID,
            )
            assertTrue(plan.selected.none { it.source == MessageRoles.SOURCE_IMPORT_UNKNOWN_ROLE })
            assertTrue(plan.selected.none { it.id == "s-broken:5" })
            val reqMsgs = plan.toRequestMessages(upload = { _, _ -> "unused" })
            val joined = reqMsgs.joinToString("\n") { it.content }
            assertFalse("未知角色归档内容绝不能作为助手或用户消息发给模型：$joined", joined.contains("工具来源原文保留"))
            assertFalse(reqMsgs.none { it.content.contains("系统通知原文") })
            assertEquals(AgentRole.USER, reqMsgs.last().role)

            val transcript = com.example.dalyoko.harness.ContextCompactor.buildTranscript(listOf(unknown, knownSys))
            assertTrue(transcript.contains("【系统】"))
            assertFalse(transcript.contains("【助手】"))
        } finally {
            db.close()
            zipFile.delete()
        }
        Unit
    }

    @Test
    fun d05_perSessionRepairCopyAndSkipActionsAndDuplicateIdNeverOverwrites(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val container = AppContainer(context, db)
        val importer = container.deepSeekImporter
        val zipFile = buildFixtureZip()
        val uri = android.net.Uri.fromFile(zipFile)
        var ivm: ImportViewModel? = null
        try {
            ivm = ImportViewModel(container)
            ivm.setSessionAction("s-broken", ImportSessionAction.REPAIR_TO_ROOT)
            assertEquals(ImportSessionAction.REPAIR_TO_ROOT, ivm.state.value.sessionActions["s-broken"])
            ivm.setSessionAction("s-broken", null)
            assertNull(ivm.state.value.sessionActions["s-broken"])

            // First import clean baseline (creates conversation s-broken).
            val first = importer.importSelected(uri, setOf("s-broken"), ImportDuplicatePolicy.SKIP)
            assertEquals(1, first.conversations)
            val beforeCount = db.messageDao().getByConversation("s-broken").size
            assertEquals(7, beforeCount)

            // REPAIR_TO_ROOT on already-existing conversation creates repaired copy without touching original.
            val repaired = importer.importSelected(
                uri, setOf("s-broken"), ImportDuplicatePolicy.SKIP,
                sessionActions = mapOf("s-broken" to ImportSessionAction.REPAIR_TO_ROOT),
            )
            assertEquals("REPAIR_TO_ROOT 已存在原会话时应导入修复副本而不覆盖原会话", 1, repaired.conversations)
            assertEquals(1, repaired.copied)
            val repConv = repaired.imported.single()
            assertNotEquals("s-broken", repConv.conversationId)
            assertEquals(7, db.messageDao().getByConversation("s-broken").size)

            val repMsgs = db.messageDao().getByConversation(repConv.conversationId)
            assertEquals(7, repMsgs.size)
            val m2 = repMsgs.single { it.sourceMessageId == "2" }
            assertNull("缺失父节点修复后 parentId 必须为 null", m2.parentId)
            assertTrue(m2.fragmentsJson!!.contains("IMPORT_REPAIR_NOTE") && m2.fragmentsJson!!.contains("999"))
            val m3 = repMsgs.single { it.sourceMessageId == "3" }
            val m4 = repMsgs.single { it.sourceMessageId == "4" }
            assertNull("环内消息 3 的父边应断开到根", m3.parentId)
            assertNull("环内消息 4 的父边应断开到根", m4.parentId)
            assertTrue(m3.fragmentsJson!!.contains("IMPORT_REPAIR_NOTE"))
            val m5 = repMsgs.single { it.sourceMessageId == "5" }
            assertEquals("${repConv.conversationId}:1", m5.parentId)
            // Repaired message tree path reconstruction reaches root cleanly without dangling cycle loop.
            val mainPath = reconstructPath(repMsgs, "${repConv.conversationId}:7")
            assertEquals(listOf("1", "5", "6", "7"), mainPath.map { it.sourceMessageId })

            // SKIP action skips even when selected and duplicate policy is COPY.
            val skipped = importer.importSelected(
                uri, setOf("s-broken"), ImportDuplicatePolicy.COPY,
                sessionActions = mapOf("s-broken" to ImportSessionAction.SKIP),
            )
            assertEquals(0, skipped.conversations)
            assertEquals(0, skipped.copied)
            assertEquals(1, skipped.skipped)

            // IMPORT_COPY action imports independent copy.
            val copied = importer.importSelected(
                uri, setOf("s-broken"), ImportDuplicatePolicy.SKIP,
                sessionActions = mapOf("s-broken" to ImportSessionAction.IMPORT_COPY),
            )
            assertEquals(1, copied.conversations)
            assertEquals(1, copied.copied)
            assertEquals(7, copied.messages)

            // Duplicate message IDs never silently REPLACE regardless of policy or action.
            for (policy in listOf(ImportDuplicatePolicy.COPY, ImportDuplicatePolicy.REPAIR)) {
                val dupRes = importer.importSelected(
                    uri, setOf("s-dup"), policy,
                    sessionActions = mapOf("s-dup" to ImportSessionAction.IMPORT_COPY),
                )
                assertEquals(0, dupRes.conversations)
                assertEquals(0, dupRes.copied)
                assertEquals(1, dupRes.failed)
                assertTrue(dupRes.failures.single().message.contains("重复"))
            }
            assertFalse(db.conversationDao().getAll().any { it.title.startsWith("重复ID会话") })
        } finally {
            ivm?.viewModelScope?.cancel()
            db.close()
            zipFile.delete()
        }
        Unit
    }
}
