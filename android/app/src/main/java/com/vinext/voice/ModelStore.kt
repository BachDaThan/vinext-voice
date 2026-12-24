package com.vinext.voice

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.LinkedHashMap

/**
 * Engine weight packages: download (multi-file) -> verify -> READY ->
 * IN_USE, with a safe delete path and an in-memory LRU of loaded resources.
 *
 * Disaster #2 (user taps "Gỡ / Xóa dữ liệu" while the service is speaking):
 *  - `delete()` while a session is acquired flips the package to DELETING
 *    and BLOCKS (bounded by [deleteWaitMs]) until the last `release()`; it
 *    never removes files under an open session and never crashes the
 *    service — the in-flight synthesis finishes, then the wipe happens;
 *  - after the last release the loaded model is closed, then the directory
 *    is removed recursively;
 *  - `delete()` during a download cancels it, and the wipe waits for the
 *    downloading thread to let go of the files. Exactly one thread wipes.
 *
 * Disaster #4 (license): `register()` runs the license guard before any
 * state exists — a CC-BY-NC package can never reach the disk.
 *
 * A finished download leaves a [MARKER] file listing what belongs to it, and
 * the constructor restores those packages, so models survive a restart. The
 * service and the activity must share one instance (see SpeechEngine).
 *
 * All I/O is plain java.* (unit-testable with temp dirs + file:// URLs).
 */
class ModelStore(
    private val root: File,
    private val deleteWaitMs: Long = 5_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }, // no jumps
) {

    enum class State { NOT_DOWNLOADED, DOWNLOADING, READY, IN_USE, DELETING }

    data class FileSpec(
        val name: String,      // destination file name inside the package dir
        val url: String,
        val sha256: String? = null,
        val size: Long = 0,    // 0 = unknown
    )

    data class EngineSpec(
        val id: String,
        val license: String,
        val repoId: String,    // provenance (shown in the UI)
        val files: List<FileSpec>,
    ) {
        init {
            require(files.isNotEmpty()) { "engine $id has no files" }
        }
    }

    open class StoreException(message: String) : RuntimeException(message)

    /** [delete] was called during the download. */
    class CancelledException(id: String) : StoreException("$id: download cancelled")

    private class Entry(val spec: EngineSpec) {
        @Volatile var state: State = State.NOT_DOWNLOADED
        var users: Int = 0
        var downloading: Boolean = false
        var deleteRequested: Boolean = false
        var done: Long = 0
        var total: Long = 0

        /** Somebody has the files open. */
        val busy: Boolean get() = users > 0 || downloading
    }

    private val entries = LinkedHashMap<String, Entry>()
    private val lock = Object()

    /** Loaded-resource LRU (OrtSession / warm buffers today, PCM later). */
    private val lru = LinkedHashMap<String, Any>(16, 0.75f, true)
    private val closers = HashMap<String, () -> Unit>()

    /** Changes whenever a package appears or disappears. */
    @Volatile
    var version: Long = 0
        private set

    init {
        root.listFiles()?.filter { it.isDirectory }?.forEach(::restore)
    }

    private fun restore(dir: File) {
        val spec = try {
            val o = JSONObject(File(dir, MARKER).readText())
            val files = o.getJSONArray("files")
            EngineSpec(
                id = o.getString("id"), license = o.getString("license"),
                repoId = o.getString("repo"),
                files = (0 until files.length()).map { i ->
                    val f = files.getJSONObject(i)
                    if (File(dir, f.getString("name")).length() != f.getLong("size")) return
                    FileSpec(f.getString("name"), f.getString("url"))
                },
            ).also { LicenseGuard.assertAllowed(it.license, it.id) }
        } catch (e: Exception) {
            return // interrupted download: the user can simply download again
        }
        entries[spec.id] = Entry(spec).apply { state = State.READY }
    }

    private fun writeMarker(dir: File, spec: EngineSpec) {
        val files = JSONArray()
        for (f in spec.files) {
            files.put(
                JSONObject().put("name", f.name).put("url", f.url)
                    .put("size", File(dir, f.name).length()),
            )
        }
        File(dir, MARKER).writeText(
            JSONObject().put("id", spec.id).put("license", spec.license)
                .put("repo", spec.repoId).put("files", files).toString(),
        )
    }

    fun register(spec: EngineSpec) {
        LicenseGuard.assertAllowed(spec.license, spec.id)
        synchronized(lock) {
            // A spec that was never downloaded may be replaced by a fresher one.
            val known = entries[spec.id]
            if (known == null || known.state == State.NOT_DOWNLOADED) {
                entries[spec.id] = Entry(spec)
            }
        }
    }

    fun state(id: String): State = synchronized(lock) {
        entries[id]?.state ?: State.NOT_DOWNLOADED
    }

    fun spec(id: String): EngineSpec? = synchronized(lock) { entries[id]?.spec }

    fun registeredIds(): List<String> = synchronized(lock) { entries.keys.toList() }

    /** Bytes currently on disk for the package (0 when absent). */
    fun sizeBytes(id: String): Long =
        dirFor(id).walkTopDown().filter { it.isFile && it.name != MARKER }.sumOf { it.length() }

    /** (bytes received, bytes expected) of the running or last download. */
    fun progress(id: String): Pair<Long, Long> = synchronized(lock) {
        entries[id]?.let { it.done to it.total } ?: (0L to 0L)
    }

    fun dirFor(id: String): File =
        File(root, id.replace(Regex("[^A-Za-z0-9._-]"), "_"))

    // ------------------------------------------------------------- download

    /**
     * Streaming multi-file download with per-file SHA-256 verify and
     * atomic rename. Blocking — callers run it on a background thread
     * (ModelStoreTest uses file:// URLs; production uses huggingface.co).
     * Progress is cumulative across the package's files.
     */
    fun download(id: String, onProgress: ((Long, Long) -> Unit)? = null) {
        val entry = synchronized(lock) {
            val e = entries[id] ?: throw StoreException("unknown engine $id")
            if (e.state == State.DELETING) throw StoreException("$id is being deleted")
            if (e.state == State.READY || e.state == State.IN_USE) return
            if (e.state == State.DOWNLOADING) return // someone else is on it
            e.state = State.DOWNLOADING
            e.downloading = true
            e.done = 0
            e
        }
        try {
            LicenseGuard.assertAllowed(entry.spec.license, id)
            val dir = dirFor(id)
            dir.mkdirs()
            File(dir, MARKER).delete()

            // Sizes from the file listing when known, else per connection.
            val listed = entry.spec.files.sumOf { it.size }
            var totalDone = 0L
            var totalDeclared = listed
            for (file in entry.spec.files) {
                val dest = File(dir, file.name)
                if (alreadyThere(file, dest)) {
                    totalDone += file.size
                    continue // left by a download that broke off later
                }
                val tmp = File(dir, "${file.name}.part")
                val conn = URL(file.url).openConnection()
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                val declared = (conn as? HttpURLConnection)?.contentLength
                    ?.toLong()?.takeIf { it > 0 } ?: 0L
                if (listed == 0L) totalDeclared += declared
                val digest = MessageDigest.getInstance("SHA-256")
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            totalDone += n
                            synchronized(lock) {
                                if (entry.state == State.DELETING) throw CancelledException(id)
                                entry.done = totalDone
                                entry.total = maxOf(totalDeclared, totalDone)
                            }
                            onProgress?.invoke(
                                totalDone,
                                if (totalDeclared > totalDone) totalDeclared else totalDone,
                            )
                        }
                    }
                }
                if (file.size > 0 && tmp.length() != file.size) {
                    val got = tmp.length()
                    tmp.delete()
                    throw StoreException("${file.name}: got $got of ${file.size} bytes")
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                val expected = file.sha256
                if (expected != null && !actual.equals(expected, ignoreCase = true)) {
                    tmp.delete()
                    throw StoreException("SHA-256 mismatch for ${file.name} (got $actual)")
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    // cross-device fallback: copy bytes then drop tmp
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            }
            synchronized(lock) {
                if (entry.state == State.DELETING) throw CancelledException(id)
                writeMarker(dir, entry.spec)
                entry.downloading = false
                entry.state = State.READY
                version++
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                entry.downloading = false
                if (entry.state != State.DELETING) entry.state = State.NOT_DOWNLOADED
            }
            throw t
        } finally {
            settle(id, entry)
        }
    }

    private fun alreadyThere(file: FileSpec, dest: File): Boolean {
        val expected = file.sha256 ?: return false
        if (file.size <= 0 || dest.length() != file.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        dest.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)
    }

    // ------------------------------------------------------------- acquire

    /** Open a session on the package; false when not READY (caller reports
     *  ERROR_SYNTHESIS honestly instead of crashing). */
    fun acquire(id: String): Boolean = synchronized(lock) {
        val e = entries[id] ?: return false
        if (e.state != State.READY && e.state != State.IN_USE) return false
        e.users++
        e.state = State.IN_USE
        true
    }

    fun release(id: String) {
        val entry = synchronized(lock) {
            val e = entries[id] ?: return
            if (e.users > 0) e.users--
            // A delete() that waits for this session owns the wipe.
            if (e.users == 0 && e.state == State.IN_USE) e.state = State.READY
            e
        }
        settle(id, entry)
    }

    /** After the last user: do the wipe a delete() gave up waiting for. */
    private fun settle(id: String, entry: Entry) {
        val wipe = synchronized(lock) {
            lock.notifyAll()
            (!entry.busy && entry.deleteRequested).also { if (it) entry.deleteRequested = false }
        }
        if (wipe) finishDelete(id, entry)
    }

    // -------------------------------------------------------------- delete

    /**
     * Wipe a package. Returns true when files are gone; false when the
     * package stayed busy past [deleteWaitMs] (files kept — never yank a
     * file from under an active session; the wipe completes on the final
     * release instead).
     */
    fun delete(id: String): Boolean {
        val deadline = clock() + deleteWaitMs
        val entry = synchronized(lock) {
            val e = entries[id] ?: return true
            if (e.state == State.DELETING) {
                // Someone else is on it; a second wipe could hit a new download.
                waitUntil(deadline) { e.state != State.DELETING }
                return e.state != State.DELETING
            }
            // Refuses new sessions and stops a download. Not evicted yet: that
            // would close a model that is still speaking.
            e.state = State.DELETING
            waitUntil(deadline) { !e.busy }
            if (e.busy) {
                e.deleteRequested = true // finish the job on last release
                return false
            }
            e
        }
        finishDelete(id, entry)
        return true
    }

    /** Call with [lock] held. */
    private inline fun waitUntil(deadline: Long, done: () -> Boolean) {
        while (!done()) {
            val left = deadline - clock()
            if (left <= 0) return
            try {
                lock.wait(left)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /** The entry is DELETING and idle, so nobody else touches the files. */
    private fun finishDelete(id: String, entry: Entry) {
        evict(id)
        dirFor(id).deleteRecursively()
        synchronized(lock) {
            entry.state = State.NOT_DOWNLOADED
            version++
            lock.notifyAll()
        }
    }

    // ----------------------------------------------------------------- LRU

    /** Register an in-memory resource (closed on eviction or delete). */
    fun touch(id: String, resource: Any, close: () -> Unit) {
        val old = ArrayList<() -> Unit>()
        synchronized(lock) {
            val previous = lru.put(id, resource)
            val closer = closers.put(id, close)
            if (previous != null && previous !== resource && closer != null) old += closer
            while (lru.size > LRU_MAX_ENTRIES) forget(lru.keys.first())?.let { old += it }
        }
        old.forEach { it() }
    }

    fun lruGet(id: String): Any? = synchronized(lock) { lru[id] }

    /** Evict one id (or all when null) — closes resources, frees RAM. */
    fun evict(id: String? = null) {
        val old = synchronized(lock) {
            (if (id == null) lru.keys.toList() else listOf(id)).mapNotNull(::forget)
        }
        // Closing a model takes a while and the UI needs the lock for state().
        old.forEach { it() }
    }

    /** Drop a resource; the caller must run the result to close it. */
    private fun forget(id: String): (() -> Unit)? {
        lru.remove(id)
        return closers.remove(id)
    }

    fun lruSize(): Int = synchronized(lock) { lru.size }

    companion object {
        const val LRU_MAX_ENTRIES = 8
        private const val MARKER = "package.json"

        /** Same allow-list as router.py (Kotlin twin — LicenseGuardTest). */
        val ALLOWED_LICENSES = setOf("Apache-2.0", "MIT", "CC-BY-4.0")
        val BANNED_LICENSES = setOf(
            "CC-BY-NC-4.0", "CC-BY-NC-SA-4.0", "AGPL-3.0",
            "CPML-NonCommercial", "GPL-3.0",
        )
    }
}

/** License guard (disaster #4): raise before any bytes hit the disk. */
object LicenseGuard {
    fun assertAllowed(license: String, id: String) {
        if (license in ModelStore.BANNED_LICENSES || license !in ModelStore.ALLOWED_LICENSES) {
            throw ModelStore.StoreException(
                "license guard: $id has banned/unknown license '$license' — " +
                    "allowed: ${ModelStore.ALLOWED_LICENSES.sorted()}",
            )
        }
    }
}
