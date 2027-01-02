package com.example.dalyoko.data.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.withTransaction
import com.example.dalyoko.data.SettingsStore
import com.example.dalyoko.data.isValidWhitelistedPrefValue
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

enum class FullMigrationStatus { COMPLETE, PARTIAL_PREFERENCES_FAILED, NEEDS_REPAIR, FAILED }

enum class DbCommitProbe { COMMITTED, NOT_COMMITTED, UNKNOWN }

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
    val externalFileCount: Int = 0,
    val externalMissingCount: Long = 0L,
    val previousWorkspaceBackupPath: String? = null,
    val missingExternalNames: List<String> = emptyList(),
    val legacyFormatWarning: String? = null,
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
    private const val EXTERNAL_PREFIX = "external_files/"
    private const val PENDING_WS_MARKER = ".dalyoko-full-mig-pending.json"
    private val EXTERNAL_ALLOWED_ROOTS = setOf("chat-files", "imports", "restored-attachments", "queued-drafts", "scheduled-drafts")
    private const val KIND = "dalyoko-full-migration"
    private const val MAX_JSON_ENTRY = 512L * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = false }

    internal var preferenceRestoreOverrideForTest: (suspend (SettingsStore, Map<String, String>) -> Unit)? = null
    internal var beforeDbCommitHookForTest: (suspend () -> Unit)? = null
    internal var afterSnapshotBeforeZipHookForTest: (suspend () -> Unit)? = null
    internal var beforePendingMarkerWriteHookForTest: ((Boolean) -> Unit)? = null
    internal var afterWorkspaceMovedHookForTest: (suspend () -> Unit)? = null
    internal var afterPreparedMarkerHookForTest: (suspend () -> Unit)? = null
    internal var renameWorkspaceForRecoveryForTest: ((File, File) -> Boolean)? = null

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
        val externalEntries: List<WorkspaceFileEntry> = emptyList(),
        val externalSourcesByPath: Map<String, List<String>> = emptyMap(),
        val externalMissingCount: Long = 0L,
        val missingExternalNames: List<String> = emptyList(),
        val legacyFormatWarning: String? = null,
        val isLegacyFormat: Boolean = false,
    )

    private fun validatePrefValueFormat(key: String, raw: String) {
        require(isValidWhitelistedPrefValue(key, raw)) { "偏好 $key 的值格式非法、越界或不在允许集合内：$raw" }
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
            val formatEl = root["formatVersion"]
            val formatVersion = if (formatEl == null || formatEl is JsonNull) 1 else {
                val prim = formatEl as? JsonPrimitive ?: throw IllegalArgumentException("清单 formatVersion 必须是整数")
                require(!prim.isString) { "清单 formatVersion 必须是数字而非字符串" }
                val v = prim.longOrNull ?: throw IllegalArgumentException("清单 formatVersion 非法：${prim.content}")
                v.toInt()
            }
            require(formatVersion == 1 || formatVersion == 2) {
                "不支持的完整迁移包格式版本 formatVersion=$formatVersion（支持 1、2）"
            }
            val hasExternalMetadata = root["externalFiles"] != null || root["missingExternalPaths"] != null
            val strictExternalValidation = formatVersion >= 2 || hasExternalMetadata

            val extEl = root["externalFiles"]
            val extArr: JsonArray = when {
                extEl == null || extEl is JsonNull -> {
                    if (strictExternalValidation) throw IllegalArgumentException("清单缺少 externalFiles 数组")
                    JsonArray(emptyList())
                }
                extEl is JsonArray -> extEl
                else -> throw IllegalArgumentException("清单 externalFiles 字段必须是数组")
            }
            val extEntries = WorkspaceBackupEngine.parseWorkspaceEntryArray(extArr)
            val extSources = HashMap<String, MutableList<String>>()
            val seenSourceOwner = HashMap<String, String>()
            for (el in extArr) {
                val o = el as? JsonObject ?: throw IllegalArgumentException("清单 externalFiles 存在非对象项")
                val p = (o["path"] as? JsonPrimitive)?.content ?: throw IllegalArgumentException("externalFiles 项缺少 path")
                val list = extSources.getOrPut(p) { ArrayList() }
                val spEl = o["sourcePaths"]
                if (strictExternalValidation) {
                    val spArr = spEl as? JsonArray
                        ?: throw IllegalArgumentException("externalFiles 项 $p 缺少合法 sourcePaths 数组")
                    require(spArr.isNotEmpty()) { "externalFiles 项 $p 的 sourcePaths 为空，无法映射数据库附件引用" }
                    val seenInThisEntry = HashSet<String>()
                    for (s in spArr) {
                        val prim = s as? JsonPrimitive
                        require(prim != null && prim.isString && prim.content.isNotBlank()) { "externalFiles.sourcePaths 元素必须是非空字符串" }
                        require(seenInThisEntry.add(prim.content)) { "externalFiles 项 $p 的 sourcePaths 内部重复：${prim.content}" }
                        val prevOwner = seenSourceOwner.putIfAbsent(prim.content, p)
                        require(prevOwner == null) {
                            "同一来源路径被映射到多个不同外部文件条目（后写覆盖拒绝）：${prim.content} 同时映射到 $prevOwner 与 $p"
                        }
                        list.add(prim.content)
                    }
                }
            }
            for (fe in extEntries) {
                val top = fe.path.substringBefore('/')
                require(fe.path.contains('/') && top in EXTERNAL_ALLOWED_ROOTS) {
                    "externalFiles 文件路径必须位于应用附件目录内（chat-files/imports/restored-attachments/queued-drafts/scheduled-drafts），拒绝写入其他路径：${fe.path}"
                }
            }
            val extVerify = WorkspaceBackupEngine.verifyEntriesAgainstZip(zip, extEntries, EXTERNAL_PREFIX)
            require(extVerify.ok) { "外部附件包内校验失败：${extVerify.reason}" }

            val allDbPaths = LinkedHashSet<String>()
            val activeDbPaths = LinkedHashSet<String>()
            val nameByPath = HashMap<String, String>()
            for ((t, arr) in tablesMap) {
                for (rowEl in arr) {
                    val obj = rowEl as? JsonObject ?: continue
                    scanRowLocalPaths(t, obj, allDbPaths, activeDbPaths, nameByPath)
                }
            }

            val missingEl = root["externalMissingCount"]
            val declaredMissingCount = if (missingEl == null || missingEl is JsonNull) null else {
                val prim = missingEl as? JsonPrimitive ?: throw IllegalArgumentException("externalMissingCount 必须是整数")
                require(!prim.isString) { "externalMissingCount 必须是数字而非字符串" }
                val v = prim.longOrNull ?: throw IllegalArgumentException("externalMissingCount 非法：${missingEl}")
                require(v >= 0L) { "externalMissingCount 不能为负" }
                v
            }

            val effectiveMissingCount: Long
            val missingNames: List<String>
            val legacyWarning: String?
            val isLegacy: Boolean
            if (strictExternalValidation) {
                val missingArrEl = root["missingExternalPaths"]
                val missingArr = missingArrEl as? JsonArray
                    ?: throw IllegalArgumentException("清单缺少 missingExternalPaths 数组（声明未打包的来源路径以做引用完备校验）")
                val missingSet = HashSet<String>()
                for (el in missingArr) {
                    val prim = el as? JsonPrimitive
                    require(prim != null && prim.isString && prim.content.isNotBlank()) { "missingExternalPaths 元素必须是非空字符串" }
                    require(missingSet.add(prim.content)) { "missingExternalPaths 存在重复来源路径：${prim.content}" }
                }
                val packedSourceSet = seenSourceOwner.keys
                require(packedSourceSet.intersect(missingSet).isEmpty()) { "同一来源路径同时出现在 externalFiles 映射与 missingExternalPaths 中" }
                val mappedUnion = packedSourceSet + missingSet
                val unmapped = allDbPaths - mappedUnion
                val undeclared = mappedUnion - allDbPaths
                require(unmapped.isEmpty() && undeclared.isEmpty()) {
                    "外部附件来源映射与数据库附件路径引用集合不一致：数据库有 ${unmapped.size} 处本地附件路径未在清单映射或缺失中声明" +
                        (if (unmapped.isNotEmpty()) "（如 ${unmapped.take(2)}）" else "") +
                        (if (undeclared.isNotEmpty()) "；清单另有 ${undeclared.size} 处非数据库引用的多余映射" else "")
                }
                val computedActiveMissing = activeDbPaths.count { it in missingSet }.toLong()
                require(declaredMissingCount != null && declaredMissingCount == computedActiveMissing) {
                    "清单 externalMissingCount=$declaredMissingCount 与按活跃引用核实的有效缺失数 $computedActiveMissing 不一致"
                }
                effectiveMissingCount = computedActiveMissing
                missingNames = activeDbPaths.filter { it in missingSet }.toList().sorted().map { nameByPath[it] ?: File(it).name }
                legacyWarning = null
                isLegacy = false
            } else {
                val packedSourceSet = extSources.values.flatten().toSet()
                val legacyUnpackedActive = activeDbPaths.filter { it !in packedSourceSet }.toList().sorted()
                effectiveMissingCount = legacyUnpackedActive.size.toLong()
                legacyWarning = "该迁移包由旧版本创建（格式 formatVersion=$formatVersion），未包含完整的聊天附件原文件；按数据库记录估算约 $effectiveMissingCount 处有效附件本地文件可能无法打开。恢复后请先核对附件，在确认无误前请保留原设备数据。"
                missingNames = legacyUnpackedActive.take(20).map { nameByPath[it] ?: File(it).name }
                isLegacy = true
            }
            return ParsedBundle(root, roomVer, tablesMap, wsEntries, prefs, extEntries, extSources, effectiveMissingCount, missingNames, legacyWarning, isLegacy)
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
        if (!parent.mkdirs() && !parent.isDirectory) return@withContext FullMigrationResult(false, "无法创建目标父目录，未开始导出")
        val tmpFile = File(parent, "${targetFile.name}.partial-${UUID.randomUUID()}.tmp")
        val stageDir = File(parent, ".fullmig-tables-${UUID.randomUUID()}")
        try {
            if (!stageDir.mkdirs() && !stageDir.isDirectory) throw IOException("无法创建迁移暂存目录")
            val tables = userTables(db)
            val tableCounts = LinkedHashMap<String, Long>()
            val prefsMap = settingsStore.exportWhitelistedPreferences()
            val wsBefore = workspaceMetaMap(workspaceDir, targetFile.canonicalPath, tmpFile.canonicalPath)

            val allRawPaths = LinkedHashSet<String>()
            val activeRawPaths = LinkedHashSet<String>()
            val nameByPath = HashMap<String, String>()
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
                                val rowObj = rowToJson(c, cols)
                                out.write(rowObj.toString().toByteArray(Charsets.UTF_8))
                                scanRowLocalPaths(t, rowObj, allRawPaths, activeRawPaths, nameByPath)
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

            val usedRels = HashSet<String>()
            val canonRelMap = LinkedHashMap<String, String>()
            val relToFile = LinkedHashMap<String, File>()
            val relToRawSources = LinkedHashMap<String, LinkedHashSet<String>>()
            val packedSourceSet = LinkedHashSet<String>()
            for (raw in allRawPaths.sorted()) {
                val f = File(raw)
                if (!f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) continue
                val canon = runCatching { f.canonicalFile }.getOrDefault(f.absoluteFile)
                if (!canon.isFile) continue
                packedSourceSet.add(raw)
                val rel = canonRelMap.getOrPut(canon.path) {
                    val r = plannedExternalRelativePath(canon, usedRels)
                    relToFile[r] = canon
                    relToRawSources[r] = LinkedHashSet()
                    r
                }
                relToRawSources.getValue(rel).add(raw)
            }
            val unpackedRawSet = allRawPaths - packedSourceSet
            val activeMissingList = activeRawPaths.filter { it in unpackedRawSet }.toList().sorted()
            val activeMissingCount = activeMissingList.size.toLong()
            val activeMissingNames = activeMissingList.map { nameByPath[it] ?: File(it).name }
            val extMetaBefore = relToFile.values.associate { it.path to (it.length() to it.lastModified()) }
            val extEntries = ArrayList<WorkspaceFileEntry>(relToFile.size)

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
                for ((rel, f) in relToFile) {
                    val e = WorkspaceBackupEngine.writeFileEntryWithHash(zos, EXTERNAL_PREFIX + rel, f, quota, simulateQuotaBytes)
                    extEntries += e.copy(path = rel)
                }
                assertWorkspaceUnchanged(workspaceDir, targetFile.canonicalPath, tmpFile.canonicalPath, wsBefore)
                for ((cp, meta) in extMetaBefore) {
                    val f = File(cp)
                    if (!f.isFile || f.length() != meta.first || f.lastModified() != meta.second) {
                        throw IOException("导出期间外部附件文件被并发修改：${f.name}，已中止以保证快照一致性，请重试")
                    }
                }
                val prefsNow = settingsStore.exportWhitelistedPreferences()
                if (prefsNow != prefsMap) throw IOException("导出期间白名单偏好被并发修改，已中止以保证快照一致性，请重试")
                val prefsJson = buildJsonObject { for ((k, v) in prefsMap) put(k, v) }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, PREFS_ENTRY, prefsJson, quota, simulateQuotaBytes)
                val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
                val manifest = buildJsonObject {
                    put("kind", KIND)
                    put("formatVersion", 2)
                    put("features", buildJsonArray {
                        add(JsonPrimitive("workspace"))
                        add(JsonPrimitive("preferences"))
                        add(JsonPrimitive("external_attachments"))
                    })
                    put("roomDbVersion", DALYOKO_DATABASE_VERSION)
                    put("versionName", info?.versionName ?: "8.6.2")
                    put("createdAt", System.currentTimeMillis())
                    val tc = buildJsonObject { for ((t, n) in tableCounts) put(t, n) }
                    put("tables", tc)
                    put("workspaceFiles", WorkspaceBackupEngine.entriesToJson(wsEntries))
                    put("externalFiles", buildJsonArray {
                        for (e in extEntries) {
                            add(buildJsonObject {
                                put("path", e.path)
                                put("size", e.size)
                                put("sha256", e.sha256)
                                put("sourcePaths", buildJsonArray { for (sp in relToRawSources[e.path].orEmpty()) add(JsonPrimitive(sp)) })
                            })
                        }
                    })
                    put("missingExternalPaths", buildJsonArray { for (mp in unpackedRawSet.sorted()) add(JsonPrimitive(mp)) })
                    put("externalMissingCount", activeMissingCount)
                }.toString().toByteArray(Charsets.UTF_8)
                WorkspaceBackupEngine.writeBytesEntry(zos, MANIFEST, manifest, quota, simulateQuotaBytes)
            }

            val verified = verifyFullMigrationInternal(tmpFile, db)
            if (!verified.ok) throw IOException("完整迁移包导出后回读校验失败：${verified.reason}")
            WorkspaceBackupEngine.replaceTargetPreservingOld(tmpFile, targetFile, renameOp)
            val missNote = if (activeMissingCount > 0L) "；注意：${activeMissingCount} 处有效附件原文件缺失未能打包（如 ${activeMissingNames.take(3).joinToString("、")}），恢复后可能无法打开，请保留源设备数据" else ""
            FullMigrationResult(
                true,
                "完整迁移包已生成并通过回读完整性校验（${tables.size} 张表、${wsEntries.size} 个工作区文件、${extEntries.size} 个外部附件原文件，不含任何 API Key）$missNote",
                tables.size, tableCounts.values.sum(), wsEntries.size, databaseAndWorkspaceRestored = false,
                externalFileCount = extEntries.size, externalMissingCount = activeMissingCount,
                missingExternalNames = activeMissingNames,
            )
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
        val verifyReason = buildString {
            append("完整迁移包校验通过")
            when {
                parsed.legacyFormatWarning != null -> append("（警告：${parsed.legacyFormatWarning}）")
                parsed.externalMissingCount > 0L -> append("（警告：源端有 ${parsed.externalMissingCount} 处有效附件原文件缺失未能打包，恢复后可能无法打开。）")
            }
        }
        FullMigrationResult(
            true, verifyReason, parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
            externalFileCount = parsed.externalEntries.size, externalMissingCount = parsed.externalMissingCount,
            missingExternalNames = parsed.missingExternalNames, legacyFormatWarning = parsed.legacyFormatWarning,
        )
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
        targetExternalFilesDir: File? = null,
        onDatabaseCommitted: suspend () -> Unit = {},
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

        val resolvedExtRoot = (targetExternalFilesDir
            ?: targetWorkspaceDir.absoluteFile.parentFile
            ?: targetWorkspaceDir).canonicalFile
        val extRootExistedBefore = resolvedExtRoot.exists()
        val extCreatedFiles = ArrayList<Pair<File, String>>()
        val extCreatedDirs = ArrayList<File>()
        val extStageDir = File(resolvedExtRoot, ".ext-restore-staging-${UUID.randomUUID()}")
        val sourceToTargetPath = HashMap<String, String>()

        val extRollback: () -> Pair<List<String>, Int> = {
            var extCleaned = 0
            val extPreserved = ArrayList<String>()
            for ((f, sha) in extCreatedFiles.asReversed()) {
                if (f.isFile && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                    val curSha = runCatching { WorkspaceBackupEngine.sha256File(f) }.getOrNull()
                    if (curSha == sha) {
                        if (f.delete() || !f.exists()) extCleaned++
                    } else {
                        extPreserved += f.absolutePath
                    }
                }
            }
            for (d in extCreatedDirs.sortedByDescending { it.path.length }) {
                if (d.isDirectory && !java.nio.file.Files.isSymbolicLink(d.toPath()) && d.listFiles().isNullOrEmpty()) d.delete()
            }
            extStageDir.deleteRecursively()
            if (!extRootExistedBefore && resolvedExtRoot.isDirectory && resolvedExtRoot.listFiles().isNullOrEmpty()) {
                resolvedExtRoot.delete()
            }
            Pair(extPreserved, extCleaned)
        }

        if (parsed.externalEntries.isNotEmpty()) {
            try {
                if (!resolvedExtRoot.mkdirs() && !resolvedExtRoot.isDirectory) throw IOException("无法创建外部附件恢复根目录")
                if (!extStageDir.mkdirs() && !extStageDir.isDirectory) throw IOException("无法创建外部附件暂存目录")
                ZipFile(file).use { zip ->
                    for ((idx, fe) in parsed.externalEntries.withIndex()) {
                        val entry = zip.getEntry(EXTERNAL_PREFIX + fe.path) ?: throw IOException("缺少外部附件条目：${fe.path}")
                        val staged = File(extStageDir, "f$idx.part")
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                        var written = 0L
                        zip.getInputStream(entry).use { input ->
                            FileOutputStream(staged).use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n > 0) {
                                        out.write(buf, 0, n)
                                        digest.update(buf, 0, n)
                                        written += n
                                    }
                                }
                            }
                        }
                        val hex = digest.digest().joinToString("") { "%02x".format(it) }
                        if (written != fe.size || hex != fe.sha256) throw IOException("外部附件落盘校验失败：${fe.path}")
                        var dest = File(resolvedExtRoot, fe.path).canonicalFile
                        if (!dest.path.startsWith(resolvedExtRoot.path + File.separator)) throw IOException("外部附件目标路径越界：${fe.path}")
                        var reuseExisting = false
                        if (dest.exists()) {
                            val same = dest.isFile && dest.length() == fe.size &&
                                runCatching { WorkspaceBackupEngine.sha256File(dest) }.getOrNull() == fe.sha256
                            if (same) {
                                reuseExisting = true
                            } else {
                                val parent = dest.parentFile ?: resolvedExtRoot
                                val base = dest.name
                                var alt = File(parent, "$base.mig-${fe.sha256.take(12)}")
                                var k = 2
                                while (alt.exists()) {
                                    alt = File(parent, "$base.mig-${fe.sha256.take(12)}-$k")
                                    k++
                                }
                                dest = alt.canonicalFile
                                if (!dest.path.startsWith(resolvedExtRoot.path + File.separator)) throw IOException("外部附件冲突避让路径越界")
                            }
                        }
                        val parentDir = dest.parentFile ?: throw IOException("外部附件目标无父目录")
                        if (!parentDir.exists()) {
                            val chain = ArrayList<File>()
                            var cur: File? = parentDir
                            while (cur != null && cur.canonicalPath.startsWith(resolvedExtRoot.path + File.separator) && !cur.exists()) {
                                chain.add(cur)
                                cur = cur.parentFile
                            }
                            if (!parentDir.mkdirs() && !parentDir.isDirectory) throw IOException("无法创建外部附件目标目录：${parentDir.path}")
                            for (cDir in chain.asReversed()) if (cDir.isDirectory && cDir !in extCreatedDirs) extCreatedDirs.add(cDir)
                        }
                        if (reuseExisting) {
                            staged.delete()
                        } else {
                            if (!staged.renameTo(dest)) {
                                staged.inputStream().use { ins -> FileOutputStream(dest).use { os -> ins.copyTo(os) } }
                                staged.delete()
                            }
                            if (!dest.isFile || dest.length() != fe.size) throw IOException("外部附件写入目标失败：${fe.path}")
                            extCreatedFiles += dest to fe.sha256
                        }
                        val destPath = dest.absolutePath
                        for (sp in parsed.externalSourcesByPath[fe.path].orEmpty()) sourceToTargetPath[sp] = destPath
                    }
                }
                extStageDir.deleteRecursively()
            } catch (ce: CancellationException) {
                extRollback()
                wsRollback()
                throw ce
            } catch (e: Exception) {
                val (ep, _) = extRollback()
                wsRollback()
                return@withContext FullMigrationResult(
                    false,
                    "外部附件原文件恢复失败（未写入数据库，已回滚本次工作区文件）：${e.message ?: "I/O 错误"}" +
                        (if (ep.isNotEmpty()) "；部分外部修改过的文件已保留：${ep.take(3).joinToString()}" else ""),
                    status = FullMigrationStatus.FAILED,
                )
            }
        }

        val tablesForInsert = LinkedHashMap<String, JsonArray>()
        for ((t, arr) in parsed.tablesJson) tablesForInsert[t] = remapTableRowsForExternalFiles(t, arr, sourceToTargetPath)

        val tables = parsed.tablesJson.keys.toList()
        val ordered = fkOrderedTables(targetDb, tables)
        try {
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
                    val arr = tablesForInsert[t] ?: continue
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
                for ((t, arr) in tablesForInsert) {
                    val cnt = sdb.query("SELECT COUNT(*) FROM \"$t\"").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
                    if (cnt != arr.size.toLong()) throw IllegalStateException("表 $t 恢复行数不符：期望 ${arr.size} 实际 $cnt")
                }
                sdb.query("PRAGMA foreign_key_check").use { c ->
                    if (c.moveToFirst()) throw IllegalStateException("外键一致性检查未通过：${c.getString(0)}")
                }
                beforeDbCommitHookForTest?.invoke()
            }
        } catch (ce: CancellationException) {
            extRollback()
            wsRollback()
            throw ce
        } catch (e: Exception) {
            val (ep, ec) = extRollback()
            val (preserved, cleaned) = wsRollback()
            val baseReason = if (preserved.isEmpty()) {
                "数据库导入失败并已回滚（数据库 0 行残留，本次恢复的 $cleaned 个迁移工作区文件已清理）：${e.message ?: "事务失败"}"
            } else {
                "数据库导入失败，已回滚全部数据库写入并清理 $cleaned 个未被改动的迁移文件；另有 ${preserved.size} 个恢复期间外部新增或被外部修改的文件未擅自删除，已完整保留在 ${targetWorkspaceDir.absolutePath}：${preserved.take(8).joinToString()}${if (preserved.size > 8) " 等" else ""}。原始失败原因：${e.message ?: "事务失败"}"
            }
            val extNoteFail = (if (ec > 0) "，本次恢复的 $ec 个外部附件文件也已清理" else "") +
                (if (ep.isNotEmpty()) "；另有 ${ep.size} 个恢复期间被外部修改的外部附件文件未擅自删除：${ep.take(5).joinToString()}" else "")
            return@withContext FullMigrationResult(
                false, baseReason + extNoteFail, preservedFilesDuringRollback = preserved + ep, status = FullMigrationStatus.FAILED,
            )
        }

        val totalRows = parsed.tablesJson.values.sumOf { it.size.toLong() }
        // Post-commit callback runs ONLY after withTransaction has succeeded. Never run file/DB rollback here:
        // committed database rows must always keep their restored files.
        try {
            onDatabaseCommitted()
        } catch (ce: CancellationException) {
            return@withContext FullMigrationResult(
                false,
                "数据库事务已提交（${parsed.tablesJson.size} 张表、$totalRows 行），${parsed.workspaceEntries.size} 个工作区文件与 ${parsed.externalEntries.size} 个外部附件文件已完整导入并保留；提交后的迁移标记收尾写入被取消。数据可直接使用，请勿重复导入。",
                parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
                status = FullMigrationStatus.NEEDS_REPAIR,
                databaseAndWorkspaceRestored = true,
                externalFileCount = parsed.externalEntries.size, externalMissingCount = parsed.externalMissingCount,
                missingExternalNames = parsed.missingExternalNames, legacyFormatWarning = parsed.legacyFormatWarning,
            )
        } catch (e: Exception) {
            return@withContext FullMigrationResult(
                false,
                "部分成功（数据库已提交）：数据库（${parsed.tablesJson.size} 张表、$totalRows 行）与 ${parsed.workspaceEntries.size} 个工作区文件已完整导入并保留，${parsed.externalEntries.size} 个外部附件原文件已保留可正常打开；仅提交后的迁移收尾标记写入失败（${e.message ?: "I/O 错误"}）。请勿再次导入或清理数据，重启应用不会删除这些已提交文件。",
                parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
                status = FullMigrationStatus.NEEDS_REPAIR,
                databaseAndWorkspaceRestored = true,
                externalFileCount = parsed.externalEntries.size, externalMissingCount = parsed.externalMissingCount,
                missingExternalNames = parsed.missingExternalNames, legacyFormatWarning = parsed.legacyFormatWarning,
            )
        }
        if (applyPreferences) {
            try {
                applyAndVerifyPreferences(settingsStore, parsed.preferences)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return@withContext FullMigrationResult(
                    false,
                    "部分成功：数据库（${parsed.tablesJson.size} 张表、$totalRows 行）与 ${parsed.workspaceEntries.size} 个工作区文件已完整导入并保留，但白名单偏好写入失败（${e.message ?: "I/O 错误"}）。请使用「仅重试写入白名单偏好」功能重试，重试不会重复导入数据库或工作区文件。" +
                        "外部附件原文件已一并导入 ${parsed.externalEntries.size} 个并更新本地路径引用。" + migrationMissingNoteForResult(parsed),
                    parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
                    status = FullMigrationStatus.PARTIAL_PREFERENCES_FAILED,
                    databaseAndWorkspaceRestored = true,
                    failedPreferenceKeys = parsed.preferences.keys.toList(),
                    externalFileCount = parsed.externalEntries.size, externalMissingCount = parsed.externalMissingCount,
                    missingExternalNames = parsed.missingExternalNames, legacyFormatWarning = parsed.legacyFormatWarning,
                )
            }
        }
        val prefNote = if (applyPreferences) "白名单非敏感偏好已写入并回读一致；" else "本次按演练模式未写入偏好；"
        val extNote = (if (parsed.isLegacyFormat) "" else "外部附件原文件已一并迁移 ${parsed.externalEntries.size} 个并更新本地路径引用至本机新目录。") + migrationMissingNoteForResult(parsed)
        FullMigrationResult(
            true,
            "完整迁移已恢复到全新环境（${parsed.tablesJson.size} 张表、$totalRows 行、${parsed.workspaceEntries.size} 个工作区文件）；${prefNote}非终态运行/队列/调度已全部置为待确认，绝不会自动重跑；API Key 未迁移，请重新输入。" + extNote,
            parsed.tablesJson.size, totalRows, parsed.workspaceEntries.size,
            status = FullMigrationStatus.COMPLETE,
            databaseAndWorkspaceRestored = true,
            externalFileCount = parsed.externalEntries.size, externalMissingCount = parsed.externalMissingCount,
            missingExternalNames = parsed.missingExternalNames, legacyFormatWarning = parsed.legacyFormatWarning,
        )
    }

    suspend fun restoreFullMigrationToDefaultWorkspace(
        file: File,
        targetDb: AppDatabase,
        targetFilesDir: File,
        settingsStore: SettingsStore,
        applyPreferences: Boolean = true,
    ): FullMigrationResult = withContext(Dispatchers.IO) {
        val canonFilesDir = targetFilesDir.canonicalFile
        val defaultWs = File(canonFilesDir, "workspace")
        val markerFile = File(canonFilesDir, PENDING_WS_MARKER)
        if (defaultWs.exists() && (!defaultWs.isDirectory || java.nio.file.Files.isSymbolicLink(defaultWs.toPath()))) {
            return@withContext FullMigrationResult(false, "目标默认工作区路径不是普通目录或为符号链接，已拒绝恢复")
        }
        val nonEmpty = nonEmptyTablesForMigration(targetDb)
        if (nonEmpty.isNotEmpty()) {
            return@withContext FullMigrationResult(
                false,
                "完整迁移只允许恢复到全新空环境（仅允许系统默认空工作区初始行）；检测到目标库非空表：" +
                    nonEmpty.joinToString { (t, n) -> "$t（$n 行）" } + "，已拒绝混入历史数据且目标未改动",
            )
        }
        if (!canonFilesDir.isDirectory && !canonFilesDir.mkdirs() && !canonFilesDir.isDirectory) {
            return@withContext FullMigrationResult(false, "无法创建目标 filesDir 目录，未开始恢复")
        }

        // Read bundle metadata BEFORE moving any directory so the PREPARED marker is self-contained on disk.
        val wsShas = runCatching {
            ZipFile(file).use { zip ->
                val root = Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, MANIFEST)).jsonObject
                val arr = root["workspaceFiles"]?.jsonArray ?: JsonArray(emptyList())
                val map = LinkedHashMap<String, String>()
                for (el in arr) {
                    val o = el as? JsonObject ?: continue
                    val p = (o["path"] as? JsonPrimitive)?.content
                    val sh = (o["sha256"] as? JsonPrimitive)?.content
                    if (p != null && sh != null) map[p] = sh
                }
                map
            }
        }.getOrDefault(emptyMap())
        val expectedPks = readExpectedPrimaryKeysFromBundle(file)

        val hadDefaultWs = defaultWs.exists()
        val hadEmptyWs = hadDefaultWs && defaultWs.listFiles().isNullOrEmpty()
        val plannedBkName = "workspace-pre-migration-backup-${UUID.randomUUID().toString().take(8)}"
        val plannedBkForMarker = if (hadDefaultWs && !hadEmptyWs) plannedBkName else null
        val migrationId = UUID.randomUUID().toString()
        val dbCommittedFlag = java.util.concurrent.atomic.AtomicBoolean(false)

        // N59: Persist PREPARED marker BEFORE moving/deleting original workspace (closes move-then-marker crash window).
        try {
            writePendingMarker(
                markerFile, plannedBkForMarker, hadEmptyWs, wsShas, dbCommitted = false,
                phase = "PREPARED", migrationId = migrationId, expectedPks = expectedPks,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            runCatching { File(canonFilesDir, "${PENDING_WS_MARKER}.tmp").delete() }
            return@withContext FullMigrationResult(
                false,
                "无法写入迁移预检标记（${e.message ?: "I/O 错误"}），已取消恢复；原默认工作区与数据库均未改动。",
            )
        }

        var backupWs: File? = null
        var workspaceMoveCompleted = false
        try {
            afterPreparedMarkerHookForTest?.invoke()
            if (defaultWs.exists()) {
                if (hadEmptyWs) {
                    if (!defaultWs.delete()) throw IOException("无法清理空的目标默认工作区目录")
                } else {
                    val bk = File(canonFilesDir, plannedBkName)
                    if (!defaultWs.renameTo(bk)) throw IOException("无法将现有默认工作区安全移至备份目录（未覆盖任何现有文件）")
                    backupWs = bk
                }
            }
            workspaceMoveCompleted = true
            writePendingMarker(
                markerFile, backupWs?.name, hadEmptyWs, wsShas, dbCommitted = false,
                phase = "WORKSPACE_MOVED", migrationId = migrationId, expectedPks = expectedPks,
            )
            afterWorkspaceMovedHookForTest?.invoke()

            val r = restoreFullMigration(
                file, targetDb, defaultWs, settingsStore, applyPreferences,
                targetExternalFilesDir = canonFilesDir,
                onDatabaseCommitted = {
                    dbCommittedFlag.set(true)
                    writePendingMarker(
                        markerFile, backupWs?.name, hadEmptyWs, wsShas, dbCommitted = true,
                        phase = "DATABASE_COMMITTED", migrationId = migrationId, expectedPks = expectedPks,
                    )
                },
            )
            if (!r.databaseAndWorkspaceRestored) {
                val p = settleAfterOuterFailure(defaultWs, backupWs, hadEmptyWs, wsShas, markerFile, dbCommittedFlag.get(), targetDb, expectedPks, workspaceMoveCompleted)
                return@withContext when (p) {
                    DbCommitProbe.COMMITTED -> r.copy(
                        databaseAndWorkspaceRestored = true,
                        reason = r.reason + "（已核实数据库事务实际已提交，工作区与文件均已保留，未执行回滚）",
                        previousWorkspaceBackupPath = backupWs?.takeIf { it.exists() }?.absolutePath,
                    )
                    DbCommitProbe.UNKNOWN -> r.copy(
                        reason = r.reason + "（警告：数据库读取状态暂时未知，已原样保留现场、迁移标记与备份目录，未执行回滚或删除）",
                        previousWorkspaceBackupPath = backupWs?.takeIf { it.exists() }?.absolutePath,
                    )
                    DbCommitProbe.NOT_COMMITTED -> if (markerFile.exists()) {
                        r.copy(
                            reason = r.reason + "（工作区回滚未完全完成，已保留原工作区备份目录与迁移标记供重启自动重试）",
                            previousWorkspaceBackupPath = backupWs?.takeIf { it.exists() }?.absolutePath,
                        )
                    } else r
                }
            }
            defaultWs.mkdirs()
            val bkPath = backupWs?.absolutePath
            val wsToolOk = runCatching {
                com.example.dalyoko.harness.WorkspaceFiles.openAppWorkspace(canonFilesDir).root == defaultWs.canonicalFile
            }.getOrDefault(false)
            markerFile.delete()
            if (!wsToolOk) {
                return@withContext r.copy(
                    reason = r.reason + "（警告：默认工作区路径校验未通过，请检查 filesDir/workspace）",
                    previousWorkspaceBackupPath = bkPath,
                )
            }
            val extra = "已激活为默认工作区（filesDir/workspace），Agent 文件工具、文件管理页与后续完整迁移导出均直接使用该目录。" +
                (if (bkPath != null) "原目标设备非空默认工作区已完整保留在备份目录（未混入新工作区）：$bkPath" else "")
            return@withContext r.copy(reason = r.reason + extra, previousWorkspaceBackupPath = bkPath)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { settleAfterOuterFailure(defaultWs, backupWs, hadEmptyWs, wsShas, markerFile, dbCommittedFlag.get(), targetDb, expectedPks, workspaceMoveCompleted) }
            throw ce
        } catch (e: Exception) {
            withContext(NonCancellable) { settleAfterOuterFailure(defaultWs, backupWs, hadEmptyWs, wsShas, markerFile, dbCommittedFlag.get(), targetDb, expectedPks, workspaceMoveCompleted) }
            throw e
        }
    }

    private suspend fun settleAfterOuterFailure(
        defaultWs: File,
        backupWs: File?,
        hadEmptyWs: Boolean,
        wsShas: Map<String, String>,
        markerFile: File,
        committedFlag: Boolean,
        targetDb: AppDatabase,
        expectedPks: Map<String, List<String>>,
        workspaceMoveCompleted: Boolean = true,
    ): DbCommitProbe = withContext(NonCancellable + Dispatchers.IO) {
        val probe = if (committedFlag) DbCommitProbe.COMMITTED else probeMigrationCommitState(targetDb, expectedPks)
        when (probe) {
            DbCommitProbe.COMMITTED -> {
                defaultWs.mkdirs()
                markerFile.delete()
            }
            DbCommitProbe.UNKNOWN -> Unit
            DbCommitProbe.NOT_COMMITTED -> {
                if (!workspaceMoveCompleted) {
                    // N71: failure before workspace move must never delete original files that share bundle hashes.
                    if (hadEmptyWs && !defaultWs.exists()) defaultWs.mkdirs()
                    if (!hadEmptyWs || defaultWs.isDirectory) markerFile.delete()
                } else {
                    val okRb = restoreOldDefaultWorkspaceAfterRollback(defaultWs, backupWs, hadEmptyWs, wsShas)
                    if (okRb) markerFile.delete()
                }
            }
        }
        probe
    }

    private fun writePendingMarker(
        markerFile: File,
        backupName: String?,
        hadEmptyWs: Boolean,
        wsShas: Map<String, String>,
        dbCommitted: Boolean,
        phase: String = "PREPARED",
        migrationId: String? = null,
        expectedPks: Map<String, List<String>> = emptyMap(),
    ) {
        beforePendingMarkerWriteHookForTest?.invoke(dbCommitted)
        val obj = buildJsonObject {
            put("backupName", backupName?.let { JsonPrimitive(it) } ?: JsonNull)
            put("hadEmptyWs", JsonPrimitive(hadEmptyWs))
            put("dbCommitted", JsonPrimitive(dbCommitted))
            put("phase", JsonPrimitive(phase))
            if (migrationId != null) put("migrationId", JsonPrimitive(migrationId))
            put("wsShas", buildJsonObject { for ((k, v) in wsShas) put(k, JsonPrimitive(v)) })
            put(
                "expectedPks",
                buildJsonObject {
                    for ((t, ids) in expectedPks) put(t, JsonArray(ids.map { JsonPrimitive(it) }))
                },
            )
        }
        val tmp = File(markerFile.parentFile, "${markerFile.name}.tmp")
        markerFile.parentFile?.let { if (!it.isDirectory && !it.mkdirs() && !it.isDirectory) throw IOException("无法创建迁移标记父目录") }
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(markerFile)) {
            markerFile.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    /** Non-suspending file-only rollback. Returns true ONLY when the default workspace state is safely settled so caller may delete marker. */
    private fun restoreOldDefaultWorkspaceAfterRollback(defaultWs: File, backupWs: File?, hadEmptyWs: Boolean, wsShas: Map<String, String> = emptyMap()): Boolean {
        if (defaultWs.isDirectory) {
            val rootCanon = runCatching { defaultWs.canonicalFile }.getOrNull()
            if (rootCanon != null && wsShas.isNotEmpty()) {
                for ((rel, expectedSha) in wsShas) {
                    val f = File(defaultWs, rel).canonicalFile
                    if (f.path.startsWith(rootCanon.path + File.separator) && f.isFile && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                        val sha = runCatching { WorkspaceBackupEngine.sha256File(f) }.getOrNull()
                        if (sha != null && sha == expectedSha) f.delete()
                    }
                }
                defaultWs.walkBottomUp().filter { it.isDirectory && !it.isSymbolicLinkPath() && it.absolutePath != defaultWs.absolutePath }.forEach { d ->
                    if (d.listFiles().isNullOrEmpty()) d.delete()
                }
            }
        }
        val bk = backupWs
        if (bk != null && bk.isDirectory) {
            if (defaultWs.isDirectory && defaultWs.listFiles().isNullOrEmpty()) defaultWs.delete()
            if (!defaultWs.exists()) {
                val ok = (renameWorkspaceForRecoveryForTest ?: { a: File, b: File -> a.renameTo(b) })(bk, defaultWs)
                return ok && defaultWs.isDirectory
            }
            // defaultWs still non-empty with external files: keep backup and marker for retry rather than destroying data
            return false
        }
        if (hadEmptyWs && !defaultWs.exists()) {
            defaultWs.mkdirs()
        } else if (!hadEmptyWs && defaultWs.isDirectory && defaultWs.listFiles().isNullOrEmpty()) {
            defaultWs.delete()
        }
        return true
    }

    private fun File.isSymbolicLinkPath(): Boolean = java.nio.file.Files.isSymbolicLink(toPath())

    internal fun hasCommittedRowsBeyondDefaultWorkspace(db: AppDatabase): Boolean =
        runCatching { nonEmptyTablesForMigration(db).isNotEmpty() }.getOrDefault(false)

    private fun readExpectedPrimaryKeysFromBundle(file: File): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        runCatching {
            ZipFile(file).use { zip ->
                for (t in listOf("conversations", "messages", "attachments")) {
                    val entry = zip.getEntry(TABLES_PREFIX + "$t.json") ?: continue
                    val arr = runCatching {
                        Json.parseToJsonElement(WorkspaceBackupEngine.readZipEntryString(zip, entry.name, MAX_JSON_ENTRY)).jsonArray
                    }.getOrNull() ?: continue
                    val ids = arr.mapNotNull { (it as? JsonObject)?.get("id")?.let { el -> (el as? JsonPrimitive)?.contentOrNull } }
                        .filter { it.isNotBlank() }.take(20)
                    if (ids.isNotEmpty()) out[t] = ids
                }
            }
        }
        return out
    }

    private fun parseExpectedPksFromMarker(obj: JsonObject): Map<String, List<String>> {
        val so = obj["expectedPks"] as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, List<String>>()
        for ((k, v) in so) {
            val arr = v as? JsonArray ?: continue
            out[k] = arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.take(50)
        }
        return out
    }

    internal fun probeMigrationCommitState(db: AppDatabase, expectedPks: Map<String, List<String>>): DbCommitProbe {
        return try {
            val safeTables = expectedPks.filterKeys { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) }
                .mapValues { (_, ids) -> ids.filter { it.isNotBlank() }.distinct() }
                .filterValues { it.isNotEmpty() }
            if (safeTables.isNotEmpty()) {
                var found = 0
                var expected = 0
                for ((t, ids) in safeTables) {
                    expected += ids.size
                    for (chunk in ids.chunked(200)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        db.openHelper.writableDatabase.query(
                            "SELECT COUNT(*) FROM \"$t\" WHERE id IN ($placeholders)", chunk.toTypedArray(),
                        ).use { c -> if (c.moveToFirst()) found += c.getInt(0) }
                    }
                }
                when {
                    expected > 0 && found == expected -> DbCommitProbe.COMMITTED
                    found == 0 -> DbCommitProbe.NOT_COMMITTED
                    else -> DbCommitProbe.UNKNOWN
                }
            } else {
                if (nonEmptyTablesForMigration(db).isNotEmpty()) DbCommitProbe.COMMITTED else DbCommitProbe.NOT_COMMITTED
            }
        } catch (_: Exception) {
            DbCommitProbe.UNKNOWN
        }
    }

    internal fun recoverInterruptedDefaultWorkspaceIfNeeded(filesDir: File, isDatabaseCommitted: () -> Boolean): Boolean {
        return recoverInterruptedInternal(filesDir) {
            try {
                if (isDatabaseCommitted()) DbCommitProbe.COMMITTED else DbCommitProbe.NOT_COMMITTED
            } catch (_: Exception) {
                DbCommitProbe.UNKNOWN
            }
        }
    }

    internal fun recoverInterruptedDefaultWorkspaceWithProbe(
        filesDir: File,
        probeWithExpectedPks: (Map<String, List<String>>) -> DbCommitProbe,
    ): Boolean = recoverInterruptedInternal(filesDir) { obj ->
        try {
            probeWithExpectedPks(parseExpectedPksFromMarker(obj))
        } catch (_: Exception) {
            DbCommitProbe.UNKNOWN
        }
    }

    private fun recoverInterruptedInternal(filesDir: File, probeFn: (JsonObject) -> DbCommitProbe): Boolean {
        val canonFilesDir = filesDir.canonicalFile
        val markerFile = File(canonFilesDir, PENDING_WS_MARKER)
        if (!markerFile.isFile) return false
        val obj = try {
            Json.parseToJsonElement(markerFile.readText(Charsets.UTF_8)).jsonObject
        } catch (_: Exception) {
            // MIG-04: corrupt marker is forensic evidence — never delete it or auto-clean workspace.
            return false
        }
        val markerDbCommitted = (obj["dbCommitted"] as? JsonPrimitive)?.let { runCatching { it.booleanOrNull }.getOrNull() } ?: false
        val probe = if (markerDbCommitted) DbCommitProbe.COMMITTED else probeFn(obj)
        val defaultWs = File(canonFilesDir, "workspace")
        when (probe) {
            DbCommitProbe.COMMITTED -> {
                defaultWs.mkdirs()
                markerFile.delete()
                return true
            }
            DbCommitProbe.UNKNOWN -> return false
            DbCommitProbe.NOT_COMMITTED -> Unit
        }
        val backupName = (obj["backupName"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        val hadEmptyWs = (obj["hadEmptyWs"] as? JsonPrimitive)?.let { runCatching { it.booleanOrNull }.getOrDefault(false) } ?: false
        val backupWs = backupName?.takeIf { it.startsWith("workspace-pre-migration-backup-") && !it.contains('/') && !it.contains('\\') }?.let { File(canonFilesDir, it) }
        val wsShas = (obj["wsShas"] as? JsonObject)?.let { so ->
            val m = HashMap<String, String>()
            for ((k, v) in so) {
                val p = (v as? JsonPrimitive)?.content
                if (p != null) m[k] = p
            }
            m
        } ?: emptyMap()
        val phase = (obj["phase"] as? JsonPrimitive)?.let { runCatching { it.contentOrNull }.getOrNull() }.orEmpty()
        val bkExists = backupWs != null && backupWs.isDirectory
        if (phase == "PREPARED" && !bkExists) {
            // N71: marker was still PREPARED and no backup dir exists -> renameTo never took effect.
            // Original workspace (even files identical to bundle paths/hashes) must be preserved verbatim.
            if (hadEmptyWs && !defaultWs.exists()) defaultWs.mkdirs()
            val ok = !hadEmptyWs || defaultWs.isDirectory
            if (ok) markerFile.delete()
            return ok
        }
        // PREPARED-but-not-moved awareness for legacy markers without phase: no bundle file extracted -> untouched.
        if (!bkExists && defaultWs.exists()) {
            val hasAnyBundleFile = wsShas.keys.any { rel -> File(defaultWs, rel).isFile }
            if (!hasAnyBundleFile) {
                markerFile.delete()
                return true
            }
        }
        if (!bkExists && !hadEmptyWs) {
            // Original non-empty workspace has no surviving backup directory: never delete files matching
            // bundle hashes or remove defaultWs, because there is no backup source to restore from.
            markerFile.delete()
            return true
        }
        val okRb = restoreOldDefaultWorkspaceAfterRollback(defaultWs, backupWs, hadEmptyWs, wsShas)
        if (okRb) markerFile.delete()
        return okRb
    }

    private fun sha256Text(s: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun safeFallbackFileName(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw) {
            if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') sb.append(ch) else sb.append('_')
        }
        val t = sb.toString().trim('.').takeLast(80)
        return if (t.isBlank()) "file.bin" else t
    }

    private fun plannedExternalRelativePath(canon: File, usedRels: MutableSet<String>): String {
        val norm = canon.path.replace('\\', '/')
        val segs = norm.split('/')
        var rootIdx = -1
        for (i in segs.indices) {
            if (segs[i] in EXTERNAL_ALLOWED_ROOTS) rootIdx = i
        }
        if (rootIdx >= 0 && rootIdx + 1 < segs.size) {
            val rel = segs.subList(rootIdx, segs.size).joinToString("/")
            if (rel.contains('/') && WorkspaceBackupEngine.isSafeRelativePath(rel) && usedRels.add(rel)) return rel
        }
        val digest = sha256Text(canon.path).take(16)
        val base = safeFallbackFileName(canon.name)
        var candidate = "restored-attachments/mig-$digest-$base"
        var n = 2
        while (!usedRels.add(candidate)) {
            candidate = "restored-attachments/mig-$digest-${n}_$base"
            n++
        }
        return candidate
    }

    private fun extractLocalPathsFromJsonArray(raw: String?, into: MutableSet<String>) {
        if (raw.isNullOrBlank()) return
        val arr = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
        for (el in arr) {
            val o = el as? JsonObject ?: continue
            val prim = o["localPath"] as? JsonPrimitive ?: continue
            if (prim.isString && prim.content.isNotBlank() && prim.content != "null") into.add(prim.content)
        }
    }

    private fun scanRowLocalPaths(
        table: String,
        row: JsonObject,
        allOut: MutableSet<String>,
        activeOut: MutableSet<String>,
        names: MutableMap<String, String>,
    ) {
        fun str(key: String): String? = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun scanArr(raw: String?, isActive: Boolean) {
            if (raw.isNullOrBlank()) return
            val arr = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val prim = o["localPath"] as? JsonPrimitive ?: continue
                if (prim.isString && prim.content.isNotBlank() && prim.content != "null") {
                    val p = prim.content
                    allOut.add(p)
                    if (isActive) activeOut.add(p)
                    val fn = (o["fileName"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
                    if (fn != null) names.putIfAbsent(p, fn)
                }
            }
        }
        when (table) {
            "attachments" -> {
                val p = str("localPath")
                if (!p.isNullOrBlank() && p != "null") {
                    allOut.add(p)
                    activeOut.add(p)
                    val fn = str("fileName")
                    if (!fn.isNullOrBlank()) names.putIfAbsent(p, fn)
                }
            }
            "send_snapshots" -> {
                val status = str("status").orEmpty()
                val isActive = status != "CONSUMED" && status != "CANCELLED"
                scanArr(str("attachmentManifestJson"), isActive)
            }
            "scheduled_tasks" -> scanArr(str("attachmentRefsJson"), true)
            "persistent_drafts" -> scanArr(str("stagedJson"), true)
        }
    }

    private fun migrationMissingNoteForResult(parsed: ParsedBundle): String {
        if (parsed.legacyFormatWarning != null) {
            val names = if (parsed.missingExternalNames.isNotEmpty()) "（如 ${parsed.missingExternalNames.take(5).joinToString("、")}）" else ""
            return " 警告：${parsed.legacyFormatWarning}$names"
        }
        return if (parsed.externalMissingCount > 0L) {
            val names = if (parsed.missingExternalNames.isNotEmpty()) "（如 ${parsed.missingExternalNames.take(3).joinToString("、")}）" else ""
            "注意：有 ${parsed.externalMissingCount} 处有效附件原文件缺失未能打包$names，相关记录保留但原文件在新环境缺失，请保留原设备数据。"
        } else ""
    }

    private fun remapJsonArrayLocalPaths(raw: String, pathMap: Map<String, String>): String {
        if (pathMap.isEmpty() || raw.isBlank()) return raw
        val arr = runCatching { Json.parseToJsonElement(raw).jsonArray }.getOrNull() ?: return raw
        var changed = false
        val mappedArr = JsonArray(arr.map { el ->
            if (el is JsonObject) {
                val prim = el["localPath"] as? JsonPrimitive
                val lp = prim?.takeIf { it.isString }?.content
                val mapped = lp?.let { pathMap[it] }
                if (mapped != null && mapped != lp) {
                    changed = true
                    buildJsonObject {
                        for ((k, v) in el) put(k, if (k == "localPath") JsonPrimitive(mapped) else v)
                    }
                } else el
            } else el
        })
        return if (changed) mappedArr.toString() else raw
    }

    private fun remapJsonTextColumn(el: JsonElement, col: String, pathMap: Map<String, String>): JsonElement {
        val o = el as? JsonObject ?: return el
        val prim = o[col] as? JsonPrimitive ?: return el
        if (!prim.isString) return el
        val raw = prim.content
        val nr = remapJsonArrayLocalPaths(raw, pathMap)
        if (nr == raw) return o
        return buildJsonObject {
            for ((k, v) in o) put(k, if (k == col) JsonPrimitive(nr) else v)
        }
    }

    private fun remapTableRowsForExternalFiles(t: String, arr: JsonArray, pathMap: Map<String, String>): JsonArray {
        if (pathMap.isEmpty()) return arr
        return when (t) {
            "attachments" -> JsonArray(arr.map { el ->
                val o = el as? JsonObject ?: return@map el
                val prim = o["localPath"] as? JsonPrimitive ?: return@map el
                if (!prim.isString) return@map el
                val mapped = pathMap[prim.content]
                if (mapped != null && mapped != prim.content) {
                    buildJsonObject {
                        for ((k, v) in o) put(k, if (k == "localPath") JsonPrimitive(mapped) else v)
                    }
                } else o
            })
            "send_snapshots" -> JsonArray(arr.map { remapJsonTextColumn(it, "attachmentManifestJson", pathMap) })
            "scheduled_tasks" -> JsonArray(arr.map { remapJsonTextColumn(it, "attachmentRefsJson", pathMap) })
            "persistent_drafts" -> JsonArray(arr.map { remapJsonTextColumn(it, "stagedJson", pathMap) })
            else -> arr
        }
    }
}

