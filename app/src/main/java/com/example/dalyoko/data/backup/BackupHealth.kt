package com.example.dalyoko.data.backup

import android.content.Context
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StoredBackupHealth(
    val lastSuccessAtMs: Long,
    val messageCount: Long,
    val attachmentCount: Long,
    val conversationCount: Int,
    val integrityVerifiedAtDestination: Boolean,
    val encrypted: Boolean,
)

data class BackupHealthState(
    val stored: StoredBackupHealth?,
    val currentMessageCount: Long,
    val currentAttachmentCount: Long,
    val workspaceFileCount: Int,
    val nowMs: Long,
)

data class BackupHealthSummary(
    val lastBackupLabel: String,
    val newItemsLabel: String,
    val integrityLabel: String,
    val workspaceLabel: String,
    val advice: String,
    val daysSinceLast: Long?,
    val newMessagesSince: Long,
    val newAttachmentsSince: Long,
    val fullText: String,
)

private const val DAY_MS = 86_400_000L

fun summarizeBackupHealth(state: BackupHealthState): BackupHealthSummary {
    val stored = state.stored
    val workspaceLabel = "未纳入备份的工作区文件：${state.workspaceFileCount} 个（完整工作台文件不在聊天记录备份范围内）"
    if (stored == null || stored.lastSuccessAtMs <= 0L) {
        val last = "上次成功备份：从未备份"
        val items = "上次备份后新增：尚无对比基准（当前共 ${state.currentMessageCount} 条消息、${state.currentAttachmentCount} 个附件记录）"
        val integ = "上次备份完整性：尚未验证"
        val advice = "当前建议：尽快创建一份新的聊天备份，导出完成后会自动检查文件完整性。"
        return BackupHealthSummary(last, items, integ, workspaceLabel, advice, null, state.currentMessageCount.coerceAtLeast(0L), state.currentAttachmentCount.coerceAtLeast(0L), listOf(last, items, integ, workspaceLabel, advice).joinToString("\n"))
    }

    val diffMs = (state.nowMs - stored.lastSuccessAtMs).coerceAtLeast(0L)
    val days = diffMs / DAY_MS
    val lastLabel = if (days == 0L) "上次成功备份：今天（${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(stored.lastSuccessAtMs))}）" else "上次成功备份：${days} 天前"
    val newMsg = (state.currentMessageCount - stored.messageCount).coerceAtLeast(0L)
    val newAtt = (state.currentAttachmentCount - stored.attachmentCount).coerceAtLeast(0L)
    val items = "上次备份后新增：${newMsg} 条消息、${newAtt} 个附件（已打包计数 ${stored.attachmentCount} 个）"
    val integ = if (stored.integrityVerifiedAtDestination) "上次备份完整性：已验证（目标位置回读 SHA-256 一致）" else "上次备份完整性：未经目标位置回读确认"
    val advice = when {
        !stored.integrityVerifiedAtDestination -> "当前建议：上次备份尚未完成目标位置完整性确认，请重新备份并核验。"
        days >= 7 || newMsg >= 100 -> "当前建议：距离上次备份已较久或新增内容较多，建议现在创建新的聊天备份。"
        else -> "当前建议：近期已有经校验的备份，可按重要节点定期创建新的聊天备份。"
    }
    return BackupHealthSummary(lastLabel, items, integ, workspaceLabel, advice, days, newMsg, newAtt, listOf(lastLabel, items, integ, workspaceLabel, advice).joinToString("\n"))
}

class BackupHealthStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("dalyoko_backup_health_v1", Context.MODE_PRIVATE)

    fun record(health: StoredBackupHealth) {
        prefs.edit {
            putLong("last_success_at_ms", health.lastSuccessAtMs)
            putLong("message_count", health.messageCount)
            putLong("attachment_count", health.attachmentCount)
            putInt("conversation_count", health.conversationCount)
            putBoolean("verified_dest", health.integrityVerifiedAtDestination)
            putBoolean("encrypted", health.encrypted)
        }
    }

    fun load(): StoredBackupHealth? {
        val ts = prefs.getLong("last_success_at_ms", 0L)
        if (ts <= 0L) return null
        return StoredBackupHealth(
            lastSuccessAtMs = ts,
            messageCount = prefs.getLong("message_count", 0L),
            attachmentCount = prefs.getLong("attachment_count", 0L),
            conversationCount = prefs.getInt("conversation_count", 0),
            integrityVerifiedAtDestination = prefs.getBoolean("verified_dest", false),
            encrypted = prefs.getBoolean("encrypted", false),
        )
    }

    fun clear() {
        prefs.edit { clear() }
    }
}
