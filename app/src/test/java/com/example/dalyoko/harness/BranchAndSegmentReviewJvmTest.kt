package com.example.dalyoko.harness

import com.example.dalyoko.data.local.MessageEntity
import com.example.dalyoko.data.local.MessageRoles
import com.example.dalyoko.data.local.compareBranches
import com.example.dalyoko.data.local.listLeafSummaries
import com.example.dalyoko.data.local.reconstructBranchPath
import com.example.dalyoko.harness.trial.TrialSegmentCodec
import java.io.File
import java.lang.management.ManagementFactory
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchAndSegmentReviewJvmTest {
    private class CountingList(private val inner: List<MessageEntity>) : List<MessageEntity> {
        @Volatile var iteratorCalls: Int = 0
        override val size: Int get() = inner.size
        override fun isEmpty(): Boolean = inner.isEmpty()
        override fun get(index: Int): MessageEntity = inner[index]
        override fun iterator(): Iterator<MessageEntity> { iteratorCalls++; return inner.iterator() }
        override fun listIterator(): ListIterator<MessageEntity> { iteratorCalls++; return inner.listIterator() }
        override fun listIterator(index: Int): ListIterator<MessageEntity> { iteratorCalls++; return inner.listIterator(index) }
        override fun contains(element: MessageEntity): Boolean = inner.contains(element)
        override fun containsAll(elements: Collection<MessageEntity>): Boolean = inner.containsAll(elements)
        override fun indexOf(element: MessageEntity): Int = inner.indexOf(element)
        override fun lastIndexOf(element: MessageEntity): Int = inner.lastIndexOf(element)
        override fun subList(fromIndex: Int, toIndex: Int): List<MessageEntity> = inner.subList(fromIndex, toIndex)
    }

    private fun m(id: String, pid: String?, createdAt: Long) = MessageEntity(
        id = id, conversationId = "c", parentId = pid, role = MessageRoles.USER,
        content = "内容-$id", status = "COMPLETED", createdAt = createdAt,
    )

    @Test
    fun n5StarTreeFiveThousandLeavesBuildsIndexOnlyOnceAndMatchesReference() {
        val nodes = ArrayList<MessageEntity>()
        nodes += m("root", null, 1L)
        for (i in 0 until 5_000) nodes += m("leaf-%05d".format(i), "root", 100L + (i % 7))

        val counting = CountingList(nodes)
        val expected = (0 until 5_000).map { i ->
            val id = "leaf-%05d".format(i)
            val path = reconstructBranchPath(nodes, id)
            Triple(id, path.size, path.sumOf { it.content.length })
        }.sortedWith(compareByDescending<Triple<String, Int, Int>> { nodes.first { n -> n.id == it.first }.createdAt }.thenBy { it.first })

        counting.iteratorCalls = 0
        val t0 = System.nanoTime()
        val summaries = listLeafSummaries(counting, currentLeafId = "leaf-00042")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        println("N5_STAR_5000_LEAVES elapsedMs=$elapsedMs iteratorCallsOnInput=${counting.iteratorCalls} summaries=${summaries.size}")

        assertEquals(5_000, summaries.size)
        assertEquals("N5：底层输入列表迭代建索引次数必须为 1，不能按叶数重复建表", 1, counting.iteratorCalls)
        for (i in summaries.indices) {
            assertEquals(expected[i].first, summaries[i].leafId)
            assertEquals(expected[i].second, summaries[i].messageCount)
            assertEquals(expected[i].third, summaries[i].totalChars)
            assertEquals("isCurrent 标志必须精确", summaries[i].leafId == "leaf-00042", summaries[i].isCurrent)
        }

        val cmp = compareBranches(nodes, "leaf-00042", "leaf-00100")
        assertEquals(1, cmp.commonMessageCount)
        assertEquals("leaf-00042", cmp.left.leafId)
    }

    @Test
    fun n5DeepChainMultiLeafAndCyclesTerminateAndMatchPaths() {
        val nodes = ArrayList<MessageEntity>()
        for (i in 0 until 3_000) nodes += m("c$i", if (i == 0) null else "c${i - 1}", 10_000L - i)
        val withBranches = nodes.toMutableList()
        for ((k, anchor) in listOf("c2990", "c1990", "c990", "c90").withIndex()) {
            withBranches += m("extra-$k", anchor, 20_000L + k)
        }
        val t0 = System.nanoTime()
        val summaries = listLeafSummaries(withBranches, currentLeafId = "extra-2")
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        println("N5_DEEP_CHAIN elapsedMs=$ms summaries=${summaries.size}")
        for (s in summaries) {
            val expectedPath = reconstructBranchPath(withBranches, s.leafId)
            assertEquals(expectedPath.size, s.messageCount)
            assertEquals(s.leafId == "extra-2", s.isCurrent)
        }
        assertEquals(1, summaries.count { it.isCurrent })

        val cyclic = listOf(m("x", "y", 1L), m("y", "x", 2L), m("self", "self", 3L))
        assertTrue(reconstructBranchPath(cyclic, "x").isNotEmpty())
        assertTrue(reconstructBranchPath(cyclic, "self").size == 1)
    }

    private fun heapUsedMb(): Double {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
    }

    private fun round3(v: Double): Double = kotlin.math.round(v * 1000.0) / 1000.0

    @Test
    fun n6HundredThousandLineDeleteHalfDeleteAndInsertAreExactWithoutLargeDp() {
        val lines100k = (0 until 100_000).joinToString("\n") { "line-$it" }
        val firstHalfKept = (0 until 50_000).joinToString("\n") { "line-${it + 50_000}" }

        val cases = listOf(
            Triple("100k-all-delete", lines100k, ""),
            Triple("100k-first-50k-delete", lines100k, firstHalfKept),
            Triple("empty-to-100k-insert", "", lines100k),
        )
        val resultsObj = buildJsonObject {
            put("evaluationKind", "JVM_N6_SEGMENT_AND_REPLAY_REAL_MEASUREMENTS")
            put("note", "同机 JVM 实测，不预设加速倍数；峰值堆取 MemoryPoolMXBean 峰值记录")
            val casesObj = buildJsonObject {
                for ((label, a, b) in cases) {
                    System.gc()
                    val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type.name == "HEAP" }
                    for (p in pools) p.resetPeakUsage()
                    val t0 = System.nanoTime()
                    val segs = TrialSegmentCodec.computeSegments(a, b)
                    val t1 = System.nanoTime()
                    val rebuilt = TrialSegmentCodec.applyAllSegments(a, segs)
                    val t2 = System.nanoTime()
                    val applied = TrialSegmentCodec.applySegmentsToTarget(a, segs)
                    val t3 = System.nanoTime()
                    val peak1 = pools.sumOf { it.peakUsage.used }

                    assertEquals("$label applyAllSegments byte-exact", b, rebuilt)
                    assertTrue("$label applySegmentsToTarget ok=${applied.reason}", applied.ok)
                    assertEquals("$label applySegmentsToTarget exact", b, applied.text)
                    assertEquals("$label should be single direct segment when one side empty", 1, segs.size)
                    put(label, buildJsonObject {
                        put("segments", segs.size)
                        put("computeMs", round3((t1 - t0) / 1e6))
                        put("applyAllMs", round3((t2 - t1) / 1e6))
                        put("applyTargetMs", round3((t3 - t2) / 1e6))
                        put("heapUsedAfterMb", round3(heapUsedMb()))
                        put("peakPoolUsedMb", round3(peak1 / (1024.0 * 1024.0)))
                    })
                }
            }
            put("cases", casesObj)
            put("scales", buildJsonObject {
                for (n in listOf(10_000, 50_000, 100_000)) {
                    val base = (0 until n).joinToString("\n") { "L$it" }
                    val next = (0 until n).joinToString("\n") { i -> if (i % 10 == 5) "CHANGED-$i" else "L$i" }
                    System.gc()
                    val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type.name == "HEAP" }
                    for (p in pools) p.resetPeakUsage()
                    val t0 = System.nanoTime()
                    val segs = TrialSegmentCodec.computeSegments(base, next)
                    val t1 = System.nanoTime()
                    val r1 = TrialSegmentCodec.applyAllSegments(base, segs)
                    val t2 = System.nanoTime()
                    assertEquals(next, r1)
                    val peak1 = pools.sumOf { it.peakUsage.used }
                    put("rows=$n", buildJsonObject {
                        put("segments", segs.size)
                        put("computeMs", round3((t1 - t0) / 1e6))
                        put("applyAllMs", round3((t2 - t1) / 1e6))
                        put("peakPoolUsedMb", round3(peak1 / (1024.0 * 1024.0)))
                    })
                }
            })
        }
        val outFile = File("build/reports/n6-segment-perf.json")
        outFile.parentFile?.mkdirs()
        outFile.writeText(resultsObj.toString(), Charsets.UTF_8)
        println("N6_SEGMENTS_PERF_JSON_PATH=${outFile.absolutePath}")
    }

    @Test
    fun historicalRepeatedLineAndBoundaryCasesAreByteExactAndUndoable() {
        val cases = listOf(
            Triple("last-A-to-B", "A\nx\nA\n", "A\nx\nB\n"),
            Triple("cat-concatenate-head", "cat\nconcatenate", "dog\nconcatenate"),
            Triple("delete-blank-line", "a\n\nb", "a\nb"),
            Triple("insert-at-head", "b\nc", "a\nb\nc"),
            Triple("trailing-blank-remove", "a\nb\n\n", "a\nb\n"),
            Triple("head-insert-before-repeat", "x\nA\nx\nA", "H\nx\nA\nx\nA"),
        )
        for ((name, base, next) in cases) {
            val segs = TrialSegmentCodec.computeSegments(base, next)
            val allRebuilt = TrialSegmentCodec.applyAllSegments(base, segs)
            assertEquals("$name applyAllSegments mismatch", next, allRebuilt)

            val ontoBase = TrialSegmentCodec.applySegmentsToTarget(base, segs)
            assertTrue("$name applySegmentsToTarget rejected: ${ontoBase.reason}", ontoBase.ok)
            assertEquals("$name applySegmentsToTarget mismatch", next, ontoBase.text)

            val undoSegs = TrialSegmentCodec.computeSegments(next, base)
            assertEquals("$name undo via applyAllSegments", base, TrialSegmentCodec.applyAllSegments(next, undoSegs))
        }
    }
}
