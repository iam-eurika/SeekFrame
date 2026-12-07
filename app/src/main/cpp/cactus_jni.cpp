// Thin JNI layer over Cactus's C API: load a .cact archive and describe an RGB image with Mirage.
// Kotlin side: com.lucrativeworm.seekframe.ml.lite.Mirage. Calls are serialised there.
#include <jni.h>
#include <android/log.h>
#include <cstdio>
#include <string>
#include <vector>

#if SEEKFRAME_HAS_CACTUS
#include "cactus.h"
#endif

namespace {
constexpr const char* TAG = "SeekFrameCactus";

void throwIo(JNIEnv* env, const std::string& message) {
    jclass cls = env->FindClass("java/io/IOException");
    if (cls) env->ThrowNew(cls, message.c_str());
}

std::string utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_Mirage_nativeAvailable(JNIEnv*, jclass) {
#if SEEKFRAME_HAS_CACTUS
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_Mirage_nativeLoad(JNIEnv* env, jclass, jstring path) {
#if SEEKFRAME_HAS_CACTUS
    const std::string file = utf8(env, path);
    FILE* f = std::fopen(file.c_str(), "rb");
    if (!f) { throwIo(env, "Can't open " + file); return; }
    std::vector<unsigned char> data;
    unsigned char buf[1 << 16];
    size_t n;
    while ((n = std::fread(buf, 1, sizeof buf, f)) > 0) data.insert(data.end(), buf, buf + n);
    std::fclose(f);
    if (cactus_load(data.data(), data.size()) < 0) {
        const char* err = cactus_last_error();
        throwIo(env, std::string("Cactus couldn't load Mirage: ") + (err ? err : "unknown error"));
        return;
    }
    if (!(cactus_models() & CACTUS_VISION)) throwIo(env, "The file is not a Mirage vision model");
#else
    throwIo(env, "Mirage needs an arm64 phone");
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_Mirage_nativeSetThreads(JNIEnv*, jclass, jint threads) {
#if SEEKFRAME_HAS_CACTUS
    cactus_set_threads(threads);
#endif
}

// Returns the JSON as UTF-8 bytes: NewStringUTF expects modified UTF-8 and mangles emoji.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_lucrativeworm_seekframe_ml_lite_Mirage_nativeDescribe(
    JNIEnv* env, jclass, jbyteArray rgb, jint width, jint height, jstring options, jstring language) {
#if SEEKFRAME_HAS_CACTUS
    const jsize len = env->GetArrayLength(rgb);
    if (width <= 0 || height <= 0 || len != width * height * 3) { throwIo(env, "Bad RGB buffer"); return nullptr; }
    const std::string opts = options ? utf8(env, options) : "{}";
    const std::string lang = utf8(env, language);
    jbyte* pixels = env->GetByteArrayElements(rgb, nullptr);
    // Mirage's JSON (masks included) fits in a few hundred KB; grow once if it doesn't.
    std::vector<char> out(1 << 20);
    int code = cactus_describe(reinterpret_cast<const unsigned char*>(pixels), width, height, opts.c_str(),
                               lang.empty() ? nullptr : lang.c_str(), nullptr, out.data(), (int) out.size());
    if (code < 0) {
        out.assign(8 << 20, 0);
        code = cactus_describe(reinterpret_cast<const unsigned char*>(pixels), width, height, opts.c_str(),
                               lang.empty() ? nullptr : lang.c_str(), nullptr, out.data(), (int) out.size());
    }
    env->ReleaseByteArrayElements(rgb, pixels, JNI_ABORT);
    if (code < 0) {
        const char* err = cactus_last_error();
        __android_log_print(ANDROID_LOG_WARN, TAG, "describe failed: %s", err ? err : "?");
        throwIo(env, std::string("Mirage couldn't read the image: ") + (err ? err : "unknown error"));
        return nullptr;
    }
    out.back() = 0;
    const jsize n = (jsize) std::char_traits<char>::length(out.data());
    jbyteArray result = env->NewByteArray(n);
    if (result) env->SetByteArrayRegion(result, 0, n, reinterpret_cast<const jbyte*>(out.data()));
    return result;
#else
    throwIo(env, "Mirage needs an arm64 phone");
    return nullptr;
#endif
}
