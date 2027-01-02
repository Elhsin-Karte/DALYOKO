package com.example.dalyoko.harness

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolSignatureCanonicalRedTest {
    private val q = 34.toChar()

    @Test
    fun c22DepthOverGuardLimitFallsBackToRawWithoutDeepCanonicalization() {
        val innerObj = "{${q}z${q}:1,${q}a${q}:2}"
        val raw = "[".repeat(64) + innerObj + "]".repeat(64)
        assertEquals(
            "depth 65 exceeds JsonDepthGuard 64 limit and must fall back to raw text without re-sorting",
            raw, canonicalToolArgumentsSignature(raw),
        )
    }

    @Test
    fun c22VeryDeeplyNestedArgumentsAvoidDeepRecursionAndReturnFallback() {
        val innerObj = "{${q}m${q}:9,${q}b${q}:8}"
        val raw = "[".repeat(500) + innerObj + "]".repeat(500)
        assertEquals("depth 501 must be handled linearly by depth guard and return raw fallback", raw, canonicalToolArgumentsSignature(raw))

        val objDepth = "{${q}a${q}:".repeat(100) + "1" + "}".repeat(100)
        assertEquals(objDepth, canonicalToolArgumentsSignature(objDepth))
    }

    @Test
    fun c22NumericallyEquivalentToolArgumentsProduceIdenticalLoopSignature() {
        val s1 = canonicalToolArgumentsSignature("{${q}ratio${q}:1,${q}limit${q}:100}")
        val s2 = canonicalToolArgumentsSignature("{${q}ratio${q}:1.0,${q}limit${q}:1e2}")
        assertEquals("1 and 1.0 must canonicalize identically; 100 and 1e2 must canonicalize identically", s1, s2)

        assertEquals("{${q}p${q}:1.5}", canonicalToolArgumentsSignature("{${q}p${q}:1.50}"))
        val strOne = canonicalToolArgumentsSignature("{${q}v${q}:${q}1${q}}")
        val numOne = canonicalToolArgumentsSignature("{${q}v${q}:1}")
        assertNotEquals("string number and numeric literal must remain distinct signatures", strOne, numOne)
    }

    @Test
    fun c22KeySortingArrayOrderAndMalformedFallbackPositiveControl() {
        assertEquals("{${q}a${q}:1,${q}b${q}:2}", canonicalToolArgumentsSignature("{${q}b${q}:2,${q}a${q}:1}"))
        val nestedIn = "{${q}z${q}:{${q}b${q}:2,${q}a${q}:1},${q}y${q}:[{${q}d${q}:4,${q}c${q}:3}]}"
        val nestedExpected = "{${q}y${q}:[{${q}c${q}:3,${q}d${q}:4}],${q}z${q}:{${q}a${q}:1,${q}b${q}:2}}"
        assertEquals(nestedExpected, canonicalToolArgumentsSignature(nestedIn))
        assertEquals("{invalid json", canonicalToolArgumentsSignature("{invalid json"))
        assertEquals("{}", canonicalToolArgumentsSignature("   "))
        assertEquals("{${q}b${q}:true,${q}n${q}:null}", canonicalToolArgumentsSignature("{${q}b${q}:true,${q}n${q}:null}"))
        assertTrue(nestedExpected.contains("${q}c${q}:3"))
    }
}
