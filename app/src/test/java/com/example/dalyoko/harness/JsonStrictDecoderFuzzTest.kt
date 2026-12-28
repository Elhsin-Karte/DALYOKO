package com.example.dalyoko.harness

import com.example.dalyoko.data.local.decodeToolCalls
import com.example.dalyoko.harness.trial.TrialSegmentCodec
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fuzz / property test for strict JSON decoders: arbitrary corrupt/deeply-nested inputs must never leak
 * non-contract throwables (StackOverflowError, ClassCastException, etc.). Deep inputs run on worker threads
 * so the JUnit runner thread itself is never destabilized.
 */
class JsonStrictDecoderFuzzTest {
    private fun onWorker(block: () -> Unit): Throwable? {
        val err = AtomicReference<Throwable?>()
        val t = Thread({
            try { block() } catch (th: Throwable) { err.set(th) }
        }, "fuzz-worker")
        t.start()
        t.join(10_000)
        assertTrue("fuzz worker 应在超时前结束", !t.isAlive)
        return err.get()
    }

    @Test
    fun deeplyNestedJsonNeverEscapesAsStackOverflowAcrossAllDecoders() {
        val deepArray = "[".repeat(50_000) + "]".repeat(50_000)
        val deepObj = "{\"a\":".repeat(50_000) + "1" + "}".repeat(50_000)
        val deepMixed = "[".repeat(30_000) + "{\"k\":[".repeat(20_000)

        val arrayDecoders: List<Pair<String, (String) -> Any>> = listOf(
            "TrialSegmentCodec.decode" to { s -> TrialSegmentCodec.decode(s) },
            "decodeAttachmentStampsOrThrow" to { s -> decodeAttachmentStampsOrThrow(s) },
            "decodeToolCallsStrict" to { s -> com.example.dalyoko.data.local.decodeToolCallsStrict(s) },
            "ScheduledTaskPayloadCodec.parseAttachmentRefsStrict" to { s -> ScheduledTaskPayloadCodec.parseAttachmentRefsStrict(s) },
        )
        for ((name, fn) in arrayDecoders) {
            val err = onWorker { fn(deepArray) }
            assertTrue("$name 遇到 5 万层嵌套括号不得抛 StackOverflowError（应拒绝为非法 JSON），实际：$err", err is IllegalArgumentException)
        }
        // Tree-parsing draft staged decoder must also never leak StackOverflowError (returns corrupt=true instead).
        val errDraft = onWorker {
            val r = com.example.dalyoko.harness.PersistentDraftStore.deserializeStagedDetailed(deepArray)
            assertTrue(r.corrupt)
        }
        assertEquals("deserializeStagedDetailed 超深嵌套不得泄漏 StackOverflowError：$errDraft", null, errDraft)

        val errToolArgs = onWorker {
            try {
                ToolArguments.parseObject(deepObj)
                error("超深工具参数应被拒绝抛 IllegalArgumentException")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().startsWith("Invalid JSON arguments"))
            }
        }
        assertEquals("ToolArguments.parseObject 超深嵌套不得泄漏 StackOverflowError：$errToolArgs", null, errToolArgs)

        val errUsage = onWorker {
            val parsed = com.example.dalyoko.data.budget.UsageParser.parse(deepObj)
            assertEquals(null, parsed)
        }
        assertEquals("UsageParser 超深嵌套不得泄漏 StackOverflowError：$errUsage", null, errUsage)

        val errCond = onWorker {
            try {
                decodeAcceptanceConditionStrict(deepObj)
            } catch (e: IllegalArgumentException) {
                // expected contract
            }
        }
        assertEquals("decodeAcceptanceConditionStrict 超深嵌套只抛契约 IllegalArgumentException：$errCond", null, errCond)
        // Lenient non-throwing wrappers must return empty/Invalid without throwing Error.
        for (lenientName in listOf("decodeAttachmentStamps", "decodeToolCalls")) {
            val err = onWorker {
                if (lenientName == "decodeAttachmentStamps") {
                    assertEquals(emptyList<Any>(), decodeAttachmentStamps(deepArray))
                } else {
                    assertTrue(decodeToolCalls(deepArray).isEmpty())
                }
            }
            assertEquals("$lenientName 宽松包装器对超深输入应安全返回空集合而不抛异常：$err", null, err)
        }
        val errScope = onWorker {
            val r = ScheduledTaskPayloadCodec.parseToolScope(deepArray)
            assertTrue("超深嵌套工具组 JSON 必须判 Invalid", r is ToolScope.Invalid)
        }
        assertEquals("parseToolScope 超深嵌套不得抛 StackOverflowError：$errScope", null, errScope)

        val errObj = onWorker {
            val r = ScheduledTaskPayloadCodec.parseToolScope(deepObj)
            assertTrue(r is ToolScope.Invalid)
        }
        assertEquals("超深嵌套对象不得抛 StackOverflowError：$errObj", null, errObj)

        val errMixed = onWorker {
            val r = ScheduledTaskPayloadCodec.parseToolScope(deepMixed)
            assertTrue(r is ToolScope.Invalid)
        }
        assertEquals("未闭合超深混合嵌套不得抛 StackOverflowError：$errMixed", null, errMixed)
    }

    @Test
    fun randomizedMutatedAndTruncatedJsonOnlyThrowsContractIllegalArgument() {
        val rng = Random(2026122802L)
        val seeds = listOf(
            """[{"index":0,"baseStartLine":0,"removedCount":1,"oldText":"a","newText":"b","oldLines":["a"],"newLines":["b"]}]""",
            """[{"id":"att-1","fileName":"a.pdf","sizeBytes":12,"isImage":false}]""",
            """["workspace_files","planning"]""",
            """{"requiredSubstrings":["催化剂"],"minChars":10}""",
        )
        val alphabet = charArrayOf('[', ']', '{', '}', '"', '\\', ',', ':', '0', '-', 'a', ' ', '\n', '中')
        var totalCases = 0
        var acceptedValid = 0
        for (s in seeds) {
            repeat(1_000) { iter ->
                totalCases++
                val mut = StringBuilder(s)
                when (rng.nextInt(4)) {
                    0 -> mut.setLength(rng.nextInt(s.length + 1)) // truncation
                    1 -> {
                        val pos = rng.nextInt(mut.length.coerceAtLeast(1)).coerceAtMost(mut.length)
                        val insert = String(CharArray(rng.nextInt(6)) { alphabet[rng.nextInt(alphabet.size)] })
                        mut.insert(pos, insert)
                    }
                    2 -> {
                        val pos = rng.nextInt(mut.length)
                        mut.setCharAt(pos, alphabet[rng.nextInt(alphabet.size)])
                    }
                    else -> repeat(50) { mut.append(alphabet[rng.nextInt(alphabet.size)]) }
                }
                val input = mut.toString()
                val err = onWorker {
                    // Segment decoder strict: either returns valid List or throws IllegalArgumentException ONLY.
                    try {
                        TrialSegmentCodec.decode(input)
                    } catch (e: IllegalArgumentException) {
                        assertTrue(e.message.orEmpty().isNotBlank())
                    }
                }
                assertEquals("TrialSegmentCodec 模糊变异第 $iter 例 ($input) 泄漏非契约异常：$err", null, err)

                val errStamps = onWorker {
                    try {
                        decodeAttachmentStampsOrThrow(input)
                        acceptedValid++
                    } catch (e: IllegalArgumentException) {
                        // contract OK
                    }
                }
                assertEquals("decodeAttachmentStampsOrThrow 泄漏非契约异常：$errStamps on $input", null, errStamps)

                val errTool = onWorker {
                    try {
                        com.example.dalyoko.data.local.decodeToolCallsStrict(input)
                    } catch (e: IllegalArgumentException) {
                        // contract OK
                    }
                }
                assertEquals("decodeToolCallsStrict 泄漏非契约异常：$errTool on $input", null, errTool)

                val errSched = onWorker {
                    ScheduledTaskPayloadCodec.parseAttachmentRefsStrict(input)
                }
                assertTrue("ScheduledTaskPayloadCodec.parseAttachmentRefsStrict 泄漏异常 $errSched on $input",
                    errSched == null || errSched is IllegalArgumentException)

                val errScope = onWorker {
                    val r = ScheduledTaskPayloadCodec.parseToolScope(input)
                    assertTrue(r is ToolScope.Invalid || r is ToolScope.Unrestricted || r is ToolScope.Restricted)
                }
                assertEquals("parseToolScope 不应抛异常：$errScope on $input", null, errScope)
            }
        }
        println("FUZZ_JSON totalMutatedCases=$totalCases perCodec assertions completed cleanly")
    }
}
