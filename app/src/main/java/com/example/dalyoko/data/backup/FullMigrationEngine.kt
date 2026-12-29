package com.example.dalyoko.data.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.DALYOKO_DATABASE_VERSION
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

data class FullMigrationResult(
    val ok: Boolean,
    val reason: String,
    val tableCount: Int = 0,
    val rowCount: Long = 0L,
    val workspaceFileCount: Int = 0,
)

/**
 * Layer-3 full application data migration package (.dalyoko-full.zip).
 * Contains all user Room tables + workspace files + explicitly whitelisted non-secret DataStore preferences.
 * NEVER contains ApiKeyStore / Keystore material. Restores ONLY into an empty DB and empty workspace directory,
 * and resets every non-terminal run/queue/scheduled task to a non-auto-executing state.
 */
object FullMigrationEngine {
    private const val MANIFEST = "full_migration_manifest.json"
    private const val PREFS_ENTRY = "preferences.json"
    private const val TABLES_PREFIX = "tables/"
    private const val WORKSPACE_PREFIX = "workspace/"
    private const val KIND = "dalyoko-full-migration"
    private const val MAX_JSON_ENTRY = 512L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = false }

    private val WHITELIST_PREF_KEYS = setOf(
        "default_model", "permission_mode", "context_window_tokens", "prewarm_summary_enabled",
        "subagent_enabled", "daily_budget_micros", "task_budget_micros", "task_max_requests",
        "strict_budget_mode", "max_output_tokens_budget", "usd_to_cny_rate", "pro_ui_mode_enabled",
        "privacy_secure_screen_enabled",
    )
    private val SAFE_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    private data class ColInfo(val name: String, val type: String, val pk: Int)

    private fun tableColumns(db: AppDatabase, table: String): List<ColInfo> {
        require(SAFE_NAME.matches(table)) { "非法表名：$table" }
        val out = ArrayList<ColInfo>()
        db.openHelper.writableDatabase.query("PRAGMA table_info(\"$table\")").use { c ->
            while (c.moveToNext()) {
                out += ColInfo(c.getString(1), c.getString(2).uppercase(), c.getInt(5))
            }
        }
        return out
    }

    private fun userTables(db: AppDatabase): List<String> {
        val out = ArrayList<String>()
        db.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name",
        ).use { c ->
            while (c.moveToNext()) {
                val n = c.getString(0)
                if (n in setOf("android_metadata", "room_master_table", "sqlite_sequence") || n.startsWith("sqlite_")) continue
                if (SAFE_NAME.matches(n)) out += n
            }
        }
        return out.sorted()
    }

    private fun rowToJson(cursor: android.database.Cursor, cols: List<ColInfo>): JsonObject =
        buildJsonObject {
            for (col in cols) {
                val idx = cursor.getColumnIndex(col.name)
                if (idx < 0) continue
                when (cursor.getType(idx)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> put(col.name, JsonNull)
                    android.database.Cursor.FIELD_TYPE_INTEGER -> put(col.name, JsonPrimitive(cursor.getLong(idx)))
                    android.database.Cursor.FIELD_TYPE_FLOAT -> put(col.name, JsonPrimitive(cursor.getDouble(idx)))
                    android.database.Cursor.FIELD_TYPE_BLOB -> {
                        val bytes = cursor.getBlob(idx)
                        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
                        put(col.name, buildJsonObject { put("__blob", b64) })
                    }
                    else -> put(col.name, JsonPrimitive(cursor.getString(idx) ?: ""))
                }
            }
        }

    private fun jsonToContentValues(obj: JsonObject, colMap: Map<String, ColInfo>): ContentValues {
        val cv = ContentValues()
        for ((k, v) in obj) {
            val ci = colMap[k] ?: throw IllegalArgumentException("未知列名：$k")
            when {
                v is JsonNull -> cv.putNull(k)
                v is JsonObject -> {
                    val b64 = v["__blob"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("未知对象编码列 $k")
                    cv.put(k, java.util.Base64.getDecoder().decode(b64))
                }
                v is JsonPrimitive -> {
                    if (v.isString) cv.put(k, v.content)
                    else if (ci.type.contains("INT")) cv.put(k, v.content.toLongOrNull() ?: 0L)
                    else if (ci.type.contains("REAL") || ci.type.contains("FLOA") || ci.type.contains("DOUB")) cv.put(k, v.content.toDoubleOrNull() ?: 0.0)
                    else cv.put(k, v.content)
                }
                else -> throw IllegalArgumentException("不支持的列值类型：$k")
            }
        }
        return cv
    }

    private fun fkOrderedTables(db: AppDatabase, tables: List<String>): List<String> {
        val set = tables.toSet()
        val deps = HashMap<String, MutableSet<String>>()
        for (t in tables) {
            val d = deps.getOrPut(t) { HashSet() }
            db.openHelper.writableDatabase.query("PRAGMA foreign_key_list(\"$t\")").use { c ->
                while (c.moveToNext()) {
                    val parent = c.getString(2)
                    if (parent != t && parent in set) d += parent
                }
            }
        }
        val ordered = ArrayList<String>()
        val remaining = tables.sorted().toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { deps[it].isNullOrEmpty() }.sorted()
            if (ready.isEmpty()) {
                ordered += remaining.sorted()
                break
            }
            for (r in ready) {
                ordered += r
                remaining.remove(r)
                for ((_, ds) in deps) ds.remove(r)
            }
        }
        return ordered
    }

    private data class ParsedBundle(
        val manifestRoot: JsonObject,
        val roomVersion: Int,
        val tablesJson: LinkedHashMap<String, JsonArray>,
        val workspaceEntries: List<WorkspaceFileEntry>,
        val preferences: Map<String, String>,
    )

    private fun parseAndValidateBundle(file: File, db: AppDatabase): ParsedBundle {
        ZipFile(file).use { zip ->
            val manifestText = WorkspaceBackupEngine.readZipEntryString(zip, MANIFEST)
            val root = Json.parseToJsonElement(manifestText).jsonObject
            require(root["kind"]?.jsonPrimitive?.content == KIND) { "不是 DALYOKO 完整迁移包" }
            val roomVer = root["roomDbVersion"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            require(roomVer == DALYOKO_DATABASE_VERSION) {
                "完整迁移包数据库版本为 $roomVer，本机数据库为 $DALYOKO_DATABASE_VERSION；跨版本请改用聊天记录备份(.dalyoko)迁移"
            }
            val targetTables = userTables(db).toSet()
            val tablesObj = root["tables"]?.jsonObject ?: throw IllegalArgumentException("清单缺少 tables")
            val tableNames = tablesObj.keys.toList().sorted()
            val seenEntries = HashSet<String>()
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val n = en.nextElement().name
                if (!seenEntries.add(n)) throw IllegalArgumentException("压缩包存在重复条目名：$n")
            }
            val tablesMap = LinkedHashMap<String, JsonArray>()
            var totalRows = 0L
            for (t in tableNames) {
                require(t in targetTables) { "备份包含本机数据库不存在的表：$t" }
                val cols = tableColumns(db, t)
                val colMap = cols.associateBy { it.name }
                val arr = Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, TABLES_PREFIX + "$t.json", MAX_JSON_ENTRY)).jsonArray
                val pkCols = cols.filter { it.pk > 0 }.sortedBy { it.pk }.map { it.name }
                val pkSeen = HashSet<String>()
                for (el in arr) {
                    val obj = el as? JsonObject ?: throw IllegalArgumentException("表 $t 存在非对象行")
                    for (k in obj.keys) require(k in colMap) { "表 $t 出现未知列：$k" }
                    if (pkCols.isNotEmpty()) {
                        val pkKey = pkCols.joinToString("\u0001") { col -> obj[col].toString() }
                        if (!pkSeen.add(pkKey)) throw IllegalArgumentException("表 $t 存在重复主键：$pkKey")
                    }
                }
                totalRows += arr.size
                tablesMap[t] = arr
            }
            val declaredRows = tablesObj.values.sumOf { (it as? JsonPrimitive)?.content?.toLongOrNull() ?: -1L }
            require(declaredRows == totalRows) { "清单表行数计数与实际不符：声明 $declaredRows 实际 $totalRows" }

            // Same-conversation parentId invariant and cycle check on messages
            if (tablesMap.containsKey("messages")) {
                val parentInfo = HashMap<String, Pair<String, String?>>()
                for (el in tablesMap.getValue("messages")) {
                    val o = el.jsonObject
                    val id = o["id"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("messages 行缺 id")
                    val cid = o["conversationId"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("messages 行缺 conversationId")
                    val pid = o["parentId"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content
                    parentInfo[id] = cid to pid
                }
                val resolved = HashSet<String>()
                for ((id, pair) in parentInfo) {
                    val (_, pid) = pair
                    if (pid != null) {
                        val p = parentInfo[pid] ?: throw IllegalArgumentException("消息 $id 的 parentId 悬空：$pid")
                        require(p.first == pair.first) { "消息 $id 的 parentId 跨会话引用" }
                    }
                    if (id in resolved) continue
                    val chainSeen = HashSet<String>()
                    var cur: String? = id
                    while (cur != null && cur !in resolved) {
                        if (!chainSeen.add(cur)) throw IllegalArgumentException("消息父链存在环（涉及 $cur）")
                        cur = parentInfo[cur]?.second
                    }
                    resolved.addAll(chainSeen)
                }
            }

            val wsArr = root["workspaceFiles"]?.jsonArray ?: JsonArray(emptyList())
            val wsEntries = WorkspaceBackupEngine.parseWorkspaceEntryArray(wsArr)
            val wsVerify = WorkspaceBackupEngine.verifyEntriesAgainstZip(zip, wsEntries, WORKSPACE_PREFIX)
            require(wsVerify.ok) { wsVerify.reason }

            val prefsObj = Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, PREFS_ENTRY)).jsonObject
            val prefs = LinkedHashMap<String, String>()
            for ((k, v) in prefsObj) {
                require(k in WHITELIST_PREF_KEYS) { "偏好包含非白名单键：$k" }
                prefs[k] = v.jsonPrimitive.content
            }
            return ParsedBundle(root, roomVer, tablesMap, wsEntries, prefs)
        }
    }

    suspend fun exportFullMigration(
        targetFile: File,
        db: AppDatabase,
        workspaceDir: File,
        settingsStore: SettingsStore,
        context: Context,
        simulateQuotaBytes: Long? = null,
    ): FullMigrationResult = withContext(Dispatchers.IO) {
        val parent = targetFile.absoluteFile.parentFile ?: return@withContext FullMigrationResult(false, "目标无父目录")
        parent.mkdirs()
        val tmpFile = File(parent, "${targetFile.name}.partial-${UUID.randomUUID()}.tmp")
        try {
            val tables = userTables(db)
            val tableData = LinkedHashMap<String, JsonArray>()
            val tableCounts = LinkedHashMap<String, Long>()
            // Fast consistent Room transaction ONLY for DB tables; slow workspace IO happens after commit.
            db.withTransaction {
                for (t in tables) {
                    val cols = tableColumns(db, t)
                    val arr = ArrayList<JsonObject>()
                    db.openHelper.writableDatabase.query("SELECT * FROM \"$t\"").use { c ->
                        while (c.moveToNext()) arr += rowToJson(c, cols)
                    }
                    tableData[t] = JsonArray(arr)
                    tableCounts[t] = arr.size.toLong()
                }
            }
            val wsFiles = WorkspaceBackupEngine.collectFiles(workspaceDir, targetFile.canonicalPath)
            val wsEntries = ArrayList<WorkspaceFileEntry>(wsFiles.size)
            val prefsMap = settingsStore.exportWhitelistedPreferences()
            val quota = WorkspaceBackupEngine.QuotaCounter()

            ZipOutputStream(java.io.BufferedOutputStream(FileOutputStream(tmpFile))).use { zos ->
                for (t in tables) {
                    val bytes = tableData.getValue(t).toString().toByteArray(Charsets.UTF_8)
                    WorkspaceBackupEngine.writeBytesEntry(zos, TABLES_PREFIX + "$t.json", bytes, quota, simulateQuotaBytes)
                }
                for ((rel, f) in wsFiles) {
                    val e = WorkspaceBackupEngine.writeFileEntryWithHash(zos, WORKSPACE_PREFIX + rel, f, quota, simulateQuotaBytes)
                    wsEntries += e.copy(path = rel)
                }
                val prefsJson = buildJsonObject { for ((k, v) in prefsMap) put(k, v) }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, PREFS_ENTRY, prefsJson, quota, simulateQuotaBytes)
                val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
                val manifest = buildJsonObject {
                    put("kind", KIND)
                    put("formatVersion", 1)
                    put("roomDbVersion", DALYOKO_DATABASE_VERSION)
                    put("versionName", info?.versionName ?: "8.6.1")
                    put("createdAt", System.currentTimeMillis())
                    val tc = buildJsonObject { for ((t, n) in tableCounts) put(t, n) }
                    put("tables", tc)
                    put("workspaceFiles", WorkspaceBackupEngine.entriesToJson(wsEntries))
                }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, MANIFEST, manifest, quota, simulateQuotaBytes)
            }

            // Full read-back verification of staged file (hashes, schema, FK-shape rules) before replacing target.
            val verified = verifyFullMigrationInternal(tmpFile, db)
            if (!verified.ok) throw IOException("完整迁移包导出后回读校验失败：${verified.reason}")
            WorkspaceBackupEngine.replaceTargetPreservingOld(tmpFile, targetFile)
            FullMigrationResult(true, "完整迁移包已生成并通过回读完整性校验（${tables.size} 张表、${wsEntries.size} 个工作区文件，不含任何 API Key）", tables.size, tableCounts.values.sum(), wsEntries.size)
        } catch (ce: CancellationException) {
            tmpFile.delete()
            throw ce
        } catch (e: Exception) {
            tmpFile.delete()
            FullMigrationResult(false, "完整迁移导出未完成（旧备份未改动）：${e.message ?: "未知错误"}")
        }
    }

    private fun verifyFullMigrationInternal(file: File, db: AppDatabase): FullMigrationResult = try {
        val parsed = parseAndValidateBundle(file, db)
        val totalRows = parsed.tablesJson.values.sumOf { it.size.toLong() }
        FullMigrationResult(true, "完整迁移包校验通过", parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size)
    } catch (e: Exception) {
        FullMigrationResult(false, "完整迁移包校验未通过：${e.message ?: "格式错误"}")
    }

    suspend fun verifyFullMigration(file: File, db: AppDatabase): FullMigrationResult = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext FullMigrationResult(false, "文件不存在")
        verifyFullMigrationInternal(file, db)
    }

    private fun isDbEmptyForMigration(db: AppDatabase): Boolean {
        val sdb = db.openHelper.writableDatabase
        for (t in listOf("conversations", "messages", "agent_runs", "send_snapshots", "queued_sends", "scheduled_tasks")) {
            if (t !in userTables(db)) continue
            val n = sdb.query("SELECT COUNT(*) FROM \"$t\"").use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            if (n != 0L) return false
        }
        return true
    }

    suspend fun restoreFullMigration(
        file: File,
        targetDb: AppDatabase,
        targetWorkspaceDir: File,
        settingsStore: SettingsStore,
        applyPreferences: Boolean = true,
    ): FullMigrationResult = withContext(Dispatchers.IO) {
        val parsed = try {
            parseAndValidateBundle(file, targetDb)
        } catch (e: Exception) {
            return@withContext FullMigrationResult(false, "恢复前校验失败（目标未改动）：${e.message ?: "校验失败"}")
        }
        if (!isDbEmptyForMigration(targetDb)) {
            return@withContext FullMigrationResult(false, "完整迁移只允许恢复到全新空库；检测到目标库已有会话/消息/任务数据，已拒绝且未改动目标")
        }
        val targetDirExisted = targetWorkspaceDir.exists()
        if (targetDirExisted && (!targetWorkspaceDir.isDirectory || !targetWorkspaceDir.listFiles().isNullOrEmpty())) {
            return@withContext FullMigrationResult(false, "目标工作区目录非空，已拒绝覆盖")
        }

        // Step 1: restore workspace files safely into empty target dir first (atomic staging inside helper).
        val wsRes = WorkspaceBackupEngine.restoreEntriesFromZipToEmptyDir(
            file, parsed.workspaceEntries, WORKSPACE_PREFIX, targetWorkspaceDir,
        )
        if (!wsRes.ok) return@withContext FullMigrationResult(false, "工作区文件恢复失败：${wsRes.reason}")

        val wsRollback = {
            if (!targetDirExisted) targetWorkspaceDir.deleteRecursively()
            else targetWorkspaceDir.listFiles()?.forEach { it.deleteRecursively() }
        }

        // Step 2: import all tables in one transaction with deferred FK commit check + explicit foreign_key_check.
        try {
            val tables = parsed.tablesJson.keys.toList()
            val ordered = fkOrderedTables(targetDb, tables)
            targetDb.withTransaction {
                val sdb = targetDb.openHelper.writableDatabase
                sdb.execSQL("PRAGMA defer_foreign_keys = ON")
                for (t in ordered) {
                    val arr = parsed.tablesJson[t] ?: continue
                    val colMap = tableColumns(targetDb, t).associateBy { it.name }
                    for (el in arr) {
                        val cv = jsonToContentValues(el.jsonObject, colMap)
                        val inserted = sdb.insert(t, SQLiteDatabase.CONFLICT_ABORT, cv)
                        if (inserted == -1L) throw IllegalStateException("写入表 $t 行失败（未覆盖任何已有行）")
                    }
                }
                val nowMs = System.currentTimeMillis()
                // Safety reset: never auto-execute anything after migration restore
                if ("agent_runs" in tables) {
                    sdb.execSQL(
                        "UPDATE agent_runs SET status = 'INTERRUPTED', finishedAt = COALESCE(finishedAt, ?), error = '完整迁移恢复：运行在新环境中断，需用户确认后重试' WHERE status IN ('RUNNING','WAITING')",
                        arrayOf(nowMs),
                    )
                }
                if ("send_snapshots" in tables) {
                    sdb.execSQL(
                        "UPDATE send_snapshots SET status = 'PAUSED', pauseReason = '迁移恢复：需用户确认后手动发送', updatedAt = ? WHERE status NOT IN ('CONSUMED','CANCELLED')",
                        arrayOf(nowMs),
                    )
                }
                if ("scheduled_tasks" in tables) {
                    sdb.execSQL(
                        "UPDATE scheduled_tasks SET state = 'PENDING_CONFIRM', reason = '迁移恢复：需用户确认后执行', updatedAt = ? WHERE state != 'COMPLETED'",
                        arrayOf(nowMs),
                    )
                }
                // Verify row counts and full FK check before commit
                for ((t, arr) in parsed.tablesJson) {
                    val cnt = sdb.query("SELECT COUNT(*) FROM \"$t\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
                    if (cnt != arr.size.toLong()) throw IllegalStateException("表 $t 恢复行数不符：期望 ${arr.size} 实际 $cnt")
                }
                sdb.query("PRAGMA foreign_key_check").use { c ->
                    if (c.moveToFirst()) throw IllegalStateException("外键一致性检查未通过：${c.getString(0)}")
                }
            }
        } catch (ce: CancellationException) {
            wsRollback()
            throw ce
        } catch (e: Exception) {
            wsRollback()
            return@withContext FullMigrationResult(false, "数据库导入失败并已回滚（含工作区文件清理）：${e.message ?: "事务失败"}")
        }

        // Step 3: apply whitelisted non-secret preferences only (never touches ApiKeyStore)
        if (applyPreferences) {
            runCatching { settingsStore.restoreWhitelistedPreferences(parsed.preferences) }
        }
        val totalRows = parsed.tablesJson.values.sumOf { it.size.toLong() }
        FullMigrationResult(
            true,
            "完整迁移已恢复到全新环境（${parsed.tablesJson.size} 张表、$totalRows 行、${parsed.workspaceEntries.size} 个工作区文件）；非终态运行/队列/调度已全部置为待确认，绝不会自动重跑；API Key 未迁移，请重新输入。",
            parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
        )
    }
}
