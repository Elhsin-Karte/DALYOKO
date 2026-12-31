package com.example.dalyoko.ui.chat

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerTrackedStateFlowJvmTest {
    @Test
    fun stagedUpdateAddAndRemoveBumpsRevision() {
        val rev = AtomicInteger(0)
        val flow = ComposerTrackedStateFlow(MutableStateFlow<List<String>>(emptyList())) { rev.incrementAndGet() }
        flow.update { it + "a.txt" }
        assertEquals(listOf("a.txt"), flow.value)
        assertEquals("staged.update 添加附件必须触发 revision 递增", 1, rev.get())

        flow.update { it - "a.txt" }
        assertTrue(flow.value.isEmpty())
        assertEquals("staged.update 移除附件必须触发 revision 递增", 2, rev.get())
    }

    @Test
    fun compareAndSetOnlyBumpsRevisionOnSuccess() {
        val rev = AtomicInteger(0)
        val flow = ComposerTrackedStateFlow(MutableStateFlow(0)) { rev.incrementAndGet() }
        val ok = flow.compareAndSet(0, 5)
        assertTrue(ok)
        assertEquals(5, flow.value)
        assertEquals("compareAndSet 成功必须递增 revision", 1, rev.get())

        val bad = flow.compareAndSet(0, 9)
        assertFalse(bad)
        assertEquals(5, flow.value)
        assertEquals("compareAndSet 失败不得误增 revision", 1, rev.get())
    }

    @Test
    fun valueSetterEmitAndTryEmitBumpRevisionBaselineControl() = runBlocking {
        val rev = AtomicInteger(0)
        val flow = ComposerTrackedStateFlow(MutableStateFlow(0)) { rev.incrementAndGet() }
        flow.value = 1
        assertEquals(1, rev.get())
        assertTrue(flow.tryEmit(2))
        assertEquals(2, rev.get())
        flow.emit(3)
        assertEquals(3, rev.get())
        assertEquals(3, flow.value)
        Unit
    }
}
