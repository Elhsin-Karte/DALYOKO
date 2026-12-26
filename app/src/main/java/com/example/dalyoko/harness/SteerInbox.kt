package com.example.dalyoko.harness

import kotlinx.coroutines.channels.Channel

/** Mid-turn user input mailbox (Codex pending_input equivalent). Delivered before the next model call. */
class SteerInbox {
    private val lock = Any()
    private val channel = Channel<String>(Channel.UNLIMITED)
    private var closed = false

    fun offer(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        synchronized(lock) {
            if (closed) return false
            return channel.trySend(clean).isSuccess
        }
    }

    suspend fun receive(): String = channel.receive()

    fun drain(): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val next = channel.tryReceive().getOrNull() ?: break
            if (next.isNotBlank()) out += next
        }
        return out
    }

    fun close() {
        synchronized(lock) { closed = true }
    }
}
