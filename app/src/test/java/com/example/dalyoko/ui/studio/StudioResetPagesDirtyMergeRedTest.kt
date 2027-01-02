package com.example.dalyoko.ui.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioResetPagesDirtyMergeRedTest {
    @Test
    fun mergeResetAfterPageReorderClearsPageDirtyWhenNonPageClean() {
        val initial = listOf("page-1", "page-2", "page-3")
        val reordered = listOf("page-2", "page-1", "page-3")
        val (resetPages, dirtyAfterReset) = resetPdfPagesState(reordered, initial, modifiedBefore = false)
        assertEquals("重置页序后页面列表必须回到初始页序", initial, resetPages)
        assertFalse("页面已恢复初始状态且没有非页修改时，不应继续显示有未导出修改", dirtyAfterReset)
    }

    @Test
    fun mergeResetAfterPageDeletionOrAppendClearsPageDirtyWhenNonPageClean() {
        val initial = listOf("page-1", "page-2", "page-3")
        val deletedOnly = listOf("page-2", "page-3")
        val (afterDeleteReset, deleteDirty) = resetPdfPagesState(deletedOnly, initial, modifiedBefore = false)
        assertEquals(initial, afterDeleteReset)
        assertFalse("删页后重置页序已恢复原页列表，页面维度的脏标记应清除", deleteDirty)
        val appendedExtra = listOf("page-1", "page-2", "page-3", "merged-page-4")
        val (afterMergeReset, mergeDirty) = resetPdfPagesState(appendedExtra, initial, modifiedBefore = false)
        assertEquals(initial, afterMergeReset)
        assertFalse("合并插入页后重置页序已回到初始页列表，页面维度的脏标记应清除", mergeDirty)
    }

    @Test
    fun mergeResetPreservesNonPageDirtyPositiveControl() {
        val initial = listOf("page-1", "page-2", "page-3")
        val reordered = listOf("page-3", "page-2", "page-1")
        val (p1, d1) = resetPdfPagesState(reordered, initial, modifiedBefore = true)
        assertEquals(initial, p1)
        assertTrue("存在非页修改（如标题或正文脏标记）时重置页序必须保留未导出修改提示", d1)
        val (p2, d2) = resetPdfPagesState(initial, initial, modifiedBefore = true)
        assertEquals(initial, p2)
        assertTrue("页序未变但非页修改存在时同样必须保留脏标记（N143 契约）", d2)
        val (p4, d4) = resetPdfPagesState(initial, initial, modifiedBefore = false)
        assertEquals(initial, p4)
        assertFalse("初始页序且无非页修改本就不脏，正对照基线必须满足", d4)
    }
}
