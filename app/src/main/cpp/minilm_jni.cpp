// Thin JNI layer over minilm::Encoder, lite search's text encoder (see minilm/minilm.cpp).
// Kotlin side: com.lucrativeworm.seekframe.ml.lite.TextEncoder. Calls are serialised there.
#include <jni.h>

#include <string>
#include <vector>

#include "minilm/minilm.h"

namespace {
void throwIo(JNIEnv* env, const std::string& message) {
    jclass cls = env->FindClass("java/io/IOException");
    if (cls) env->ThrowNew(cls, message.c_str());
}

minilm::Encoder* encoder(jlong handle) { return reinterpret_cast<minilm::Encoder*>(handle); }
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_TextEncoder_nativeLoad(JNIEnv* env, jclass, jstring path, jint threads) {
    const char* chars = env->GetStringUTFChars(path, nullptr);
    if (!chars) return 0;
    std::string file(chars);
    env->ReleaseStringUTFChars(path, chars);
    std::string error;
    auto e = minilm::Encoder::load(file.c_str(), threads, &error);
    if (!e) {
        throwIo(env, "Can't load the text encoder: " + error);
        return 0;
    }
    return reinterpret_cast<jlong>(e.release());
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_TextEncoder_nativeEmbed(JNIEnv* env, jclass, jlong handle, jintArray ids) {
    minilm::Encoder* e = encoder(handle);
    const jsize n = env->GetArrayLength(ids);
    std::vector<int32_t> tokens(static_cast<size_t>(n));
    env->GetIntArrayRegion(ids, 0, n, reinterpret_cast<jint*>(tokens.data()));
    std::vector<float> out(static_cast<size_t>(e->dim()));
    e->embed(tokens.data(), n, out.data());
    jfloatArray result = env->NewFloatArray(e->dim());
    if (result) env->SetFloatArrayRegion(result, 0, e->dim(), out.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_TextEncoder_nativeClose(JNIEnv*, jclass, jlong handle) {
    delete encoder(handle);
}
