package com.example.dalyoko.harness

import kotlinx.coroutines.channels.Channel

/** Mid-turn user input mailbox (Codex pending_input equivalent). Delivered before the next model call. */
class SteerInbox {
    private val lock = Any()
    private val items = ArrayDeque<String>()
    private val unacked = ArrayList<String>()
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

    /** Put a previously taken (unacked) item back at front of queue without duplicating it in unacked. */
    fun returnUnackedToFront(text: String) {
        synchronized(lock) {
            val idx = unacked.indexOf(text)
            if (idx >= 0) unacked.removeAt(idx)
            if (closed) {
                // Already closed: keep recoverable in items so closeAndDrain can still collect it
                items.addFirst(text)
                return
            }
            items.addFirst(text)
            signal.trySend(Unit)
        }
    }

    /** Confirm items have been durably persisted (message DB row or queue row) and can leave unacked tracking. */
    fun acknowledge(texts: List<String>) {
        if (texts.isEmpty()) return
        synchronized(lock) {
            for (t in texts) {
                val idx = unacked.indexOf(t)
                if (idx >= 0) unacked.removeAt(idx)
            }
        }
    }

    suspend fun receive(): String {
        while (true) {
            synchronized(lock) {
                if (items.isNotEmpty()) {
                    val v = items.removeFirst()
                    unacked.add(v)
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
            unacked.addAll(out)
            signal.tryReceive().getOrNull()
            return out
        }
    }

    fun closeAndDrain(): List<String> {
        synchronized(lock) {
            closed = true
            val out = ArrayList<String>()
            out.addAll(unacked)
            out.addAll(items)
            unacked.clear()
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
