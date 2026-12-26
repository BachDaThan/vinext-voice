package com.vinext.voice

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.TimeUnit
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Collections

/**
 * Black-Swan #1 (Hạng mục 3): HTTP Range resume under a misbehaving network.
 *
 * A real socket server scripts each disaster: honest 206 resume, a server
 * that ignores Range (200 restart), 416 on a stale .part, a lying
 * Content-Range, a connection dropped mid-body, and bit-flipped bytes.
 * The invariants are fail-closed: corrupt or short data is NEVER renamed
 * into place, a poisoned .part is deleted, a short .part is kept for the
 * next resume, and full SHA-256 is verified before the atomic rename.
 */
class ModelStoreRangeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** A deadlock fails this test in 90 s and prints the stuck thread. */
    @get:Rule
    val hang = Timeout.builder()
        .withTimeout(90, TimeUnit.SECONDS)
        .withLookingForStuckThread(true)
        .build()

    private val payload = ByteArray(200_000) { i -> ((i * 31 + 7) % 251).toByte() }
    private val sha = sha256(payload)

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------ fake HTTP

    private class Response(
        val status: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        /** Send only this many body bytes, then drop the connection. */
        val truncateTo: Int = -1,
    )

    private class FakeHttpServer {
        @Volatile
        var handler: (rangeStart: Long?) -> Response = { Response(500, "unscripted") }

        /** Range starts seen, -1L for "no Range header". */
        val rangeStarts = Collections.synchronizedList(ArrayList<Long>())

        private val server = ServerSocket()
        @Volatile
        private var running = true
        private var thread: Thread? = null

        val port: Int get() = server.localPort

        fun start() {
            server.bind(InetSocketAddress("127.0.0.1", 0))
            thread = Thread({ loop() }, "fake-http").apply { isDaemon = true; start() }
        }

        fun stop() {
            running = false
            try {
                server.close()
            } catch (_: IOException) {
            }
            thread?.interrupt()
        }

        private fun loop() {
            while (running) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                try {
                    handle(socket)
                } catch (_: Throwable) {
                    // A scripted drop looks like this from the server side too.
                } finally {
                    try {
                        socket.close()
                    } catch (_: IOException) {
                    }
                }
            }
        }

        private fun handle(socket: Socket) {
            socket.soTimeout = 10_000
            val input = socket.getInputStream()
            val head = StringBuilder()
            val buf = ByteArray(1024)
            var endAt = -1
            while (endAt < 0) {
                val n = input.read(buf)
                if (n < 0) return
                head.append(String(buf, 0, n, Charsets.ISO_8859_1))
                endAt = head.indexOf("\r\n\r\n")
                if (head.length > 16_384) return
            }
            val rangeStart = Regex("(?im)^Range:\\s*bytes=(\\d+)-").find(head)
                ?.groupValues?.get(1)?.toLongOrNull()
            rangeStarts += rangeStart ?: -1L
            val response = handler(rangeStart)
            val out = socket.getOutputStream()
            val headOut = StringBuilder()
            headOut.append("HTTP/1.1 ${response.status} ${response.reason}\r\n")
            for ((k, v) in response.headers) headOut.append("$k: $v\r\n")
            val body = response.body
            val declared = if (response.truncateTo >= 0) body.size else body.size
            headOut.append("Content-Length: $declared\r\n")
            headOut.append("Connection: close\r\n\r\n")
            out.write(headOut.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(body, 0, if (response.truncateTo >= 0) response.truncateTo else body.size)
            out.flush()
            if (response.truncateTo >= 0) Thread.sleep(50) // let the client drain, then drop
        }
    }

    private lateinit var server: FakeHttpServer

    @Before
    fun setUp() {
        server = FakeHttpServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.stop()
    }

    // -------------------------------------------------------------- helpers

    private fun store(): ModelStore {
        val store = ModelStore(File(tmp.root, "models"))
        store.register(
            ModelStore.EngineSpec(
                id = "range-nano", license = "Apache-2.0", repoId = "test/range-nano",
                files = listOf(
                    ModelStore.FileSpec(
                        name = "m.onnx",
                        url = "http://127.0.0.1:${server.port}/m.onnx",
                        sha256 = sha,
                        size = payload.size.toLong(),
                    ),
                ),
            ),
        )
        return store
    }

    private fun preseedPart(store: ModelStore, bytes: ByteArray) {
        val dir = store.dirFor("range-nano")
        dir.mkdirs()
        File(dir, "m.onnx.part").writeBytes(bytes)
    }

    private fun destFile(store: ModelStore): File = File(store.dirFor("range-nano"), "m.onnx")
    private fun partFile(store: ModelStore): File = File(store.dirFor("range-nano"), "m.onnx.part")

    private fun honestResume(rangeStart: Long?): Response =
        if (rangeStart != null && rangeStart in 0 until payload.size) {
            if (rangeStart == 0L) {
                Response(200, "OK", body = payload)
            } else {
                Response(
                    206, "Partial Content",
                    headers = mapOf(
                        "Content-Range" to "bytes $rangeStart-${payload.size - 1}/${payload.size}",
                    ),
                    body = payload.copyOfRange(rangeStart.toInt(), payload.size),
                )
            }
        } else {
            Response(200, "OK", body = payload)
        }

    // ---------------------------------------------------------------- tests

    @Test
    fun resumesWith206AndVerifiesWholeFileSha() {
        server.handler = ::honestResume
        val store = store()
        val prefix = payload.copyOfRange(0, 50_000)
        preseedPart(store, prefix)
        store.download("range-nano")
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
        assertFalse("part must be renamed away", partFile(store).exists())
        assertEquals(listOf(50_000L), server.rangeStarts.toList())
    }

    @Test
    fun serverIgnoringRangeRestartsFrom200() {
        server.handler = { Response(200, "OK", body = payload) }
        val store = store()
        preseedPart(store, ByteArray(80_000) { 0x5A }) // garbage prefix must be truncated
        store.download("range-nano")
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
        // The client asked to resume; the 200 path restarted cleanly anyway.
        assertEquals(listOf(80_000L), server.rangeStarts.toList())
    }

    @Test
    fun rangeNotSatisfiable416DeletesPartAndRestarts() {
        server.handler = { rangeStart ->
            if (rangeStart != null) {
                Response(416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */${payload.size}"))
            } else {
                Response(200, "OK", body = payload)
            }
        }
        val store = store()
        preseedPart(store, payload.copyOfRange(0, 60_000))
        store.download("range-nano")
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
        assertEquals(listOf(60_000L, -1L), server.rangeStarts.toList())
    }

    @Test
    fun lyingContentRangeIsRejectedAndRetriedClean() {
        var lied = false
        server.handler = { rangeStart ->
            when {
                rangeStart != null && !lied -> {
                    lied = true
                    // Claims to start at 0 while the client already has 50_000.
                    Response(
                        206, "Partial Content",
                        mapOf("Content-Range" to "bytes 0-${payload.size - 1}/${payload.size}"),
                        body = payload,
                    )
                }
                else -> Response(200, "OK", body = payload)
            }
        }
        val store = store()
        preseedPart(store, payload.copyOfRange(0, 50_000))
        store.download("range-nano")
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
        assertEquals(listOf(50_000L, -1L), server.rangeStarts.toList())
    }

    @Test
    fun midBodyDropKeepsPartAndNextAttemptResumes() {
        val sent = 70_000
        var dropped = false
        server.handler = { rangeStart ->
            if (!dropped) {
                dropped = true
                Response(200, "OK", body = payload, truncateTo = sent)
            } else {
                honestResume(rangeStart)
            }
        }
        val store = store()
        try {
            store.download("range-nano")
            fail("a dropped connection must fail the download")
        } catch (expected: Throwable) {
            assertTrue(
                "unexpected: $expected",
                expected is IOException || expected is ModelStore.StoreException,
            )
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("range-nano"))
        assertFalse("short data must never be renamed into place", destFile(store).exists())
        assertEquals(sent.toLong(), partFile(store).length())

        store.download("range-nano") // second tap resumes from the kept .part
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
        // The JDK may internally retry a GET once; the invariant that matters
        // is that the successful attempt resumed at the kept prefix length.
        assertEquals(sent.toLong(), server.rangeStarts.last())
    }

    @Test
    fun bitFlipInResumedPrefixFailsClosedAndPoisonsPart() {
        server.handler = ::honestResume
        val store = store()
        val corrupted = payload.copyOfRange(0, 50_000)
        corrupted[10] = (corrupted[10].toInt() xor 0x01).toByte() // one flipped bit
        preseedPart(store, corrupted)
        try {
            store.download("range-nano")
            fail("SHA-256 mismatch must fail closed")
        } catch (expected: ModelStore.StoreException) {
            assertTrue(expected.message!!.contains("SHA-256"))
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("range-nano"))
        assertFalse("corrupt bytes must never reach the destination", destFile(store).exists())
        assertFalse("poisoned .part must be deleted", partFile(store).exists())

        // The next attempt starts clean and succeeds.
        store.download("range-nano")
        assertEquals(ModelStore.State.READY, store.state("range-nano"))
        assertArrayEquals(payload, destFile(store).readBytes())
    }

    @Test
    fun corruptedFullBodyIsNeverRenamed() {
        server.handler = {
            val body = payload.copyOf()
            body[12345] = (body[12345].toInt() xor 0x80).toByte()
            Response(200, "OK", body = body)
        }
        val store = store()
        try {
            store.download("range-nano")
            fail("SHA-256 mismatch must fail closed")
        } catch (expected: ModelStore.StoreException) {
            assertTrue(expected.message!!.contains("SHA-256"))
        }
        assertFalse(destFile(store).exists())
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("range-nano"))
    }

    @Test
    fun serverErrorKeepsStateNotDownloaded() {
        server.handler = { Response(503, "Service Unavailable") }
        val store = store()
        try {
            store.download("range-nano")
            fail("HTTP 503 must fail")
        } catch (expected: ModelStore.StoreException) {
            assertTrue(expected.message!!.contains("503"))
        }
        assertEquals(ModelStore.State.NOT_DOWNLOADED, store.state("range-nano"))
        assertFalse(destFile(store).exists())
    }
}
