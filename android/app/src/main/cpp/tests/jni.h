/* Minimal-but-complete JNI ABI stub for HOST syntax checking only.
 * Mirrors the public jni.h signatures used by vinext_jni.c (JNI spec,
 * Table of JNIEnv functions) so `scripts/host_test_voice_sdk.sh` can
 * compile-check the bridge without the Android NDK. Never used by Gradle:
 * the NDK's real jni.h is picked up in the Android build. */
#ifndef VINEXT_HOST_JNI_STUB_H
#define VINEXT_HOST_JNI_STUB_H
#include <stddef.h>
#include <stdint.h>
#define JNIEXPORT
#define JNICALL
#define JNI_OK 0
#define JNI_ABORT 2
typedef uint8_t  jboolean;
typedef int8_t   jbyte;
typedef uint16_t jchar;
typedef int16_t  jshort;
typedef int32_t  jint;
typedef int32_t  jsize;
typedef int64_t  jlong;
typedef float    jfloat;
typedef double   jdouble;
typedef void    *jobject;
typedef jobject  jclass;
typedef jobject  jstring;
typedef jobject  jarray;
typedef jobject  jbyteArray;
typedef jobject  jintArray;
typedef jobject  jobjectArray;
typedef void    *jmethodID;
typedef void    *jfieldID;
struct JNINativeInterface_;
typedef const struct JNINativeInterface_ *JNIEnv;
struct JNINativeInterface_ {
    jstring     (*NewStringUTF)(JNIEnv *, const char *);
    jstring     (*NewString)(JNIEnv *, const jchar *, jsize);
    const char *(*GetStringUTFChars)(JNIEnv *, jstring, jboolean *);
    void        (*ReleaseStringUTFChars)(JNIEnv *, jstring, const char *);
    const jchar *(*GetStringChars)(JNIEnv *, jstring, jboolean *);
    void        (*ReleaseStringChars)(JNIEnv *, jstring, const jchar *);
    jsize       (*GetStringLength)(JNIEnv *, jstring);
    jbyteArray  (*NewByteArray)(JNIEnv *, jsize);
    jbyte       *(*GetByteArrayElements)(JNIEnv *, jbyteArray, jboolean *);
    void        (*ReleaseByteArrayElements)(JNIEnv *, jbyteArray, jbyte *, jint);
    void        (*GetByteArrayRegion)(JNIEnv *, jbyteArray, jsize, jsize, jbyte *);
    void        (*SetByteArrayRegion)(JNIEnv *, jbyteArray, jsize, jsize, const jbyte *);
    jintArray   (*NewIntArray)(JNIEnv *, jsize);
    void        (*SetIntArrayRegion)(JNIEnv *, jintArray, jsize, jsize, const jint *);
    jobjectArray (*NewObjectArray)(JNIEnv *, jsize, jclass, jobject);
    void        (*SetObjectArrayElement)(JNIEnv *, jobjectArray, jsize, jobject);
    jclass      (*FindClass)(JNIEnv *, const char *);
    jmethodID   (*GetMethodID)(JNIEnv *, jclass, const char *, const char *);
    jobject     (*CallObjectMethod)(JNIEnv *, jobject, jmethodID, ...);
    jsize       (*GetArrayLength)(JNIEnv *, jarray);
    void        (*DeleteLocalRef)(JNIEnv *, jobject);
    jboolean    (*ExceptionCheck)(JNIEnv *);
};
#endif
