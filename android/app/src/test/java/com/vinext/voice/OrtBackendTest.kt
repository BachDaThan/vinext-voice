package com.vinext.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Disaster #3 — a device without NNAPI/NPU must fall back to CPU without
 * crashing. The provider decision is pure logic (tested exhaustively);
 * [OrtBackend.probeNnapi] must return false — never throw — when the
 * runtime cannot provide NNAPI (which is exactly the situation on a JVM
 * unit test and on NNAPI-less devices alike).
 */
class OrtBackendTest {

    @Test
    fun selectPrefersNnapiWhenAvailable() {
        assertEquals(OrtBackend.Provider.NNAPI, OrtBackend.select(nnapiAvailable = true))
    }

    @Test
    fun selectFallsBackToCpuWhenNnapiMissing() {
        assertEquals(OrtBackend.Provider.CPU, OrtBackend.select(nnapiAvailable = false))
    }

    @Test
    fun forceCpuOverridesEverything() {
        assertEquals(
            OrtBackend.Provider.CPU,
            OrtBackend.select(nnapiAvailable = true, forceCpu = true),
        )
    }

    @Test
    fun probeNeverThrowsOnDeviceWithoutNnapi() {
        // On the JVM there is no NNAPI native runtime — this is precisely
        // the disaster-3 environment: the probe must degrade to `false`.
        val available = try {
            OrtBackend.probeNnapi()
        } catch (t: Throwable) {
            throw AssertionError("probeNnapi must never throw", t)
        }
        // Either outcome is legal depending on the host; the contract is
        // "returns, does not throw". On JVM CI it is always false.
        if (!java.io.File("/system/lib64").exists()) {
            assertFalse("plain JVM host has no NNAPI", available)
        }
    }

    @Test
    fun acceleratedCandidatesAlwaysEndAtCpu() {
        assertEquals(
            listOf(OrtBackend.Provider.NNAPI, OrtBackend.Provider.CPU),
            OrtBackend.providersFor(27, listOf("arm64-v8a"), quantized = true),
        )
        assertEquals(
            listOf(OrtBackend.Provider.CPU),
            OrtBackend.providersFor(26, listOf("arm64-v8a"), quantized = true),
        )
        assertEquals(
            listOf(OrtBackend.Provider.CPU),
            OrtBackend.providersFor(35, listOf("x86_64"), quantized = true),
        )
        assertEquals(
            listOf(OrtBackend.Provider.CPU),
            OrtBackend.providersFor(35, listOf("arm64-v8a"), quantized = false),
        )
    }

    @Test
    fun xnnpackIsAnExplicitFloatGraphOptIn() {
        assertEquals(
            listOf(OrtBackend.Provider.XNNPACK, OrtBackend.Provider.NNAPI, OrtBackend.Provider.CPU),
            OrtBackend.providersFor(35, listOf("arm64-v8a"), quantized = false, useXnnpack = true),
        )
        assertEquals(
            listOf(OrtBackend.Provider.XNNPACK, OrtBackend.Provider.CPU),
            OrtBackend.providersFor(26, listOf("arm64-v8a"), quantized = false, useXnnpack = true),
        )
        assertEquals(
            listOf(OrtBackend.Provider.NNAPI, OrtBackend.Provider.CPU),
            OrtBackend.providersFor(35, listOf("arm64-v8a"), quantized = true, useXnnpack = true),
        )
    }

    @Test
    fun configForNeverThrows() {
        val cfg = OrtBackend.configFor(forceCpu = true)
        assertEquals(OrtBackend.Provider.CPU, cfg.provider)
        assertTrue(cfg.intraOpThreads >= 1)
    }
}
