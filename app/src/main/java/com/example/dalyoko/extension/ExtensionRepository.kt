package com.example.dalyoko.extension

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

internal val Context.extensionDataStore by preferencesDataStore(name = "dalyoko_extensions")

interface ExtensionStateStore {
    val updates: Flow<Map<String, String>>
    suspend fun readAll(): Map<String, String>
    suspend fun put(key: String, value: String)
    suspend fun remove(key: String)
}

class DataStoreExtensionStateStore(private val dataStore: DataStore<Preferences>) : ExtensionStateStore {
    private val keyPrefix = "ext_state_v1_"

    private fun extract(prefs: Preferences): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in prefs.asMap()) {
            if (k.name.startsWith(keyPrefix) && v is String) out[k.name.removePrefix(keyPrefix)] = v
        }
        return out
    }

    override val updates: Flow<Map<String, String>> = dataStore.data.map { prefs -> extract(prefs) }

    override suspend fun readAll(): Map<String, String> = extract(dataStore.data.first())

    override suspend fun put(key: String, value: String) {
        dataStore.edit { prefs -> prefs[stringPreferencesKey(keyPrefix + key)] = value }
    }

    override suspend fun remove(key: String) {
        dataStore.edit { prefs -> prefs.remove(stringPreferencesKey(keyPrefix + key)) }
    }
}

data class ExtensionScope(val environment: String, val workspaceKey: String) {
    init {
        require(environment.isNotBlank() && workspaceKey.isNotBlank()) { "扩展作用域环境和工作区标识不能为空" }
    }

    companion object {
        fun of(demo: Boolean, workspaceKey: String): ExtensionScope =
            ExtensionScope(if (demo) "demo" else "real", workspaceKey)
    }
}

enum class ExtensionStatus(val label: String) {
    NOT_ADDED("未添加"),
    ADDED_DISABLED("已添加未启用"),
    ENABLED("已启用"),
    NEEDS_REVIEW("需复核"),
    HOST_UNSUPPORTED("宿主不支持"),
}

data class StoredExtensionState(
    val addedVersion: String,
    val confirmedBodySha256: String,
    val confirmedMinHostApi: Int,
    val enabledIntent: Boolean,
) {
    fun encode(): String = "$addedVersion|$confirmedBodySha256|$confirmedMinHostApi|${if (enabledIntent) "1" else "0"}"

    companion object {
        fun decode(raw: String?): StoredExtensionState? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split("|")
            if (parts.size != 4) return null
            val mh = parts[2].toIntOrNull() ?: return null
            val flag = parts[3]
            if (flag != "1" && flag != "0") return null
            return StoredExtensionState(parts[0], parts[1], mh, flag == "1")
        }
    }
}

data class ExtensionStateSnapshot(
    val item: ExtensionItem,
    val status: ExtensionStatus,
    val hostSupported: Boolean,
    val enabledIntent: Boolean,
    val enabledEffective: Boolean,
    val needsReview: Boolean,
    val reason: String?,
) {
    val isAdded: Boolean get() = status != ExtensionStatus.NOT_ADDED
}

class ExtensionRepository(
    private val store: ExtensionStateStore,
    initialCatalogItems: List<ExtensionItem>? = null,
    catalogLoader: (() -> List<ExtensionItem>)? = null,
    private val hostApi: Int = EXTENSION_HOST_API,
    private val builtInCommandNames: Set<String> = DEFAULT_BUILTIN_SLASH_COMMANDS,
    private val userSkillNamesProvider: suspend (scope: ExtensionScope) -> Set<String> = { emptySet() },
) {
    private val stateMutex = Mutex()
    val items: List<ExtensionItem>
    val catalogError: String?

    init {
        var loaded: List<ExtensionItem> = emptyList()
        var err: String? = null
        try {
            loaded = initialCatalogItems ?: catalogLoader?.invoke() ?: emptyList()
        } catch (e: Exception) {
            err = e.message?.take(300) ?: "目录读取失败"
            loaded = emptyList()
        }
        items = loaded
        catalogError = err
    }

    private fun storageKey(scope: ExtensionScope, id: String): String =
        sha256HexUtf8("${scope.environment}\n${scope.workspaceKey}") + "|" + id

    private fun deriveSnapshot(
        item: ExtensionItem,
        stored: StoredExtensionState?,
        rawCorrupt: Boolean,
    ): ExtensionStateSnapshot {
        val hostSupported = item.minHostApi <= hostApi
        if (stored == null && !rawCorrupt) {
            return ExtensionStateSnapshot(item, ExtensionStatus.NOT_ADDED, hostSupported, false, false, false, null)
        }
        if (rawCorrupt || stored == null) {
            return ExtensionStateSnapshot(
                item, ExtensionStatus.NEEDS_REVIEW, hostSupported, false, false, true,
                "本地扩展状态记录异常，请移除后重新添加（当前已禁止运行）",
            )
        }
        val s = stored
        if (!hostSupported) {
            return ExtensionStateSnapshot(
                item, ExtensionStatus.HOST_UNSUPPORTED, hostSupported = false,
                enabledIntent = s.enabledIntent, enabledEffective = false, needsReview = false,
                reason = "宿主扩展接口版本不足：模板需要 minHostApi=${item.minHostApi}，当前宿主支持到 $hostApi。可查看原因或移除。",
            )
        }
        val changed = s.addedVersion != item.version ||
            s.confirmedBodySha256 != item.bodySha256 ||
            s.confirmedMinHostApi != item.minHostApi
        if (changed) {
            return ExtensionStateSnapshot(
                item, ExtensionStatus.NEEDS_REVIEW, hostSupported = true,
                enabledIntent = s.enabledIntent, enabledEffective = false, needsReview = true,
                reason = "扩展版本、正文摘要或兼容要求已变化（已添加版本 ${s.addedVersion}，当前 ${item.version}），需复核正文后才能运行",
            )
        }
        return if (s.enabledIntent) {
            ExtensionStateSnapshot(item, ExtensionStatus.ENABLED, true, true, true, false, null)
        } else {
            ExtensionStateSnapshot(item, ExtensionStatus.ADDED_DISABLED, true, false, false, false, null)
        }
    }

    private fun buildSnapshots(
        scope: ExtensionScope,
        entries: Map<String, String>,
    ): Map<String, ExtensionStateSnapshot> {
        val base = LinkedHashMap<String, ExtensionStateSnapshot>()
        for (item in items) {
            val raw = entries[storageKey(scope, item.id)]
            val stored = StoredExtensionState.decode(raw)
            base[item.id] = deriveSnapshot(item, stored, raw != null && stored == null)
        }
        return base
    }

    private suspend fun conflictReason(
        item: ExtensionItem,
        scope: ExtensionScope,
        entries: Map<String, String>,
        userSkillNames: Set<String>,
    ): String? {
        val cmdLow = item.command.lowercase()
        if (builtInCommandNames.any { it.lowercase() == cmdLow }) {
            return "命令 /${item.command} 与内置斜杠命令重名（不区分大小写），已保留原有内置命令"
        }
        if (userSkillNames.any { it.lowercase() == cmdLow }) {
            return "命令 /${item.command} 与工作区现有用户技能重名（不区分大小写），已保留用户技能。请先在工作区「skills」目录中重命名该技能后再启用"
        }
        for (other in items) {
            if (other.id == item.id || !other.command.equals(item.command, ignoreCase = true)) continue
            val otherStored = StoredExtensionState.decode(entries[storageKey(scope, other.id)])
            val otherSnap = deriveSnapshot(other, otherStored, entries.containsKey(storageKey(scope, other.id)) && otherStored == null)
            if (otherSnap.enabledEffective) {
                return "命令 /${item.command} 与已添加扩展「${other.title}」（${other.id}）重名（不区分大小写），已保留先启用的命令，未覆盖"
            }
        }
        return null
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeStates(scopeFlow: Flow<ExtensionScope>): Flow<Map<String, ExtensionStateSnapshot>> =
        scopeFlow.distinctUntilChanged().flatMapLatest { scope ->
            store.updates.map { entries -> buildSnapshots(scope, entries) }
        }.distinctUntilChanged()

    suspend fun snapshotFor(scope: ExtensionScope): Map<String, ExtensionStateSnapshot> =
        buildSnapshots(scope, store.readAll())

    suspend fun stateOf(id: String, scope: ExtensionScope): ExtensionStateSnapshot? =
        snapshotFor(scope)[id]

    /** Returns null on success, or a Chinese reason string on failure (no state mutated on failure). */
    suspend fun add(id: String, scope: ExtensionScope): String? {
        val item = items.firstOrNull { it.id == id } ?: return "扩展不存在或目录不可用"
        val entries = store.readAll()
        val key = storageKey(scope, id)
        if (entries.containsKey(key) && StoredExtensionState.decode(entries[key]) != null) {
            return null
        }
        store.put(key, StoredExtensionState(item.version, item.bodySha256, item.minHostApi, enabledIntent = false).encode())
        return null
    }

    suspend fun enable(id: String, scope: ExtensionScope): String? {
        val item = items.firstOrNull { it.id == id } ?: return "扩展不存在或目录不可用"
        return stateMutex.withLock {
            val entries = store.readAll()
            val raw = entries[storageKey(scope, item.id)]
            val stored = StoredExtensionState.decode(raw)
            val snap = deriveSnapshot(item, stored, raw != null && stored == null)
            if (!snap.isAdded) return@withLock "请先添加该扩展，再选择是否启用"
            if (!snap.hostSupported) return@withLock (snap.reason ?: "宿主不支持该扩展版本")
            if (snap.needsReview) return@withLock (snap.reason ?: "扩展需复核后才能启用")
            if (snap.enabledEffective) return@withLock null
            val userSkills = try {
                userSkillNamesProvider(scope)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return@withLock "工作区用户技能列表读取失败（${e.message?.take(80) ?: "读取异常"}），为防止命令冲突已暂不启用，请稍后重试"
            }
            val conflict = conflictReason(item, scope, entries, userSkills)
            if (conflict != null) return@withLock conflict
            store.put(
                storageKey(scope, item.id),
                stored!!.copy(enabledIntent = true).encode(),
            )
            null
        }
    }

    suspend fun disable(id: String, scope: ExtensionScope): String? {
        val item = items.firstOrNull { it.id == id } ?: return "扩展不存在"
        return stateMutex.withLock {
            val entries = store.readAll()
            val key = storageKey(scope, item.id)
            val stored = StoredExtensionState.decode(entries[key]) ?: return@withLock "该扩展尚未添加"
            store.put(key, stored.copy(enabledIntent = false).encode())
            null
        }
    }

    suspend fun acknowledgeReview(id: String, scope: ExtensionScope): String? {
        val item = items.firstOrNull { it.id == id } ?: return "扩展不存在"
        val entries = store.readAll()
        val key = storageKey(scope, item.id)
        val stored = StoredExtensionState.decode(entries[key]) ?: return "请先添加该扩展"
        store.put(key, StoredExtensionState(item.version, item.bodySha256, item.minHostApi, stored.enabledIntent).encode())
        return null
    }

    suspend fun reviewAndEnable(id: String, scope: ExtensionScope): String? {
        val ackErr = acknowledgeReview(id, scope)
        if (ackErr != null) return ackErr
        return enable(id, scope)
    }

    suspend fun remove(id: String, scope: ExtensionScope): String? {
        store.remove(storageKey(scope, id))
        return null
    }

    /** Live authoritative list of extensions currently enabled and usable in this scope (no conflicts). */
    suspend fun enabledItems(scope: ExtensionScope): List<ExtensionItem> {
        val entries = store.readAll()
        val userSkills = try {
            userSkillNamesProvider(scope)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<ExtensionItem>()
        val usedCommands = HashSet<String>()
        for (item in items) {
            val raw = entries[storageKey(scope, item.id)]
            val snap = deriveSnapshot(item, StoredExtensionState.decode(raw), raw != null && StoredExtensionState.decode(raw) == null)
            if (!snap.enabledEffective) continue
            val cmdLow = item.command.lowercase()
            if (cmdLow in usedCommands) continue
            if (conflictReason(item, scope, entries, userSkills) != null) continue
            usedCommands.add(cmdLow)
            out.add(item)
        }
        return out
    }

    companion object {
        val DEFAULT_BUILTIN_SLASH_COMMANDS: Set<String> = setOf(
            "compact", "plan", "permission", "todo", "branch", "compare", "export", "demo", "clear", "help",
        )
    }
}
