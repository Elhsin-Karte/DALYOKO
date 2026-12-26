package com.example.dalyoko.ui.chat

import com.example.dalyoko.data.local.AttachmentEntity
import java.util.ArrayDeque

data class QueuedMessage(
    val id: String,
    val text: String,
    val attachments: List<AttachmentEntity> = emptyList(),
    val taskMode: Boolean = false,
    val model: String = "",
    val thinking: String = "auto",
    val createdAt: Long = System.currentTimeMillis(),
    val status: String = "QUEUED",
    val pauseReason: String? = null,
    val providerLabel: String = "",
    val snapshotId: String = id,
)

/** In-memory FIFO for messages waiting to be sent. Thread-safe. */
class SendQueue {
    private val items = ArrayDeque<QueuedMessage>()

    @Synchronized
    fun enqueue(item: QueuedMessage) {
        items.addLast(item)
    }

    @Synchronized
    fun remove(id: String): QueuedMessage? {
        val found = items.firstOrNull { it.id == id } ?: return null
        items.remove(found)
        return found
    }

    @Synchronized
    fun promote(id: String): QueuedMessage? {
        val found = items.firstOrNull { it.id == id } ?: return null
        items.remove(found)
        items.addFirst(found)
        return found
    }

    @Synchronized
    fun peekFirst(): QueuedMessage? = items.peekFirst()

    @Synchronized
    fun takeFirst(): QueuedMessage? = items.pollFirst()

    @Synchronized
    fun restoreFirst(item: QueuedMessage) {
        if (items.none { it.id == item.id }) items.addFirst(item)
    }

    @Synchronized
    fun clear(): List<QueuedMessage> {
        val snapshot = items.toList()
        items.clear()
        return snapshot
    }

    @Synchronized
    fun snapshot(): List<QueuedMessage> = items.toList()

    val size: Int
        @Synchronized get() = items.size

    @Synchronized
    fun isEmpty(): Boolean = items.isEmpty()
}
