package com.vinext.voice

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Shared helpers for loading generated vectors and shipped assets in JVM tests. */
object TestIo {

    /** Read a file from `src/test/resources` (classpath). */
    fun resource(path: String): String {
        val stream = TestIo::class.java.classLoader.getResourceAsStream(path)
            ?: error("missing test resource: $path")
        return stream.use { it.readBytes().decodeToString() }
    }

    fun resourceJson(path: String): JSONObject = JSONObject(resource(path))

    /** Top-level JSON arrays (pronunciation/langseg vectors). */
    fun resourceJsonArray(path: String): JSONArray = JSONArray(resource(path))

    /**
     * Resolve a main-assets file. Gradle unit tests run with cwd = the module
     * directory (`android/app`) in Android Studio and may differ under plain
     * `gradle test` from `android/`, so walk upwards looking for both layouts.
     */
    fun asset(rel: String): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "src/main/assets/$rel"),
                File(dir, "app/src/main/assets/$rel"),
                File(dir, "android/app/src/main/assets/$rel"),
            )) {
                if (candidate.isFile) return candidate
            }
            dir = dir.parentFile
        }
        error("asset not found: $rel (run tests from the android/ tree)")
    }

    /** A file outside the Android project, by its path from the repo root. */
    fun repoFile(rel: String): File =
        generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { File(it, rel) }.firstOrNull { it.isFile } ?: error("not in the repo: $rel")

    fun assetJson(rel: String): JSONObject = JSONObject(asset(rel).readText(Charsets.UTF_8))
}
