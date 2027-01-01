package com.example.dalyoko.harness

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JobServiceRunRegistryRedJvmTest {
    @Test
    fun c1_stopJobThenLateWorkCompletionMustNotCallJobFinished() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val registry = JobServiceRunRegistry()
        val entered = CompletableDeferred<Unit>()
        val releaseWork = CompletableDeferred<Unit>()
        val workSettled = CompletableDeferred<Unit>()
        val finishedCount = AtomicInteger(0)
        try {
            assertTrue(registry.start(scope, 68061, { finishedCount.incrementAndGet() }) {
                try {
                    entered.complete(Unit)
                    // Simulate work that finishes on its own after release (ignoring/late to stop notification)
                    releaseWork.await()
                } finally {
                    workSettled.complete(Unit)
                }
            })
            withTimeout(3_000) { entered.await() }
            registry.stop(68061)
            releaseWork.complete(Unit)
            withTimeout(3_000) { workSettled.await() }
            delay(200)
            assertEquals("onStopJob 后工作再完成也不得对已停止 job 调 jobFinished", 0, finishedCount.get())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun c1_destroyDuringWorkMustNotCallJobFinishedAfterCancel() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val registry = JobServiceRunRegistry()
        val entered = CompletableDeferred<Unit>()
        val workSettled = CompletableDeferred<Unit>()
        val finishedCount = AtomicInteger(0)
        try {
            assertTrue(registry.start(scope, 68061, { finishedCount.incrementAndGet() }) {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    workSettled.complete(Unit)
                }
            })
            withTimeout(3_000) { entered.await() }
            registry.destroy(scope)
            withTimeout(3_000) { workSettled.await() }
            delay(200)
            assertEquals("onDestroy 取消进行中工作时不应再回调 jobFinished", 0, finishedCount.get())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun c1_normalCompletionCallsJobFinishedExactlyOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val registry = JobServiceRunRegistry()
        val finishedCount = AtomicInteger(0)
        try {
            assertTrue(registry.start(scope, 68062, { finishedCount.incrementAndGet() }) {
                // normal quick completion
            })
            withTimeout(3_000) { while (finishedCount.get() < 1) delay(20) }
            delay(200)
            assertEquals("正常完成必须且只回调一次 jobFinished", 1, finishedCount.get())
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }
}
