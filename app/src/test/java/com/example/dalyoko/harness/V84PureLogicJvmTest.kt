package com.example.dalyoko.harness

import com.example.dalyoko.data.backup.AttachmentCoverage
import com.example.dalyoko.data.backup.BackupStatus
import com.example.dalyoko.data.backup.formatAttachmentCoverageSummary
import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V84PureLogicJvmTest {
    private val path = listOf(
        MessageEntity("m1", "c", null, MessageRoles.USER, "甲", createdAt = 1L),
        MessageEntity("m2", "c", "m1", MessageRoles.ASSISTANT, "乙", createdAt = 2L),
    )

    @Test
    fun prewarmReusePolicyMatrixRejectsPartialHashMismatchAndVersionDrift() {
        val valid = PrewarmedSummary("摘要正文", path.map { it.id }, transcriptSourceHash(path), CURRENT_SUMMARY_POLICY_VERSION, true)
        assertTrue(canReusePrewarmedSummary(valid, path))
        assertFalse(canReusePrewarmedSummary(valid.copy(completeCoverage = false), path))
        assertFalse(canReusePrewarmedSummary(valid.copy(strategyVersion = CURRENT_SUMMARY_POLICY_VERSION + 1), path))
        assertFalse(canReusePrewarmedSummary(valid.copy(sourceHash = "00"), path))
        assertFalse(canReusePrewarmedSummary(valid.copy(coveredMessageIds = listOf("m1")), path))
        assertFalse(canReusePrewarmedSummary(valid.copy(text = "  "), path))
        assertFalse(canReusePrewarmedSummary(null, path))
    }

    @Test
    fun transcriptSourceHashStableForIdenticalPathAndSensitiveToContentOrId() {
        val h1 = transcriptSourceHash(path)
        val h2 = transcriptSourceHash(path.map { it.copy() })
        assertEquals(h1, h2)
        val edited = path.mapIndexed { i, m -> if (i == 1) m.copy(content = "乙（用户编辑后）") else m }
        assertNotEquals(h1, transcriptSourceHash(edited))
    }

    @Test
    fun attachmentCoverageRulesComputeCompleteVsPartialAccurately() {
        assertTrue(AttachmentCoverage(100, 100, 0, 0, 0).isComplete)
        assertFalse(AttachmentCoverage(100, 97, 3, 0, 0).isComplete)
        assertFalse(AttachmentCoverage(2, 1, 0, 1, 0).isComplete)
        assertFalse(AttachmentCoverage(10, 9, 0, 0, 1).isComplete)
        assertEquals(BackupStatus.PARTIAL, BackupStatus.valueOf("PARTIAL"))
        assertEquals(BackupStatus.INVALID, BackupStatus.valueOf("INVALID"))
        assertEquals(BackupStatus.UNVERIFIED, BackupStatus.valueOf("UNVERIFIED"))
    }

    @Test
    fun attachmentCoverageSummaryMentionsPartialNumbersAndRemoteOnly() {
        val s = formatAttachmentCoverageSummary(25, 12000, AttachmentCoverage(100, 97, 3, 0, 0))
        assertTrue(s.contains("97/100"))
        assertTrue(s.contains("3 个附件缺失"))
        assertTrue(s.contains("仅保留其历史记录"))
        val remote = formatAttachmentCoverageSummary(1, 2, AttachmentCoverage(2, 1, 0, 1, 0))
        assertTrue(remote.contains("1/2"))
        assertTrue(remote.contains("远程"))
    }
}
