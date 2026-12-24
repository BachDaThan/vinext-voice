package com.vinext.voice

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.GZIPOutputStream

object TestIo {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    fun resource(path: String): String =
        TestIo::class.java.classLoader!!.getResourceAsStream(path)!!.use { it.readBytes().decodeToString() }
    fun resourceJson(path: String) = JSONObject(resource(path))
    fun resourceJsonArray(path: String) = JSONArray(resource(path))
    private fun out(rel: String) = File(inst.targetContext.cacheDir, "io/$rel").apply { parentFile!!.mkdirs() }
    fun asset(rel: String): File = out(rel).also { f ->
        if (f.exists()) return f
        try {
            f.writeBytes(inst.targetContext.assets.open(rel).use { it.readBytes() })
        } catch (e: FileNotFoundException) {
            val plain = inst.targetContext.assets.open(rel.removeSuffix(".gz")).use { it.readBytes() }
            GZIPOutputStream(f.outputStream()).use { it.write(plain) }
        }
    }
    fun repoFile(rel: String): File = out(rel).also { f -> f.writeBytes(inst.context.assets.open(rel).use { it.readBytes() }) }
    fun assetJson(rel: String) = JSONObject(asset(rel).readText())
}
