package com.example.dalyoko.harness

import kotlinx.coroutines.channels.Channel

/** Mid-turn user input mailbox (Codex pending_input equivalent). Delivered before the next model call. */
class SteerInbox {
    private val lock = Any()
    private val items = ArrayDeque<String>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var closed = false

    fun offer(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            if (closed) return false
            items.addLast(clean)
            signal.trySend(Unit)
            return true
        }
    }

    fun offerFront(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (closed) return
            items.addFirst(clean)
            signal.trySend(Unit)
        }
    }

    suspend fun receive(): String {
        while (true) {
            synchronized(lock) {
                if (items.isNotEmpty()) {
                    val v = items.removeFirst()
                    if (items.isEmpty()) signal.tryReceive().getOrNull()
                    return v
                }
            }
            signal.receive()
        }
    }

    fun drain(): List<String> {
        synchronized(lock) {
            if (items.isEmpty()) return emptyList()
            val out = items.toList()
            items.clear()
            signal.tryReceive().getOrNull()
            return out
        }
    }

    fun closeAndDrain(): List<String> {
        synchronized(lock) {
            closed = true
            val out = items.toList()
            items.clear()
            signal.close()
            return out
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            signal.close()
        }
    }
}
