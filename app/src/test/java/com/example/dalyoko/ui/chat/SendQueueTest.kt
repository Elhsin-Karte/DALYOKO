package com.example.dalyoko.ui.chat

import com.example.dalyoko.data.local.AttachmentEntity
import java.util.Collections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendQueueTest {
    private fun item(id: String, text: String = id) = QueuedMessage(id = id, text = text)

    @Test
    fun fifoOrderAndSnapshotIsolation() {
        val queue = SendQueue()
        assertTrue(queue.isEmpty())
        queue.enqueue(item("a"))
        queue.enqueue(item("b"))
        queue.enqueue(item("c"))

        val snapshot = queue.snapshot()
        assertEquals(listOf("a", "b", "c"), snapshot.map { it.id })
        queue.takeFirst()
        assertEquals(listOf("a", "b", "c"), snapshot.map { it.id })
        assertEquals(2, queue.size)
        assertFalse(queue.isEmpty())
    }

    @Test
    fun promoteMovesExistingToFront() {
        val queue = SendQueue()
        listOf("a", "b", "c").forEach { queue.enqueue(item(it)) }

        assertEquals("c", queue.promote("c")?.id)
        assertEquals(listOf("c", "a", "b"), queue.snapshot().map { it.id })
        assertNull(queue.promote("missing"))
        assertEquals(listOf("c", "a", "b"), queue.snapshot().map { it.id })
    }

    @Test
    fun restoreFirstOnFailureDoesNotLoseOrDuplicate() {
        val queue = SendQueue()
        queue.enqueue(item("a"))
        queue.enqueue(item("b"))

        val taken = queue.takeFirst()!!
        assertEquals("a", taken.id)
        assertEquals(listOf("b"), queue.snapshot().map { it.id })

        queue.restoreFirst(taken)
        assertEquals(listOf("a", "b"), queue.snapshot().map { it.id })
        queue.restoreFirst(taken)
        assertEquals(2, queue.size)
    }

    @Test
    fun removeAndClearReturnRemovedItems() {
        val queue = SendQueue()
        val attachment = AttachmentEntity(
            id = "att1", conversationId = "", messageId = "", fileId = "att1",
            fileName = "note.txt", sizeBytes = 3L, localPath = "/tmp/att1", createdAt = 1L,
        )
        queue.enqueue(QueuedMessage("a", "hello", attachments = listOf(attachment)))
        queue.enqueue(item("b"))
        queue.enqueue(item("c"))

        assertEquals("b", queue.remove("b")?.id)
        assertNull(queue.remove("b"))
        assertEquals(listOf("a", "c"), queue.snapshot().map { it.id })

        val cleared = queue.clear()
        assertEquals(listOf("a", "c"), cleared.map { it.id })
        assertEquals(attachment, cleared.first().attachments.single())
        assertTrue(queue.isEmpty())
        assertEquals(0, queue.size)
        assertTrue(queue.clear().isEmpty())
    }

    @Test
    fun concurrentEnqueuePromoteAndTakeNeverLosesItems() {
        val queue = SendQueue()
        val producers = 4
        val perProducer = 250
        val threads = (0 until producers).map { p ->
            Thread {
                repeat(perProducer) { i ->
                    queue.enqueue(item("$p-$i"))
                }
            }
        }
        val consumers = (0 until 2).map {
            val drained = Collections.synchronizedList(mutableListOf<String>())
            Thread {
                repeat(perProducer) {
                    var taken: QueuedMessage? = null
                    while (taken == null) {
                        taken = queue.takeFirst()
                        if (taken == null) Thread.yield()
                    }
                    drained.add(taken.id)
                    queue.promote("non-existent")
                }
            } to drained
        }

        (threads + consumers.map { it.first }).forEach { it.start() }
        (threads + consumers.map { it.first }).forEach { it.join(10_000) }
        consumers.forEach { assertFalse(it.first.isAlive) }
        threads.forEach { assertFalse(it.isAlive) }

        // Drain any remainder left after the fixed consumer quotas.
        while (true) {
            val rest = queue.takeFirst() ?: break
            consumers.first().second.add(rest.id)
        }
        val allIds = consumers.flatMap { it.second }
        assertEquals(producers * perProducer, allIds.size)
        assertEquals(producers * perProducer, allIds.toSet().size)
    }
}
