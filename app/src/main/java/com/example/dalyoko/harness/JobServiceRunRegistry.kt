package com.example.dalyoko.harness

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Pure lifecycle tracking delegate for JobService run callbacks. */
internal class JobServiceRunRegistry {
    private class Entry(val job: Job, val finishedOrStopped: AtomicBoolean)

    private val active = ConcurrentHashMap<Any, Entry>()

    fun start(scope: CoroutineScope, key: Any, onJobFinished: () -> Unit, block: suspend () -> Unit): Boolean {
        val holder = arrayOfNulls<Entry>(1)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                val e = holder[0]
                if (e != null) {
                    active.remove(key, e)
                    if (e.finishedOrStopped.compareAndSet(false, true)) {
                        onJobFinished()
                    }
                }
            }
        }
        val entry = Entry(job, AtomicBoolean(false))
        holder[0] = entry
        val prev = active.put(key, entry)
        if (prev != null) {
            prev.finishedOrStopped.set(true)
            prev.job.cancel()
        }
        job.start()
        return true
    }

    fun stop(key: Any): Boolean {
        val entry = active.remove(key) ?: return false
        entry.finishedOrStopped.set(true)
        entry.job.cancel()
        return false
    }

    fun destroy(scope: CoroutineScope) {
        for ((k, entry) in active.entries.toList()) {
            entry.finishedOrStopped.set(true)
            entry.job.cancel()
            active.remove(k, entry)
        }
        scope.cancel()
    }
}
