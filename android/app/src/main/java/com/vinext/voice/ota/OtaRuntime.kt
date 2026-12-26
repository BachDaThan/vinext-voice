package com.vinext.voice.ota

import android.content.Context
import com.vinext.voice.NativeVoiceCore

/**
 * Production wiring of [OtaContentUpdater]: the pinned https host, the native
 * SLH-DSA verifier and the bundled assets.
 *
 * Kept apart from the updater itself so the update logic stays a plain object
 * with injected I/O — that is what lets `OtaContentUpdaterTest` simulate a
 * corrupt download, a missing network and a bad signature on a JVM.
 */
object OtaRuntime {

    /** The only host the app ever fetches voice data from. */
    const val BASE_URL = OtaContentUpdater.BASE_URL

    const val MANIFEST_URL = OtaContentUpdater.MANIFEST_URL

    fun fileUrl(path: String): String = OtaContentUpdater.fileUrl(path)

    /** Real network, real native verifier, real bundled assets. */
    fun create(context: Context): OtaContentUpdater {
        val fetch: (String) -> ByteArray? = { url ->
            try {
                if (!url.startsWith(BASE_URL + "/")) null
                else {
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 20_000
                    conn.setRequestProperty("User-Agent", "vinext-voice-android")
                    try {
                        if (conn.responseCode != 200) null
                        else conn.inputStream.readBytes().takeIf {
                            it.size <= OtaManifest.MAX_PAYLOAD_BYTES.toInt()
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            } catch (t: Throwable) {
                null // offline, DNS, TLS, timeout: the assets keep serving
            }
        }
        return OtaContentUpdater(
            root = context.filesDir,
            fetch = fetch,
            verify = NativeVoiceCore::verifyPatchSignature,
            bundled = { path ->
                try {
                    context.assets.open(path).use { it.readBytes() }
                } catch (e: Exception) {
                    null
                }
            },
        )
    }
}
