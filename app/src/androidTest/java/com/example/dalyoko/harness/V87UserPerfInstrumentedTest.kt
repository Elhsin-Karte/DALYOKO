package com.example.dalyoko.harness

import android.os.Debug
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.dalyoko.data.local.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V87UserPerfInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun userOperationLatenciesSearchAndHundredSwitchesMemoryMeasured(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val cid = "perf-search-c"
            db.conversationDao().insert(ConversationEntity(cid, "性能测量会话", null, "offline", 1L, 1L))
            // 5,000 searchable rows in Room (batched insert), keyword on one row.
            val batch = ArrayList<MessageEntity>(500)
            for (b in 0 until 10) {
                batch.clear()
                for (i in 1..500) {
                    val idx = b * 500 + i
                    batch += MessageEntity("sm$idx", cid, null, MessageRoles.USER, if (idx == 4321) "包含独特目标关键词XYZ" else "普通背景消息第 $idx 行 内容填充", createdAt = idx.toLong())
                }
                db.messageDao().insertAll(batch.toList())
            }
            val searchSamples = ArrayList<Long>()
            var searchResultCount = 0
            repeat(5) {
                val t0 = System.nanoTime()
                val res = withTimeout(10_000) { db.messageDao().search("独特目标关键词XYZ").first() }
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                searchResultCount = res.size
                searchSamples += ms.toLong()
            }
            assertEquals(1, searchResultCount)
            val sortedSearch = searchSamples.sorted()

            // Million-char in-memory path reconstruction timing (measure pure path algorithm separately from DB IO).
            val bigRows = ArrayList<MessageEntity>(2500)
            var prev: String? = null
            val fillerChunk = "长上下文正文段落内容。".repeat(50)
            for (i in 0 until 2500) {
                val id = "bm$i"
                bigRows += MessageEntity(id, "big-c", prev, MessageRoles.USER, "第${i}段 $fillerChunk", createdAt = i.toLong())
                prev = id
            }
            val totalBigChars = bigRows.sumOf { it.content.length }
            assertTrue(totalBigChars >= 1_100_000)
            val tFirst0 = System.nanoTime()
            val firstPath = reconstructPath(bigRows, "bm2499")
            val firstReconstructMs = (System.nanoTime() - tFirst0) / 1_000_000.0
            assertEquals(2500, firstPath.size)

            val switchSamples = ArrayList<Double>()
            val otherLeaf = "bm1200"
            val pssStartKb = Debug.getPss()
            System.gc()
            Thread.sleep(200)
            val rt = Runtime.getRuntime()
            val heapStartBytes = rt.totalMemory() - rt.freeMemory()
            var accum = 0
            repeat(100) { i ->
                val target = if (i % 2 == 0) "bm2499" else otherLeaf
                val t0 = System.nanoTime()
                val p = reconstructPath(bigRows, target)
                switchSamples += (System.nanoTime() - t0) / 1_000_000.0
                accum += p.size
            }
            assertTrue(accum > 0)
            System.gc()
            Thread.sleep(200)
            val heapEndBytes = rt.totalMemory() - rt.freeMemory()
            val pssEndKb = Debug.getPss()

            val json = buildJsonObject {
                put("evaluationKind", "EMULATOR_USER_OPERATION_LATENCY_AND_MEMORY")
                put("disclaimer", "Pixel 模拟器 x86_64 2GB RAM 离线实测均值；非多台 ARM64 真机均值，PSS 含原生与图形内存")
                put("roomSearch5000Runs", 5)
                put("roomSearch5000MinMs", sortedSearch.first())
                put("roomSearch5000MedianMs", sortedSearch[sortedSearch.size / 2])
                put("roomSearch5000MaxMs", sortedSearch.last())
                put("millionCharMessages", bigRows.size)
                put("millionCharTotalChars", totalBigChars)
                put("millionCharReconstructColdMs", firstReconstructMs)
                put("branchSwitch100MeanMs", switchSamples.average())
                put("pssStartKb", pssStartKb)
                put("pssEndKb", pssEndKb)
                put("pssDeltaKb", pssEndKb - pssStartKb)
                put("javaHeapStartMiB", (heapStartBytes / 1048576.0))
                put("javaHeapEndMiB", (heapEndBytes / 1048576.0))
            }.toString()
            println("V87_PERF_METRICS=$json")
        } finally {
            db.close()
        }
        Unit
    }
}
