package com.vinext.voice

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class DeviceTest {
    @Test
    fun install() {
        val e = SpeechEngine.get(InstrumentationRegistry.getInstrumentation().targetContext)
        val ids = listOf("vieneu-turbo", "vieneu-nano") + e.registry.packs.map { it.id }
        ids.forEach(e::download)
        val end = System.currentTimeMillis() + 400_000
        while (!ids.all(e::ready)) { check(System.currentTimeMillis() < end) { ids.map { e.downloadError(it) } }; Thread.sleep(200) }
        Log.i("VNXR", "installed, ${e.voices().size} voices")
        check(e.voices().size == 1090)
    }
}
