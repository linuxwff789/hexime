// tinyasr C API 的 JNI 封装（供 com.hexime.ime.voice.TinyAsrNative 调用）。
// 模型/库来自 https://github.com/dkaraush/tinyasr（Apache-2.0），由 CI 交叉编译成
// jni/prebuilt/arm64-v8a/libtinyasr.a 后静态链接进本 .so。

#include <jni.h>
#include <android/log.h>
#include <cstring>
#include <cstdint>
#include <vector>

#include "tinyasr.h"

#define LOG_TAG "HeximeTinyAsr"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static jbyteArray toByteArray(JNIEnv* env, const char* s) {
    if (s == nullptr) return nullptr;
    const jsize n = static_cast<jsize>(strlen(s));
    jbyteArray arr = env->NewByteArray(n);
    if (arr == nullptr) return nullptr;
    env->SetByteArrayRegion(arr, 0, n, reinterpret_cast<const jbyte*>(s));
    return arr;
}

extern "C" {

JNIEXPORT jint JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_version(JNIEnv*, jobject) {
    return static_cast<jint>(tinyasr_version());
}

JNIEXPORT jlong JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_loadModels(
        JNIEnv* env, jobject, jstring asrPath, jstring vadPath, jint threads) {
    const char* asr = env->GetStringUTFChars(asrPath, nullptr);
    const char* vad = env->GetStringUTFChars(vadPath, nullptr);
    char err[512] = {0};
    tinyasr_models* m = tinyasr_load_file(asr, vad, err, sizeof(err));
    env->ReleaseStringUTFChars(asrPath, asr);
    env->ReleaseStringUTFChars(vadPath, vad);
    if (m == nullptr) {
        LOGE("tinyasr_load_file failed: %s", err);
        return 0;
    }
    if (threads > 1) tinyasr_set_threads(m, static_cast<uint32_t>(threads));
    return reinterpret_cast<jlong>(m);
}

JNIEXPORT jobjectArray JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_modelLangs(JNIEnv* env, jobject, jlong handle) {
    auto* m = reinterpret_cast<tinyasr_models*>(handle);
    const uint32_t n = m ? tinyasr_lang_count(m) : 0;
    jclass strCls = env->FindClass("java/lang/String");
    if (strCls == nullptr) return nullptr;
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(n), strCls, nullptr);
    if (arr == nullptr) return nullptr;
    for (uint32_t i = 0; i < n; ++i) {
        const char* code = tinyasr_lang(m, i);
        if (code == nullptr) continue;
        jstring s = env->NewStringUTF(code);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

JNIEXPORT jlong JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_sessionNew(
        JNIEnv* env, jobject, jlong handle, jstring lang, jint beam, jboolean lowCpu) {
    auto* m = reinterpret_cast<tinyasr_models*>(handle);
    if (m == nullptr) return 0;
    const char* l = env->GetStringUTFChars(lang, nullptr);
    char err[512] = {0};
    tinyasr_session* s = tinyasr_session_new(
        m, l, nullptr, static_cast<uint32_t>(beam < 0 ? 0 : beam), lowCpu ? 1 : 0,
        err, sizeof(err));
    env->ReleaseStringUTFChars(lang, l);
    if (s == nullptr) {
        LOGE("tinyasr_session_new failed: %s", err);
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT jbyteArray JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_sessionPush(
        JNIEnv* env, jobject, jlong session, jfloatArray pcm) {
    auto* s = reinterpret_cast<tinyasr_session*>(session);
    if (s == nullptr || pcm == nullptr) return nullptr;
    const jsize n = env->GetArrayLength(pcm);
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, buf.data());
    const char* json = tinyasr_session_push(s, buf.data(), static_cast<size_t>(n));
    return toByteArray(env, json);
}

JNIEXPORT jbyteArray JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_sessionFinish(JNIEnv* env, jobject, jlong session) {
    auto* s = reinterpret_cast<tinyasr_session*>(session);
    if (s == nullptr) return nullptr;
    return toByteArray(env, tinyasr_session_finish(s));
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_sessionFree(JNIEnv*, jobject, jlong session) {
    auto* s = reinterpret_cast<tinyasr_session*>(session);
    if (s != nullptr) tinyasr_session_free(s);
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_voice_TinyAsrNative_modelsFree(JNIEnv*, jobject, jlong handle) {
    auto* m = reinterpret_cast<tinyasr_models*>(handle);
    if (m != nullptr) tinyasr_free(m);
}

}  // extern "C"
