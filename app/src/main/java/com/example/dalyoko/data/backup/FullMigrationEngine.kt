package com.example.dalyoko.data.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.local.AppDatabase
import com.example.dalyoko.data.local.DALYOKO_DATABASE_VERSION
import com.example.dalyoko.data.local.WorkspaceEntity
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

enum class FullMigrationStatus { COMPLETE, PARTIAL_PREFERENCES_FAILED, FAILED }

data class FullMigrationResult(
    val ok: Boolean,
    val reason: String,
    val tableCount: Int = 0,
    val rowCount: Long = 0L,
    val workspaceFileCount: Int = 0,
    val status: FullMigrationStatus = if (ok) FullMigrationStatus.COMPLETE else FullMigrationStatus.FAILED,
    val databaseAndWorkspaceRestored: Boolean = false,
    val failedPreferenceKeys: List<String> = emptyList(),
    val preservedFilesDuringRollback: List<String> = emptyList(),
)

/**
 * Layer-3 full application data migration package (.dalyoko-full.zip).
 * Restores ONLY into an empty DB (only system default workspace row allowed) and empty workspace directory.
 * Never contains ApiKeyStore / Keystore material; non-terminal tasks are reset to non-auto-executing states.
 */
object FullMigrationEngine {
    private const val MANIFEST = "full_migration_manifest.json"
    private const val PREFS_ENTRY = "preferences.json"
    private const val TABLES_PREFIX = "tables/"
    private const val WORKSPACE_PREFIX = "workspace/"
    private const val KIND = "dalyoko-full-migration"
    private const val MAX_JSON_ENTRY = 512L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = false }

    internal var preferenceRestoreOverrideForTest: (suspend (SettingsStore, Map<String, String>) -> Unit)? = null
    internal var beforeDbCommitHookForTest: (suspend () -> Unit)? = null
    internal var afterSnapshotBeforeZipHookForTest: (suspend () -> Unit)? = null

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
            while (c.moveToNext()) out += ColInfo(c.getString(1), c.getString(2).uppercase(), c.getInt(5))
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
                        val b64 = java.util.Base64.getEncoder().encodeToString(cursor.getBlob(idx))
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
                    else if (ci.type.contains("INT")) cv.put(k, v.content.toLongOrNull() ?: throw IllegalArgumentException("整数列 $k 非法值 ${v.content}"))
                    else if (ci.type.contains("REAL") || ci.type.contains("FLOA") || ci.type.contains("DOUB")) cv.put(k, v.content.toDoubleOrNull() ?: throw IllegalArgumentException("浮点列 $k 非法值 ${v.content}"))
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

    private fun validatePrefValueFormat(key: String, raw: String) {
        val sep = raw.indexOf(':')
        require(sep > 0) { "偏好 $key 缺少类型前缀" }
        val type = raw.substring(0, sep)
        val body = raw.substring(sep + 1)
        val ok = when (key to type) {
            "default_model" to "str", "permission_mode" to "str", "usd_to_cny_rate" to "str" -> body.isNotBlank()
            "context_window_tokens" to "int", "task_max_requests" to "int", "max_output_tokens_budget" to "int" -> body.toIntOrNull() != null
            "daily_budget_micros" to "long", "task_budget_micros" to "long" -> body.toLongOrNull() != null
            "prewarm_summary_enabled" to "bool", "subagent_enabled" to "bool", "strict_budget_mode" to "bool",
            "pro_ui_mode_enabled" to "bool", "privacy_secure_screen_enabled" to "bool",
            -> body == "true" || body == "false"
            else -> false
        }
        require(ok) { "偏好 $key 的值格式非法或与类型前缀不符：$raw" }
    }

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
            val tablesObj = root["tables"] as? JsonObject ?: throw IllegalArgumentException("清单缺少合法的 tables 对象")
            val missingTables = targetTables - tablesObj.keys
            val extraTables = tablesObj.keys - targetTables
            require(missingTables.isEmpty() && extraTables.isEmpty()) {
                "完整迁移包清单表集合与本机数据库用户表集合不一致：缺少表 ${missingTables.sorted()}，多出表 ${extraTables.sorted()}（拒绝不完整迁移包）"
            }
            val seenEntries = HashSet<String>()
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val n = en.nextElement().name
                if (!seenEntries.add(n)) throw IllegalArgumentException("压缩包存在重复条目名：$n")
            }
            val expectedTableEntries = targetTables.mapTo(HashSet()) { "$TABLES_PREFIX$it.json" }
            val actualTableEntries = seenEntries.filterTo(HashSet()) { it.startsWith(TABLES_PREFIX) && !it.endsWith("/") }
            require(actualTableEntries == expectedTableEntries) {
                "tables/ 数据文件集合与必需用户表不一致：多出 ${(actualTableEntries - expectedTableEntries).take(5)}，缺少 ${(expectedTableEntries - actualTableEntries).take(5)}"
            }

            val tablesMap = LinkedHashMap<String, JsonArray>()
            val tableNames = tablesObj.keys.toList().sorted()
            var totalRows = 0L
            for (t in tableNames) {
                require(t in targetTables) { "备份包含本机数据库不存在的表：$t" }
                val prim = tablesObj[t] as? JsonPrimitive
                require(prim != null && !prim.isString) { "表 $t 的声明行数不是整数标量" }
                val declaredForTable = prim.longOrNull ?: throw IllegalArgumentException("表 $t 声明行数非法：${prim.content}")
                require(declaredForTable >= 0L) { "表 $t 声明行数为负数（$declaredForTable）" }

                val cols = tableColumns(db, t)
                val colMap = cols.associateBy { it.name }
                val arr = Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, TABLES_PREFIX + "$t.json", MAX_JSON_ENTRY)).jsonArray
                require(declaredForTable == arr.size.toLong()) {
                    "表 $t 声明行数 $declaredForTable 与实际行数 ${arr.size} 不符"
                }
                val pkCols = cols.filter { it.pk > 0 }.sortedBy { it.pk }.map { it.name }
                val pkSeen = HashSet<String>()
                for (el in arr) {
                    val obj = el as? JsonObject ?: throw IllegalArgumentException("表 $t 存在非对象行")
                    for (k in obj.keys) require(k in colMap) { "表 $t 出现未知列：$k" }
                    if (pkCols.isNotEmpty()) {
                        require(pkCols.all { obj.containsKey(it) && obj[it] !is JsonNull }) { "表 $t 行缺少主键列值" }
                        val pkKey = pkCols.joinToString("\u0001") { col -> obj[col].toString() }
                        if (!pkSeen.add(pkKey)) throw IllegalArgumentException("表 $t 存在重复主键：$pkKey")
                    }
                }
                totalRows += arr.size
                tablesMap[t] = arr
            }
            val declaredRowsSum = tableNames.sumOf { (tablesObj.getValue(it) as JsonPrimitive).longOrNull ?: 0L }
            require(declaredRowsSum == totalRows) { "清单表行数总和与实际不符：声明 $declaredRowsSum 实际 $totalRows" }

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

            val wsArr = root["workspaceFiles"] as? JsonArray ?: throw IllegalArgumentException("清单缺少 workspaceFiles 数组")
            val wsEntries = WorkspaceBackupEngine.parseWorkspaceEntryArray(wsArr)
            val wsVerify = WorkspaceBackupEngine.verifyEntriesAgainstZip(zip, wsEntries, WORKSPACE_PREFIX)
            require(wsVerify.ok) { wsVerify.reason }

            val prefsObj = Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, PREFS_ENTRY)).jsonObject
            val prefs = LinkedHashMap<String, String>()
            for ((k, v) in prefsObj) {
                require(k in WHITELIST_PREF_KEYS) { "偏好包含非白名单键：$k" }
                val rawVal = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw IllegalArgumentException("偏好 $k 值必须是带类型前缀的字符串")
                validatePrefValueFormat(k, rawVal)
                prefs[k] = rawVal
            }
            return ParsedBundle(root, roomVer, tablesMap, wsEntries, prefs)
        }
    }

    private fun workspaceMetaMap(workspaceDir: File, targetCanonical: String, tmpCanonical: String): Map<String, Pair<Long, Long>> =
        WorkspaceBackupEngine.collectFiles(workspaceDir, targetCanonical, setOf(tmpCanonical))
            .associate { (rel, f) -> rel to (f.length() to f.lastModified()) }

    private fun assertWorkspaceUnchanged(workspaceDir: File, targetCanonical: String, tmpCanonical: String, before: Map<String, Pair<Long, Long>>) {
        val now = workspaceMetaMap(workspaceDir, targetCanonical, tmpCanonical)
        if (now.keys != before.keys) {
            throw IOException("导出期间工作区文件集合发生变化（前后数量 ${before.size}→${now.size}），已中止以保证快照一致性，请重试")
        }
        for ((rel, meta) in before) {
            if (now[rel] != meta) throw IOException("导出期间工作区文件 $rel 被并发修改（大小/修改时间变化），已中止以保证快照一致性，请重试")
        }
    }

    suspend fun exportFullMigration(
        targetFile: File,
        db: AppDatabase,
        workspaceDir: File,
        settingsStore: SettingsStore,
        context: Context,
        simulateQuotaBytes: Long? = null,
        renameOp: (File, File) -> Boolean = { f, t -> f.renameTo(t) },
    ): FullMigrationResult = withContext(Dispatchers.IO) {
        val parent = targetFile.absoluteFile.parentFile ?: return@withContext FullMigrationResult(false, "目标无父目录")
        parent.mkdirs()
        val tmpFile = File(parent, "${targetFile.name}.partial-${UUID.randomUUID()}.tmp")
        val stageDir = File(parent, ".fullmig-tables-${UUID.randomUUID()}")
        try {
            stageDir.mkdirs()
            val tables = userTables(db)
            val tableCounts = LinkedHashMap<String, Long>()
            val prefsMap = settingsStore.exportWhitelistedPreferences()
            val wsBefore = workspaceMetaMap(workspaceDir, targetFile.canonicalPath, tmpFile.canonicalPath)

            // Short consistent DB snapshot transaction: stream each table's rows one-by-one into per-table staging files
            // (never holds all tables' JSON objects or byte arrays in memory simultaneously).
            db.withTransaction {
                for (t in tables) {
                    val cols = tableColumns(db, t)
                    val stageJson = File(stageDir, "$t.json")
                    var rowCount = 0L
                    BufferedOutputStream(FileOutputStream(stageJson), 64 * 1024).use { out ->
                        out.write('['.code)
                        var firstRow = true
                        db.openHelper.writableDatabase.query("SELECT * FROM \"$t\"").use { c ->
                            while (c.moveToNext()) {
                                if (!firstRow) out.write(','.code)
                                firstRow = false
                                out.write(rowToJson(c, cols).toString().toByteArray(Charsets.UTF_8))
                                rowCount++
                            }
                        }
                        out.write(']'.code)
                    }
                    tableCounts[t] = rowCount
                }
            }

            afterSnapshotBeforeZipHookForTest?.invoke()
            assertWorkspaceUnchanged(workspaceDir, targetFile.canonicalPath, tmpFile.canonicalPath, wsBefore)

            val wsFiles = WorkspaceBackupEngine.collectFiles(workspaceDir, targetFile.canonicalPath, setOf(tmpFile.canonicalPath))
            val wsEntries = ArrayList<WorkspaceFileEntry>(wsFiles.size)
            val quota = WorkspaceBackupEngine.QuotaCounter()

            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile))).use { zos ->
                for (t in tables) {
                    WorkspaceBackupEngine.writeFileStreamEntry(zos, TABLES_PREFIX + "$t.json", File(stageDir, "$t.json"), quota, simulateQuotaBytes)
                }
                for ((rel, f) in wsFiles) {
                    val e = WorkspaceBackupEngine.writeFileEntryWithHash(zos, WORKSPACE_PREFIX + rel, f, quota, simulateQuotaBytes)
                    wsEntries += e.copy(path = rel)
                }
                assertWorkspaceUnchanged(workspaceDir, targetFile.canonicalPath, tmpFile.canonicalPath, wsBefore)
                val prefsNow = settingsStore.exportWhitelistedPreferences()
                if (prefsNow != prefsMap) throw IOException("导出期间白名单偏好被并发修改，已中止以保证快照一致性，请重试")
                val prefsJson = buildJsonObject { for ((k, v) in prefsMap) put(k, v) }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, PREFS_ENTRY, prefsJson, quota, simulateQuotaBytes)
                val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
                val manifest = buildJsonObject {
                    put("kind", KIND)
                    put("formatVersion", 1)
                    put("roomDbVersion", DALYOKO_DATABASE_VERSION)
                    put("versionName", info?.versionName ?: "8.6.2")
                    put("createdAt", System.currentTimeMillis())
                    val tc = buildJsonObject { for ((t, n) in tableCounts) put(t, n) }
                    put("tables", tc)
                    put("workspaceFiles", WorkspaceBackupEngine.entriesToJson(wsEntries))
                }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, MANIFEST, manifest, quota, simulateQuotaBytes)
            }

            val verified = verifyFullMigrationInternal(tmpFile, db)
            if (!verified.ok) throw IOException("完整迁移包导出后回读校验失败：${verified.reason}")
            WorkspaceBackupEngine.replaceTargetPreservingOld(tmpFile, targetFile, renameOp)
            FullMigrationResult(true, "完整迁移包已生成并通过回读完整性校验（${tables.size} 张表、${wsEntries.size} 个工作区文件，不含任何 API Key）", tables.size, tableCounts.values.sum(), wsEntries.size, databaseAndWorkspaceRestored = false)
        } catch (ce: CancellationException) {
            tmpFile.delete()
            stageDir.deleteRecursively()
            throw ce
        } catch (e: BackupReplaceException) {
            tmpFile.delete()
            FullMigrationResult(false, e.message ?: "完整迁移包替换失败")
        } catch (e: Exception) {
            tmpFile.delete()
            FullMigrationResult(false, "完整迁移导出未完成（旧备份未改动）：${e.message ?: "未知错误"}")
        } finally {
            stageDir.deleteRecursively()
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

    private fun nonEmptyTablesForMigration(db: AppDatabase): List<Pair<String, Long>> {
        val sdb = db.openHelper.writableDatabase
        val out = ArrayList<Pair<String, Long>>()
        for (t in userTables(db)) {
            val n: Long = if (t == "workspaces") {
                sdb.query(
                    "SELECT COUNT(*) FROM \"workspaces\" WHERE NOT (id = ? AND name = ?)",
                    arrayOf(WorkspaceEntity.DEFAULT_ID, WorkspaceEntity.DEFAULT_NAME),
                ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            } else {
                sdb.query("SELECT COUNT(*) FROM \"$t\"").use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }
            if (n != 0L) out += t to n
        }
        return out
    }

    private suspend fun applyAndVerifyPreferences(settingsStore: SettingsStore, prefs: Map<String, String>) {
        val overrideHook = preferenceRestoreOverrideForTest
        if (overrideHook != null) overrideHook.invoke(settingsStore, prefs)
        else settingsStore.restoreWhitelistedPreferences(prefs)
        val after = settingsStore.exportWhitelistedPreferences()
        val mismatched = prefs.filter { (k, expected) -> after[k] != expected }.keys
        if (mismatched.isNotEmpty()) throw IOException("白名单偏好回读核对不一致：${mismatched.joinToString()}")
    }

    suspend fun retryFullMigrationPreferences(
        file: File,
        targetDb: AppDatabase,
        settingsStore: SettingsStore,
    ): FullMigrationResult = withContext(Dispatchers.IO) {
        val parsed = try {
            parseAndValidateBundle(file, targetDb)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext FullMigrationResult(
                false, "迁移包校验未通过，无法重试偏好：${e.message ?: "校验失败"}", status = FullMigrationStatus.FAILED,
            )
        }
        try {
            applyAndVerifyPreferences(settingsStore, parsed.preferences)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext FullMigrationResult(
                false,
                "偏好重试仍未成功（未触碰数据库与工作区文件）：${e.message ?: "I/O 错误"}",
                status = FullMigrationStatus.PARTIAL_PREFERENCES_FAILED,
                databaseAndWorkspaceRestored = true,
                failedPreferenceKeys = parsed.preferences.keys.toList(),
            )
        }
        FullMigrationResult(
            true,
            "白名单偏好已重新写入并回读核对一致（${parsed.preferences.size} 项）；数据库表行与工作区文件未做任何改动",
            status = FullMigrationStatus.COMPLETE,
            databaseAndWorkspaceRestored = true,
        )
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return@withContext FullMigrationResult(false, "恢复前校验失败（目标未改动）：${e.message ?: "校验失败"}")
        }
        val nonEmpty = nonEmptyTablesForMigration(targetDb)
        if (nonEmpty.isNotEmpty()) {
            return@withContext FullMigrationResult(
                false,
                "完整迁移只允许恢复到全新空环境（仅允许系统默认空工作区初始行）；检测到目标库非空表：" +
                    nonEmpty.joinToString { (t, n) -> "$t（$n 行）" } + "，已拒绝混入历史数据且目标未改动",
            )
        }
        val targetDirExisted = targetWorkspaceDir.exists()
        if (targetDirExisted && (!targetWorkspaceDir.isDirectory || !targetWorkspaceDir.listFiles().isNullOrEmpty())) {
            return@withContext FullMigrationResult(false, "目标工作区目录非空，已拒绝覆盖")
        }

        val wsRes = WorkspaceBackupEngine.restoreEntriesFromZipToEmptyDir(
            file, parsed.workspaceEntries, WORKSPACE_PREFIX, targetWorkspaceDir,
        )
        if (!wsRes.ok) return@withContext FullMigrationResult(false, "工作区文件恢复失败（未写入数据库）：${wsRes.reason}")

        // Rollback ONLY files we created whose content was not modified externally; never delete unrelated or externally edited files.
        val expectedShas = parsed.workspaceEntries.associate { it.path to it.sha256 }
        val wsRollback: () -> Pair<List<String>, Int> = {
            var cleaned = 0
            val rootCanon = targetWorkspaceDir.canonicalFile
            val dirPaths = HashSet<String>()
            for (rel in expectedShas.keys.sortedByDescending { it.count { ch -> ch == '/' } }) {
                val f = File(targetWorkspaceDir, rel).canonicalFile
                if (f.path.startsWith(rootCanon.path + File.separator)) {
                    var d = f.parentFile
                    while (d != null && d.canonicalPath.startsWith(rootCanon.path + File.separator)) {
                        dirPaths.add(d.canonicalPath)
                        d = d.canonicalFile.parentFile
                    }
                    if (f.isFile && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                        val sha = runCatching { WorkspaceBackupEngine.sha256File(f) }.getOrNull()
                        if (sha != null && sha == expectedShas[rel]) {
                            if (f.delete() || !f.exists()) cleaned++
                        }
                    }
                }
            }
            for (dp in dirPaths.sortedDescending()) {
                val d = File(dp)
                if (d.isDirectory && d.listFiles().isNullOrEmpty()) d.delete()
            }
            if (!targetDirExisted && targetWorkspaceDir.isDirectory && targetWorkspaceDir.listFiles().isNullOrEmpty()) {
                targetWorkspaceDir.delete()
            }
            val remainingFiles = if (targetWorkspaceDir.isDirectory) {
                targetWorkspaceDir.walkTopDown().filter { it.isFile }
                    .map { it.relativeTo(targetWorkspaceDir).path.replace(File.separatorChar, '/') }
                    .sorted().toList()
            } else emptyList()
            Pair(remainingFiles, cleaned)
        }

        try {
            val tables = parsed.tablesJson.keys.toList()
            val ordered = fkOrderedTables(targetDb, tables)
            targetDb.withTransaction {
                val sdb = targetDb.openHelper.writableDatabase
                sdb.execSQL("PRAGMA defer_foreign_keys = ON")
                for (t in ordered) {
                    if (t == "workspaces") {
                        // Replace the system pre-created default workspace row so bundle workspaces rows match exactly.
                        sdb.execSQL(
                            "DELETE FROM workspaces WHERE id = ? AND name = ?",
                            arrayOf(WorkspaceEntity.DEFAULT_ID, WorkspaceEntity.DEFAULT_NAME),
                        )
                    }
                    val arr = parsed.tablesJson[t] ?: continue
                    val colMap = tableColumns(targetDb, t).associateBy { it.name }
                    for (el in arr) {
                        val cv = jsonToContentValues(el.jsonObject, colMap)
                        val inserted = sdb.insert(t, SQLiteDatabase.CONFLICT_ABORT, cv)
                        if (inserted == -1L) throw IllegalStateException("写入表 $t 行失败（未覆盖任何已有行）")
                    }
                }
                val nowMs = System.currentTimeMillis()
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
                for ((t, arr) in parsed.tablesJson) {
                    val cnt = sdb.query("SELECT COUNT(*) FROM \"$t\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
                    if (cnt != arr.size.toLong()) throw IllegalStateException("表 $t 恢复行数不符：期望 ${arr.size} 实际 $cnt")
                }
                sdb.query("PRAGMA foreign_key_check").use { c ->
                    if (c.moveToFirst()) throw IllegalStateException("外键一致性检查未通过：${c.getString(0)}")
                }
                beforeDbCommitHookForTest?.invoke()
            }
        } catch (ce: CancellationException) {
            wsRollback()
            throw ce
        } catch (e: Exception) {
            val (preserved, cleaned) = wsRollback()
            val reason = if (preserved.isEmpty()) {
                "数据库导入失败并已回滚（数据库 0 行残留，本次恢复的 $cleaned 个迁移工作区文件已清理）：${e.message ?: "事务失败"}"
            } else {
                "数据库导入失败，已回滚全部数据库写入并清理 $cleaned 个未被改动的迁移文件；另有 ${preserved.size} 个恢复期间外部新增或被外部修改的文件未擅自删除，已完整保留在 ${targetWorkspaceDir.absolutePath}：${preserved.take(8).joinToString()}${if (preserved.size > 8) " 等" else ""}。原始失败原因：${e.message ?: "事务失败"}"
            }
            return@withContext FullMigrationResult(
                false, reason, preservedFilesDuringRollback = preserved, status = FullMigrationStatus.FAILED,
            )
        }

        val totalRows = parsed.tablesJson.values.sumOf { it.size.toLong() }
        if (applyPreferences) {
            try {
                applyAndVerifyPreferences(settingsStore, parsed.preferences)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return@withContext FullMigrationResult(
                    false,
                    "部分成功：数据库（${parsed.tablesJson.size} 张表、$totalRows 行）与 ${parsed.workspaceEntries.size} 个工作区文件已完整导入并保留，但白名单偏好写入失败（${e.message ?: "I/O 错误"}）。请使用「仅重试写入白名单偏好」功能重试，重试不会重复导入数据库或工作区文件。",
                    parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
                    status = FullMigrationStatus.PARTIAL_PREFERENCES_FAILED,
                    databaseAndWorkspaceRestored = true,
                    failedPreferenceKeys = parsed.preferences.keys.toList(),
                )
            }
        }
        val prefNote = if (applyPreferences) "白名单非敏感偏好已写入并回读一致；" else "本次按演练模式未写入偏好；"
        FullMigrationResult(
            true,
            "完整迁移已恢复到全新环境（${parsed.tablesJson.size} 张表、$totalRows 行、${parsed.workspaceEntries.size} 个工作区文件）；${prefNote}非终态运行/队列/调度已全部置为待确认，绝不会自动重跑；API Key 未迁移，请重新输入。",
            parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
            status = FullMigrationStatus.COMPLETE,
            databaseAndWorkspaceRestored = true,
        )
    }
}
