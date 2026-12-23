// JNI bridge to espeak-ng for non-Vietnamese G2P (Kokoro en/ja/zh...).
//
// API usage verified against espeak-ng's public header
// src/include/espeak-ng/speak_lib.h (ESPEAK_API_REVISION 13):
//   int  espeak_Initialize(espeak_AUDIO_OUTPUT, int buflength,
//                          const char *path, int options);          // L198
//   const char *espeak_TextToPhonemes(const void **textptr,
//                          int textmode, int phonememode);           // L520
//   int  espeak_SetVoiceByName(const char *name);                    // L631
//   int  espeak_Terminate(void);                                     // L701
//
// License: espeak-ng is GPL-3. This file is compiled only into the `espeak`
// flavor (-PwithEspeakNg); the default plain APK contains no native code.

#include <jni.h>

#include <cstring>
#include <string>

#include <espeak-ng/speak_lib.h>

namespace {

bool g_ready = false;

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_vinext_voice_g2p_EspeakNgG2p_nativeInit(JNIEnv* env, jobject /*this*/,
                                             jstring jdataDir) {
    if (g_ready) {
        return 1;
    }
    const char* path = env->GetStringUTFChars(jdataDir, nullptr);
    // buflength: input buffer in ms. DONT_EXIT: a failed init must never
    // abort the host process. PHONEME_IPA: IPA output (what Kokoro's
    // misaki-style front ends expect; exact mapping validated in phase 3.2).
    const int rc = espeak_Initialize(
        espeakAUDIO_OUTPUT_SYNCHRONOUS, /*buflength=*/1500, path,
        espeakINITIALIZE_PHONEME_IPA | espeakINITIALIZE_DONT_EXIT);
    env->ReleaseStringUTFChars(jdataDir, path);
    if (rc == 0) {
        return 0;  // missing/unreadable espeak-ng-data — caller reports it
    }
    // Default voice; per-request language selection goes through
    // nativeSetVoice (language tags: vi is handled by the Kotlin table and
    // never reaches this file).
    espeak_SetVoiceByName("en-us");
    g_ready = true;
    return 1;
}

JNIEXPORT jint JNICALL
Java_com_vinext_voice_g2p_EspeakNgG2p_nativeSetVoice(JNIEnv* env, jobject /*this*/,
                                                 jstring jvoice) {
    if (!g_ready) {
        return 0;
    }
    const char* name = env->GetStringUTFChars(jvoice, nullptr);
    const int rc = espeak_SetVoiceByName(name);
    env->ReleaseStringUTFChars(jvoice, name);
    return rc == 0 ? 1 : 0;  // ee_OK == 0
}

JNIEXPORT jstring JNICALL
Java_com_vinext_voice_g2p_EspeakNgG2p_nativePhonemize(JNIEnv* env, jobject /*this*/,
                                                  jstring jtext) {
    if (!g_ready) {
        return env->NewStringUTF("");
    }
    const char* text = env->GetStringUTFChars(jtext, nullptr);
    std::string out;
    const void* cursor = text;
    for (int guard = 0; guard < 1'000'000; ++guard) {
        const char* ph =
            espeak_TextToPhonemes(&cursor, espeakCHARS_AUTO, espeakPHONEMES_IPA);
        if (ph == nullptr) {
            break;
        }
        out += ph;
        const char* at = static_cast<const char*>(cursor);
        if (at == nullptr || *at == '\0') {
            break;
        }
    }
    env->ReleaseStringUTFChars(jtext, text);
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_com_vinext_voice_g2p_EspeakNgG2p_nativeShutdown(JNIEnv* /*env*/, jobject /*this*/) {
    if (g_ready) {
        espeak_Terminate();
        g_ready = false;
    }
}

}  // extern "C"
