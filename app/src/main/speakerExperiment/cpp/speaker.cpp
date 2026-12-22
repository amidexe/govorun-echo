#include <jni.h>
#include "engine.h"

namespace {
void fail(JNIEnv *env) {
    if (!env->ExceptionCheck()) {
        auto error = env->FindClass("java/lang/IllegalStateException");
        if (error) env->ThrowNew(error, "Speaker analysis failed");
    }
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_govorun_echo_speakers_VoiceEncoder_create(JNIEnv *env, jobject, jstring path) {
    const char *name = env->GetStringUTFChars(path, nullptr);
    if (!name) return 0;
    voice::Encoder *encoder = nullptr;
    try {
        encoder = new voice::Encoder(name);
    } catch (...) {
        fail(env);
    }
    env->ReleaseStringUTFChars(path, name);
    return reinterpret_cast<jlong>(encoder);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_govorun_echo_speakers_VoiceEncoder_process(JNIEnv *env, jobject, jlong handle, jfloatArray pcm) {
    try {
        int count = env->GetArrayLength(pcm);
        if (!handle || count < 4480 || count > 38400) throw std::invalid_argument("window");
        std::vector<float> audio(count);
        env->GetFloatArrayRegion(pcm, 0, count, audio.data());
        if (env->ExceptionCheck()) return nullptr;
        auto *encoder = reinterpret_cast<voice::Encoder *>(handle);
        float result[192];
        encoder->embed(encoder->features(audio), result);
        jfloatArray array = env->NewFloatArray(192);
        if (array) env->SetFloatArrayRegion(array, 0, 192, result);
        return array;
    } catch (...) {
        fail(env);
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_govorun_echo_speakers_VoiceEncoder_destroy(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<voice::Encoder *>(handle);
}
