package com.vinext.voice.ota

import com.vinext.voice.NativeVoiceCore
import com.vinext.voice.TestIo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

/**
 * Data-Only OTA, including the failures that matter: a corrupt download, an
 * over-limit DSP seed, a manifest that offers code, a forbidden signature, and
 * no network at all. Every one of them must leave the phone with working data —
 * the bundled registry — and none of them may keep a half-installed generation.
 *
 * The updater takes its network, clock and signature verifier as parameters, so
 * all of this runs on a JVM with no Android framework and no .so.
 */
class OtaContentUpdaterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val registryBytes = TestIo.asset("voices/registry.json").readBytes()
    private val packBytes = TestIo.repoFile("voices/packs/pack_1.json").readBytes()

    /** Everything the updater may ask for, keyed by URL. */
    private val network = LinkedHashMap<String, ByteArray>()

    /** Payload presented with a valid certificate, when a test wants one. */
    private var verdict = NativeVoiceCore.PatchVerdict.VALID

    private fun sha(data: ByteArray) = OtaContentUpdater.sha256(data)

    private fun manifest(vararg files: JSONObject): ByteArray =
        JSONObject()
            .put("schema", OtaManifest.SCHEMA)
            .put("files", org.json.JSONArray(files.toList()))
            .toString().toByteArray()

    private fun entry(path: String, data: ByteArray, kind: String = kindOf(path)) =
        JSONObject()
            .put("path", path)
            .put("kind", kind)
            .put("bytes", data.size.toLong())
            .put("sha256", sha(data))

    private fun kindOf(path: String) = when {
        path == "voices/registry.json" -> "registry"
        path.startsWith("voices/packs/") -> "pack"
        else -> "dictionary"
    }

    /** A registry with one seed changed; the real one is 87 voices. */
    private fun badPack(id: String = "pack_1", pitch: Double? = null): ByteArray {
        val doc = JSONObject(packBytes.decodeToString())
        val voices = doc.getJSONArray("voices")
        val first = voices.getJSONObject(0)
        val dsp = first.optJSONObject("dsp") ?: JSONObject()
        if (pitch != null) dsp.put("pitch_st", pitch)
        first.put("dsp", dsp)
        voices.put(0, first)
        doc.put("voices", voices)
        doc.put("id", id)
        return doc.toString().toByteArray()
    }

    private fun updater(now: Long = 0L, bundled: Boolean = true): OtaContentUpdater =
        OtaContentUpdater(
            root = tmp.root,
            fetch = { url -> network[url] },
            verify = { _, _, _ -> verdict },
            bundled = { path -> if (bundled && path.endsWith("registry.json")) registryBytes else null },
            clock = { now },
            decode64 = { text -> Base64.getDecoder().decode(text) },
        )

    private fun serve(registry: ByteArray = registryBytes, pack: ByteArray = packBytes) {
        network[OtaContentUpdater.MANIFEST_URL] = manifest(
            entry("voices/registry.json", registry),
            entry("voices/packs/pack_1.json", pack),
        )
        network[OtaContentUpdater.fileUrl("voices/registry.json")] = registry
        network[OtaContentUpdater.fileUrl("voices/packs/pack_1.json")] = pack
    }

    @Test
    fun aGoodUpdateInstallsAndServesTheNewRegistry() {
        serve()
        val ota = updater()
        val result = ota.update()
        assertEquals(result.message, OtaContentUpdater.Outcome.UPDATED, result.outcome)
        assertEquals(2, result.files)
        assertTrue(ota.installed())
        assertTrue(ota.registryFile().isFile)
        assertEquals(sha(registryBytes), sha(ota.registryFile().readBytes()))
        assertTrue(ota.packFile("pack_1.json").isFile)
        // The generation on disk is the one the app reads, not a copy.
        assertTrue(ota.registryFile().path.contains("ota_voices/current"))
    }

    @Test
    fun theSecondCheckInsideSixHoursIsSkipped() {
        serve()
        val now = 1_000_000L
        val ota = updater(now = now)
        assertEquals(OtaContentUpdater.Outcome.UPDATED, ota.update().outcome)
        val again = ota.update(now = now + 60_000)
        assertEquals(OtaContentUpdater.Outcome.SKIPPED, again.outcome)
        assertTrue(again.ok)
        // The Settings button forces a check regardless of the window.
        assertEquals(OtaContentUpdater.Outcome.UPDATED, ota.update(force = true, now = now + 60_000).outcome)
        // After six hours the automatic check runs again.
        // The window runs from the last check, and the forced one above was
        // a check: six hours later counts from there.
        assertEquals(OtaContentUpdater.Outcome.UPDATED,
            ota.update(now = now + 60_000 + OtaContentUpdater.WINDOW_MS + 1).outcome)
    }

    @Test
    fun noNetworkLeavesTheBundledDataInCharge() {
        val ota = updater()
        val result = ota.update()
        assertEquals(OtaContentUpdater.Outcome.OFFLINE, result.outcome)
        assertFalse(ota.installed())
        assertEquals(sha(registryBytes), sha(ota.registryFile().readBytes()))
    }

    @Test
    fun aTruncatedDownloadIsRejectedAndNothingIsInstalled() {
        serve()
        val truncated = registryBytes.copyOf(registryBytes.size / 2)
        network[OtaContentUpdater.fileUrl("voices/registry.json")] = truncated
        val ota = updater()
        val result = ota.update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertFalse(ota.installed())
        assertFalse("staging is deleted", File(File(tmp.root, "ota_voices"), "staging").exists())
        assertEquals(sha(registryBytes), sha(ota.registryFile().readBytes()))
    }

    @Test
    fun aHashMismatchIsRejected() {
        serve()
        // A payload that keeps its size but not its hash.
        val tampered = registryBytes.copyOf()
        tampered[tampered.size - 2] = (tampered[tampered.size - 2].toInt() xor 0x01).toByte()
        network[OtaContentUpdater.fileUrl("voices/registry.json")] = tampered
        val result = updater().update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertTrue(result.message.contains("SHA-256"))
    }

    @Test
    fun badJsonIsRejected() {
        val nonsense = "{not json".toByteArray()
        serve(registry = nonsense)
        val ota = updater()
        val result = ota.update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertFalse(ota.installed())
    }

    @Test
    fun aRegistryWithoutItsDefaultsIsRejected() {
        val doc = JSONObject(registryBytes.decodeToString())
        doc.remove("defaults")
        val broken = doc.toString().toByteArray()
        serve(registry = broken)
        val result = updater().update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertTrue(result.message.contains("defaults") || result.message.contains("lỗi"))
    }

    @Test
    fun aPackSeedOutsideSafeDspLimitsIsRejected() {
        // pitch_st is clamped to ±6 semitones by VoiceDsp; 24 is an attack.
        serve(pack = badPack(pitch = 24.0))
        val ota = updater()
        val result = ota.update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertTrue(result.message, result.message.contains("SAFE_DSP_LIMITS") || result.message.contains("lỗi"))
        assertFalse(ota.installed())
    }

    @Test
    fun aPackThatRenamesItselfIsRejected() {
        serve(pack = badPack(id = "pack_99"))
        assertEquals(OtaContentUpdater.Outcome.REJECTED, updater().update().outcome)
    }

    @Test
    fun aManifestThatOffersCodeIsRejectedBeforeAnyDownload() {
        val library = byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 1, 2, 3)
        network[OtaContentUpdater.MANIFEST_URL] = manifest(
            entry("voices/registry.json", registryBytes),
            entry("lib/arm64-v8a/libevil.so", library),
        )
        val result = updater().update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertTrue(result.message.contains("executable") || result.message.contains("app"))
        assertFalse(File(tmp.root, "ota_voices/current").exists())
    }

    @Test
    fun aDexInsideAJsonNameIsCaughtByItsMagicBytes() {
        val dex = byteArrayOf(0x64, 0x65, 0x78, 0x0A, 0, 0, 0, 0)
        network[OtaContentUpdater.MANIFEST_URL] = manifest(
            entry("voices/registry.json", registryBytes),
            entry("voices/packs/pack_1.json", dex),
        )
        network[OtaContentUpdater.fileUrl("voices/registry.json")] = registryBytes
        network[OtaContentUpdater.fileUrl("voices/packs/pack_1.json")] = dex
        val result = updater().update()
        assertEquals(OtaContentUpdater.Outcome.REJECTED, result.outcome)
        assertTrue(result.message, result.message.contains("executable") || result.message.contains("lỗi"))
    }

    @Test
    fun aDictionaryDeltaNeedsAValidCertificate() {
        val delta = """{"dictionary":{"AI":"ây ai"}}""".toByteArray()
        val file = entry("voices/dictionary.vndelta", delta).put(
            "cert", Base64.getEncoder().encodeToString(ByteArray(64) { 7 }),
        ).put("public_key", "ab".repeat(32))
        network[OtaContentUpdater.MANIFEST_URL] = manifest(
            entry("voices/registry.json", registryBytes), file,
        )
        network[OtaContentUpdater.fileUrl("voices/registry.json")] = registryBytes
        network[OtaContentUpdater.fileUrl("voices/dictionary.vndelta")] = delta

        verdict = NativeVoiceCore.PatchVerdict.VALID
        val ota = updater()
        assertEquals(OtaContentUpdater.Outcome.UPDATED, ota.update().outcome)
        assertTrue(File(File(tmp.root, "ota_voices/current"), "dictionary.vndelta").isFile)

        // Start each failing case from "nothing installed", or the up-to-date
        // shortcut would answer before the signature is even looked at.
        ota.resetToBundled()

        // Without the native core there is no way to check a signature.
        val fresh = OtaContentUpdater(
            root = tmp.root,
            fetch = { url -> network[url] },
            verify = { _, _, _ -> NativeVoiceCore.PatchVerdict.UNAVAILABLE },
            clock = { 0L },
            decode64 = { Base64.getDecoder().decode(it) },
        )
        assertEquals(OtaContentUpdater.Outcome.REJECTED, fresh.update(force = true).outcome)

        val invalid = OtaContentUpdater(
            root = tmp.root,
            fetch = { url -> network[url] },
            verify = { _, _, _ -> NativeVoiceCore.PatchVerdict.INVALID },
            clock = { 0L },
            decode64 = { Base64.getDecoder().decode(it) },
        )
        assertEquals(OtaContentUpdater.Outcome.REJECTED, invalid.update(force = true).outcome)
        assertFalse(File(File(tmp.root, "ota_voices"), "current").exists())
    }

    @Test
    fun aFailedUpdateKeepsThePreviousGeneration() {
        serve()
        val ota = updater()
        assertEquals(OtaContentUpdater.Outcome.UPDATED, ota.update().outcome)
        val installed = ota.registryFile().readBytes()

        // Next round offers a broken pack: the installed data must survive.
        serve(pack = badPack(pitch = 9.5))
        network[OtaContentUpdater.MANIFEST_URL] = manifest(
            entry("voices/registry.json", registryBytes),
            entry("voices/packs/pack_1.json", badPack(pitch = 9.5)),
        )
        val second = ota.update(force = true)
        assertEquals(OtaContentUpdater.Outcome.REJECTED, second.outcome)
        assertTrue("the earlier generation is still live", ota.installed())
        assertEquals(sha(installed), sha(ota.registryFile().readBytes()))
    }

    @Test
    fun resetToBundledRemovesTheGeneration() {
        serve()
        val ota = updater()
        assertEquals(OtaContentUpdater.Outcome.UPDATED, ota.update().outcome)
        assertTrue(ota.resetToBundled())
        assertFalse(ota.installed())
        // The bundled copy answers again.
        assertNotNull(ota.registryFile())
        assertEquals(sha(registryBytes), sha(ota.registryFile().readBytes()))
    }
}
