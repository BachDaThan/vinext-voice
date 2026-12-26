package com.vinext.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.TimeUnit
import java.net.URL

/**
 * Disaster #2 (delete while in use) and disaster #4 (banned license) —
 * the Kotlin side of the hidden edge suite. Real files on disk, real
 * file:// downloads, real threads blocking on the delete contract.
 */
class ModelStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock fails this test in 90 s and prints the stuck thread. */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

    private fun fileUrl(file: File): String = file.toURI().toURL().toString()

    private fun payload(name: String, bytes: ByteArray): File =
        tmp.newFile(name).also { it.writeBytes(bytes) }

    private fun spec(
        id: String = "piper-vi",
        license: String = "Apache-2.0",
        files: List<ModelStore.FileSpec>,
    ) = ModelStore.EngineSpec(
        id = id, license = license, repoId = "test/$id", files = files,
    )

    // ------------------------------------------------------ disaster #4

    @Test
    fun licenseGuardBlocksBannedPackageBeforeAnyDiskUse() {
        val store = ModelStore(File(tmp.root, "models"))
        try {
            store.register(
                spec(
                    id = "evil", license = "CC-BY-NC-4.0",
                    files = listOf(ModelStore.FileSpec("m.onnx", "http://invalid/never")),
                ),
            )
            fail("banned license must raise")
        } catch (e: ModelStore.StoreException) {
            assertTrue(e.message!!.contains("license guard"))
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("evil"))
        assertFalse(File(tmp.root, "models").exists())
    }

    @Test
    fun unknownLicenseAlsoRejected() {
        val store = ModelStore(File(tmp.root, "models"))
        try {
            store.register(
                spec(
                    id = "weird", license = "MyCustom-1.0",
                    files = listOf(ModelStore.FileSpec("m.onnx", "http://invalid/never")),
                ),
            )
            fail("unknown license must raise")
        } catch (e: ModelStore.StoreException) {
            assertTrue(e.message!!.contains("banned/unknown"))
        }
    }

    // -------------------------------------------------------- download

    @Test
    fun brokenDownloadKeepsTheFilesThatAreComplete() {
        fun sha(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val first = ByteArray(5000) { (it * 7).toByte() }
        val second = ByteArray(3000) { (it * 3).toByte() }
        val source = payload("a.bin", first)
        val missing = File(tmp.root, "b.bin")
        val files = listOf(
            ModelStore.FileSpec("a.onnx", fileUrl(source), sha(first), 5000),
            ModelStore.FileSpec("b.onnx", fileUrl(missing), sha(second), 3000),
        )
        val root = File(tmp.root, "models")
        ModelStore(root).apply {
            register(spec(files = files))
            try {
                download("piper-vi")
                fail("the second file is not there")
            } catch (e: java.io.IOException) {
                assertEquals(ModelStore.State.NOT_DOWNLOADED, state("piper-vi"))
            }
        }

        // The app restarts, the network is back, and the first file is not fetched again.
        source.delete()
        missing.writeBytes(second)
        val store = ModelStore(root).apply { register(spec(files = files)) }
        var last = 0L to 0L
        store.download("piper-vi") { done, total -> last = done to total }
        assertEquals(ModelStore.State.READY, store.state("piper-vi"))
        assertEquals(8000L to 8000L, last)
        assertTrue(first.contentEquals(File(store.dirFor("piper-vi"), "a.onnx").readBytes()))
    }

    @Test
    fun damagedFileIsFetchedAgain() {
        val good = ByteArray(4000) { it.toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(good).joinToString("") { "%02x".format(it) }
        val store = ModelStore(File(tmp.root, "models"))
        store.register(spec(files = listOf(ModelStore.FileSpec("a.onnx", fileUrl(payload("a.bin", good)), sha, 4000))))
        val dest = File(store.dirFor("piper-vi"), "a.onnx")
        dest.parentFile!!.mkdirs()
        dest.writeBytes(ByteArray(4000))
        store.download("piper-vi")
        assertTrue(good.contentEquals(dest.readBytes()))
    }

    @Test
    fun downloadFileStreamsWithShaVerifyAndAtomicRename() {
        val store = ModelStore(File(tmp.root, "models"))
        val body = ByteArray(200_000) { (it % 251).toByte() }
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(body).joinToString("") { "%02x".format(it) }
        val src = payload("nano.onnx", body)

        store.register(
            spec(
                files = listOf(
                    ModelStore.FileSpec("nano.onnx", fileUrl(src), sha256 = sha),
                ),
            ),
        )
        val progress = ArrayList<Pair<Long, Long>>()
        store.download("piper-vi") { d, t -> progress.add(d to t) }

        assertEquals(ModelStore.State.READY, store.state("piper-vi"))
        assertEquals(body.size.toLong(), store.sizeBytes("piper-vi"))
        assertTrue("progress reported", progress.isNotEmpty())
        assertEquals(body.size.toLong(), progress.last().first)
        // no .part leftovers
        val dir = File(tmp.root, "models/piper-vi")
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test
    fun shaMismatchRollsBackToNotDownloaded() {
        val store = ModelStore(File(tmp.root, "models"))
        val src = payload("bad.onnx", byteArrayOf(1, 2, 3))
        store.register(
            spec(
                files = listOf(
                    ModelStore.FileSpec(
                        "bad.onnx", fileUrl(src),
                        sha256 = "00".repeat(32),
                    ),
                ),
            ),
        )
        try {
            store.download("piper-vi")
            fail("sha mismatch must raise")
        } catch (e: ModelStore.StoreException) {
            assertTrue(e.message!!.contains("SHA-256 mismatch"))
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("piper-vi"))
    }

    // ---------------------------------------------------- disaster #2

    @Test
    fun deleteWhileInUseBlocksUntilReleaseThenWipes() {
        val store = ModelStore(File(tmp.root, "models"), deleteWaitMs = 4_000)
        val body = ByteArray(1024) { 7 }
        val src = payload("u.onnx", body)
        store.register(
            spec(files = listOf(ModelStore.FileSpec("u.onnx", fileUrl(src)))),
        )
        store.download("piper-vi")
        assertEquals(ModelStore.State.READY, store.state("piper-vi"))

        // service takes a session (playback started)
        assertTrue(store.acquire("piper-vi"))
        assertEquals(ModelStore.State.IN_USE, store.state("piper-vi"))

        // user taps "Gỡ / Xóa dữ liệu" DURING playback
        var deleted: Boolean? = null
        val t = Thread {
            deleted = store.delete("piper-vi")
        }
        t.start()
        Thread.sleep(150)
        // delete must be waiting, not yanking files from the session
        assertNull("delete should still be blocked", deleted)
        assertTrue(File(tmp.root, "models/piper-vi/u.onnx").exists())
        assertEquals(ModelStore.State.DELETING, store.state("piper-vi"))

        // playback finishes -> the wipe completes
        store.release("piper-vi")
        t.join(5_000)
        assertEquals(true, deleted)
        assertFalse(File(tmp.root, "models/piper-vi").exists())
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("piper-vi"))
    }

    @Test
    fun deleteWhenIdleWipesImmediately() {
        val store = ModelStore(File(tmp.root, "models"))
        val src = payload("i.onnx", byteArrayOf(9))
        store.register(spec(files = listOf(ModelStore.FileSpec("i.onnx", fileUrl(src)))))
        store.download("piper-vi")
        assertTrue(store.delete("piper-vi"))
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("piper-vi"))
        assertFalse(File(tmp.root, "models/piper-vi").exists())
    }

    @Test
    fun doubleAcquireNeedsMatchingReleases() {
        val store = ModelStore(File(tmp.root, "models"))
        val src = payload("d.onnx", byteArrayOf(4))
        store.register(spec(files = listOf(ModelStore.FileSpec("d.onnx", fileUrl(src)))))
        store.download("piper-vi")
        assertTrue(store.acquire("piper-vi"))
        assertTrue(store.acquire("piper-vi"))
        assertFalse("busy: second delete must not wipe", store.delete("piper-vi"))
        store.release("piper-vi")
        assertFalse("still one user", store.delete("piper-vi"))
        store.release("piper-vi")
        assertTrue(store.delete("piper-vi"))
    }

    @Test
    fun rapidDownloadDeleteCyclesWhileSpeaking() {
        // Disaster 2, pack flavour: download -> speak -> delete -> repeat,
        // three times in a row on the same package id.
        val store = ModelStore(File(tmp.root, "models"), deleteWaitMs = 4_000)
        val src = payload("cycle.bin", ByteArray(4096) { (it % 17).toByte() })
        store.register(
            spec(files = listOf(ModelStore.FileSpec("cycle.bin", fileUrl(src)))),
        )
        for (cycle in 1..3) {
            store.download("piper-vi")
            assertEquals("cycle $cycle ready",
                ModelStore.State.READY, store.state("piper-vi"))
            assertTrue("cycle $cycle acquire", store.acquire("piper-vi"))

            var deleted: Boolean? = null
            val t = Thread { deleted = store.delete("piper-vi") }
            t.start()
            Thread.sleep(80)
            assertNull("cycle $cycle delete blocked while in use", deleted)
            assertTrue(File(tmp.root, "models/piper-vi/cycle.bin").exists())

            store.release("piper-vi")
            t.join(5_000)
            assertEquals("cycle $cycle deleted", true, deleted)
            assertEquals("cycle $cycle reset",
                ModelStore.State.NOT_DOWNLOADED, store.state("piper-vi"))
        }
    }

    // ------------------------------------------------------------- LRU

    @Test
    fun lruTouchClosesEvictedResources() {
        val store = ModelStore(File(tmp.root, "models"))
        val closed = ArrayList<String>()
        val count = ModelStore.LRU_MAX_ENTRIES + 1
        for (i in 0 until count) {
            store.touch("e$i", Any()) { closed.add("e$i") }
        }
        // inserting the 9th evicts the oldest (e0)
        assertEquals(listOf("e0"), closed)
        assertNull(store.lruGet("e0"))
        assertEquals(ModelStore.LRU_MAX_ENTRIES, store.lruSize())
    }

    @Test
    fun lruEvictAllClosesEverything() {
        val store = ModelStore(File(tmp.root, "models"))
        val closed = ArrayList<String>()
        store.touch("a", Any()) { closed.add("a") }
        store.touch("b", Any()) { closed.add("b") }
        store.evict(null)
        assertEquals(setOf("a", "b"), closed.toSet())
        assertEquals(0, store.lruSize())
    }

    // -------------------------------------------------------- persistence

    @Test
    fun downloadedPackageSurvivesARestart() {
        val root = File(tmp.root, "models")
        val file = payload("weights.bin", ByteArray(5000) { 3 })
        ModelStore(root).apply {
            register(spec(files = listOf(ModelStore.FileSpec("m.onnx", fileUrl(file)))))
            download("piper-vi")
        }

        val restarted = ModelStore(root)
        assertEquals(ModelStore.State.READY, restarted.state("piper-vi"))
        assertEquals(5000L, restarted.sizeBytes("piper-vi"))
        assertTrue(restarted.acquire("piper-vi"))
        restarted.release("piper-vi")
        assertTrue(restarted.delete("piper-vi"))
        assertEquals(ModelStore.State.NOT_DOWNLOADED, ModelStore(root).state("piper-vi"))
    }

    @Test
    fun damagedPackageIsNotRestored() {
        val root = File(tmp.root, "models")
        val file = payload("weights2.bin", ByteArray(5000))
        ModelStore(root).apply {
            register(spec(files = listOf(ModelStore.FileSpec("m.onnx", fileUrl(file)))))
            download("piper-vi")
        }
        File(root, "piper-vi/m.onnx").writeBytes(ByteArray(100))
        assertEquals(ModelStore.State.NOT_DOWNLOADED, ModelStore(root).state("piper-vi"))
    }

    @Test
    fun truncatedDownloadIsRejected() {
        val store = ModelStore(File(tmp.root, "models"))
        val file = payload("weights3.bin", ByteArray(100))
        store.register(
            spec(files = listOf(ModelStore.FileSpec("m.onnx", fileUrl(file), size = 5000))),
        )
        try {
            store.download("piper-vi")
            fail("a short file must raise")
        } catch (e: ModelStore.StoreException) {
            assertTrue(e.message!!.contains("100 of 5000"))
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("piper-vi"))
    }

    /** Serves [bytes] over HTTP, all but the first 1000 only after [go]. */
    private fun slowServer(bytes: ByteArray, go: java.util.concurrent.CountDownLatch): java.net.ServerSocket {
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress())
        Thread {
            while (true) {
                val socket = try { server.accept() } catch (_: java.io.IOException) { return@Thread }
                Thread {
                    try {
                        socket.use {
                            val lines = it.getInputStream().bufferedReader()
                            while (lines.readLine().orEmpty().isNotEmpty()) Unit
                            val out = it.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(bytes, 0, 1000)
                            out.flush()
                            go.await()
                            out.write(bytes, 1000, bytes.size - 1000)
                        }
                    } catch (_: java.io.IOException) {
                        // the client went away
                    }
                }.start()
            }
        }.start()
        return server
    }

    @Test
    fun deleteStopsARunningDownloadAndLeavesNothing() {
        val go = java.util.concurrent.CountDownLatch(1)
        val bytes = ByteArray(300_000) { it.toByte() }
        slowServer(bytes, go).use { server ->
            val store = ModelStore(File(tmp.root, "m"), deleteWaitMs = 200)
            store.register(
                ModelStore.EngineSpec(
                    "slow", "MIT", "t",
                    listOf(ModelStore.FileSpec("a.bin", "http://127.0.0.1:${server.localPort}/a.bin")),
                ),
            )
            var error: Throwable? = null
            val download = Thread { try { store.download("slow") } catch (t: Throwable) { error = t } }.apply { start() }
            while (store.progress("slow").first == 0L) Thread.sleep(2)

            assertFalse("the server hangs, so the wipe has to wait", store.delete("slow"))
            assertEquals(ModelStore.State.DELETING, store.state("slow"))
            assertFalse("a second tap waits too", store.delete("slow"))
            go.countDown()
            download.join(10_000)
            assertTrue("$error", error is ModelStore.CancelledException)
            assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("slow"))
            assertFalse(store.dirFor("slow").exists())

            store.download("slow")
            assertArrayEquals(bytes, File(store.dirFor("slow"), "a.bin").readBytes())
        }
    }

    @Test
    fun twoRemovalsNeverHitANewDownload() {
        val store = ModelStore(File(tmp.root, "m2"))
        val source = payload("p.bin", ByteArray(20_000) { 3 })
        store.register(ModelStore.EngineSpec("p", "MIT", "t", listOf(ModelStore.FileSpec("p.bin", fileUrl(source)))))
        repeat(200) {
            store.download("p")
            val before = store.version
            val removers = List(3) { Thread { store.delete("p") }.apply { start() } }
            // Comes back as soon as the first removal is through.
            while (store.version == before) Thread.yield()
            while (store.state("p") != ModelStore.State.READY) {
                try { store.download("p") } catch (_: ModelStore.StoreException) { Thread.yield() }
                if (store.state("p") == ModelStore.State.READY) break
            }
            removers.forEach { it.join() }
            val left = File(store.dirFor("p"), "p.bin")
            if (store.state("p") == ModelStore.State.READY) assertEquals("round $it", 20_000L, left.length())
            else assertFalse("round $it", left.exists())
        }
    }
}
