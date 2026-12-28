package com.example.dalyoko.harness.trial

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialSegmentPropertyTest {
    @Test
    fun exhaustiveSmallAlphabetRoundTripAndApplyToBaseExact() {
        val alphabet = listOf("A", "B", "")
        val sampleSet = LinkedHashSet<String>()
        sampleSet.add("")
        for (len in 1..3) {
            val combos = Math.pow(3.0, len.toDouble()).toInt()
            for (mask in 0 until combos) {
                var m = mask
                val parts = ArrayList<String>()
                repeat(len) {
                    parts.add(alphabet[m % 3])
                    m /= 3
                }
                sampleSet.add(parts.joinToString("\n"))
                sampleSet.add(parts.joinToString("\n") + "\n")
            }
        }
        sampleSet.addAll(listOf("\n", "\n\n", "A\n\nB", "A\nx\nB\nx", "abc\nb", "中文\n中文"))
        val samples = sampleSet.toList()
        val roundTripErrors = ArrayList<String>()
        val encodeErrors = ArrayList<String>()
        val applyTargetErrors = ArrayList<String>()
        var total = 0
        for (a in samples) {
            for (b in samples) {
                total++
                val segs = TrialSegmentCodec.computeSegments(a, b)
                val r1 = runCatching { TrialSegmentCodec.applyAllSegments(a, segs) }.getOrElse { "EX:${it.message}" }
                if (r1 != b && roundTripErrors.size < 12) roundTripErrors.add("base=[$a] want=[$b] got=[$r1]")
                val segs2 = runCatching { TrialSegmentCodec.decode(TrialSegmentCodec.encode(segs)) }.getOrNull()
                val r2 = segs2?.let { s -> runCatching { TrialSegmentCodec.applyAllSegments(a, s) }.getOrNull() }
                if (r2 != b && encodeErrors.size < 12) encodeErrors.add("base=[$a] want=[$b] got=[$r2]")
                val t = runCatching { TrialSegmentCodec.applySegmentsToTarget(a, segs) }.getOrNull()
                if (t == null || !t.ok || t.text != b) {
                    if (applyTargetErrors.size < 12) applyTargetErrors.add("base=[$a] want=[$b] res=${t?.text} ok=${t?.ok} reason=${t?.reason}")
                }
            }
        }
        println("PBT_TOTAL=$total roundTripErrors=${roundTripErrors.size}+ encodeErrors=${encodeErrors.size}+ targetErrors=${applyTargetErrors.size}+")
        assertTrue("整文件重建失败 $total 例样本中出现错误（前 12 条）：$roundTripErrors", roundTripErrors.isEmpty())
        assertTrue("序列化往返失败：$encodeErrors", encodeErrors.isEmpty())
        assertTrue("按段全部采用到基准上失败：$applyTargetErrors", applyTargetErrors.isEmpty())
    }

    @Test
    fun randomizedSeededStringsRoundTripExact() {
        val rng = Random(20261227L)
        val vocab = arrayOf("", "A", "B", "x", "x", "中文", "\r", "abc", "b")
        repeat(5_000) { iter ->
            val a = randomText(rng, vocab)
            val b = randomText(rng, vocab)
            val segs = TrialSegmentCodec.computeSegments(a, b)
            val back = TrialSegmentCodec.applyAllSegments(a, segs)
            assertEquals("随机第 $iter 次整文件重建不一致：base=[$a] want=[$b]", b, back)
            val viaJson = TrialSegmentCodec.applyAllSegments(a, TrialSegmentCodec.decode(TrialSegmentCodec.encode(segs)))
            assertEquals("随机第 $iter 次 JSON 往返不一致", b, viaJson)
            val t = TrialSegmentCodec.applySegmentsToTarget(a, segs)
            assertTrue("随机第 $iter 次对原基准按段采用应成功", t.ok)
            assertEquals("随机第 $iter 次对原基准按段采用结果不一致", b, t.text)
        }
    }

    @Test
    fun conflictWithoutConfirmationNeverMutatesTargetBytes() {
        val rng = Random(998877L)
        val vocab = arrayOf("A", "x", "b", "中文", "")
        var checked = 0
        repeat(2_000) {
            val base = randomText(rng, vocab)
            val next = randomText(rng, vocab)
            val target = randomText(rng, vocab)
            val segs = TrialSegmentCodec.computeSegments(base, next)
            val res = TrialSegmentCodec.applySegmentsToTarget(target, segs, lenientAppend = false)
            if (!res.ok) {
                assertEquals("冲突未确认时返回文本必须与目标原文逐字一致", target, res.text)
            }
            checked++
        }
        assertEquals(2_000, checked)
    }

    private fun randomText(rng: Random, vocab: Array<String>): String {
        if (rng.nextInt(6) == 0) return ""
        val n = rng.nextInt(7) + 1
        val lines = ArrayList<String>()
        repeat(n) { lines.add(vocab[rng.nextInt(vocab.size)]) }
        val joined = lines.joinToString("\n")
        return if (rng.nextBoolean()) joined else joined + "\n"
    }

    @Test
    fun reviewerExplicitCasesBug02ToBug06AndAmbiguity() {
        // Bug 02: A\nx\nB\nx -> A\nx\nB\ny must modify 4th line, not 2nd
        val base2 = "A\nx\nB\nx"
        val segs2 = TrialSegmentCodec.computeSegments(base2, "A\nx\nB\ny")
        assertEquals("A\nx\nB\ny", TrialSegmentCodec.applySegmentsToTarget(base2, segs2).text)
        assertEquals("A\nx\nB\ny", TrialSegmentCodec.applyAllSegments(base2, segs2))
        // Selecting only segment at later position must not touch earlier identical x
        val segIdx4 = segs2.first { it.baseStartLine == 3 }
        assertEquals("A\nx\nB\ny", TrialSegmentCodec.applySegmentsToTarget(base2, listOf(segIdx4)).text)
        assertEquals("A\nx\nB\nx", TrialSegmentCodec.applySegmentsToTarget(base2, segs2.filter { it.baseStartLine != 3 }).text)

        // Bug 03: substring inside 'abc' must never match; C++ 'count' inside 'total_count' must not be touched
        assertEquals("abc\nX", TrialSegmentCodec.applySegmentsToTarget("abc\nb", TrialSegmentCodec.computeSegments("abc\nb", "abc\nX")).text)
        val cppBase = "int total_count = 10;\ncount"
        val cppWant = "int total_count = 10;\nresult"
        assertEquals(cppWant, TrialSegmentCodec.applySegmentsToTarget(cppBase, TrialSegmentCodec.computeSegments(cppBase, cppWant)).text)

        // Bug 04: empty line insertion and trailing newline insertion
        assertEquals("A\n\nB", TrialSegmentCodec.applyAllSegments("A\nB", TrialSegmentCodec.computeSegments("A\nB", "A\n\nB")))
        assertEquals("A\n", TrialSegmentCodec.applyAllSegments("A", TrialSegmentCodec.computeSegments("A", "A\n")))
        assertEquals("A\n\nB", TrialSegmentCodec.applySegmentsToTarget("A\nB", TrialSegmentCodec.computeSegments("A\nB", "A\n\nB")).text)

        // Bug 05: deleting whole line leaves no extra blank line
        assertEquals("A\nC", TrialSegmentCodec.applySegmentsToTarget("A\nB\nC", TrialSegmentCodec.computeSegments("A\nB\nC", "A\nC")).text)
        assertEquals("A\nC", TrialSegmentCodec.applyAllSegments("A\nB\nC", TrialSegmentCodec.computeSegments("A\nB\nC", "A\nC")))

        // Bug 06: insertion at file beginning must insert at start (never conflict or append to end even if lenient=true)
        val insStart = TrialSegmentCodec.applySegmentsToTarget("A\nB", TrialSegmentCodec.computeSegments("A\nB", "X\nA\nB"), lenientAppend = true)
        assertTrue("文件开头插入应直接成功：${insStart.reason}", insStart.ok)
        assertEquals("X\nA\nB", insStart.text)

        // Ambiguous repeated lines with indistinguishable anchors must conflict and never mutate target without confirmation
        val ambiguousTarget = "x\nx"
        val ambiguousSeg = TrialSegmentCodec.computeSegments("x", "y").map { it.copy(anchorBefore = "") }
        val ambiguousRes = TrialSegmentCodec.applySegmentsToTarget(ambiguousTarget, ambiguousSeg)
        assertFalse("多个不可区分候选位置应要求用户确认冲突", ambiguousRes.ok)
        assertEquals(ambiguousTarget, ambiguousRes.text)
    }

    @Test
    fun strictDecodeRejectsCorruptJsonAndApplyAllRejectsCorruptedRows() {
        assertTrue(runCatching { TrialSegmentCodec.decode("{not json") }.isFailure)
        assertTrue(runCatching { TrialSegmentCodec.decode("null") }.isFailure)
        assertTrue(runCatching { TrialSegmentCodec.decode("{\"a\":1}") }.isFailure)
        assertTrue(runCatching { TrialSegmentCodec.decode("") }.isFailure)
        assertEquals(0, TrialSegmentCodec.decode("[]").size)

        val base = "A\nB"
        val segs = TrialSegmentCodec.computeSegments(base, "A\nC")
        val tampered = segs.map { it.copy(baseStartLine = 99, removedCount = 5) }
        assertTrue("越界或不匹配的差异段不得静默重建出错误文件", runCatching { TrialSegmentCodec.applyAllSegments(base, tampered) }.isFailure)
        val roundTrip = TrialSegmentCodec.decode(TrialSegmentCodec.encode(segs))
        assertEquals(segs, roundTrip)
    }

    @Test
    fun propertiesEmptySelectionKeepsOriginalAndApplyThenUndoRestores() {
        val samples = listOf("", "A", "A\n", "\n", "A\nB\nA\n", "中文\r\n第二行\r\n")
        for (s in samples) {
            assertEquals(s, TrialSegmentCodec.applySegmentsToTarget(s, emptyList()).let { if (it.ok) it.text else error("empty selection failed") })
        }
        // Reversibility: Diff(A,B) applied to A gives B; Diff(B,A) applied to B gives A byte-exact
        for (a in samples) {
            for (b in samples) {
                val ab = TrialSegmentCodec.computeSegments(a, b)
                assertEquals(b, TrialSegmentCodec.applyAllSegments(a, ab))
                val ba = TrialSegmentCodec.computeSegments(b, a)
                assertEquals(a, TrialSegmentCodec.applyAllSegments(b, ba))
            }
        }
    }
}
