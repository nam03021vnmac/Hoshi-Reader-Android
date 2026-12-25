#include "engine.h"

#include <jni.h>

#include <exception>
#include <memory>
#include <vector>

using hoshi::upscale::Engine;

namespace {

/** Runs [block] and turns C++ errors into IllegalStateException. */
template<class Block>
void guarded(JNIEnv* env, Block block) {
    try {
        block();
    } catch (const std::exception& error) {
        if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), error.what());
    }
}

Engine& engine(jlong handle) { return *reinterpret_cast<Engine*>(handle); }

std::vector<std::uint8_t> bytes(JNIEnv* env, jbyteArray array) {
    if (!array) return {};
    std::vector<std::uint8_t> result(env->GetArrayLength(array));
    env->GetByteArrayRegion(array, 0, static_cast<jsize>(result.size()), reinterpret_cast<jbyte*>(result.data()));
    return result;
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_create(JNIEnv* env, jobject, jbyteArray weights, jbyteArray cache) {
    jlong handle = 0;
    guarded(env, [&] {
        const auto weightBytes = bytes(env, weights);
        handle = reinterpret_cast<jlong>(new Engine(weightBytes.data(), weightBytes.size(), bytes(env, cache)));
    });
    return handle;
}

extern "C" JNIEXPORT void JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_begin(
    JNIEnv* env, jobject, jlong handle, jintArray pixels, jint width, jint height) {
    guarded(env, [&] {
        if (static_cast<jlong>(width) * height > env->GetArrayLength(pixels)) throw hoshi::upscale::Error("The page is incomplete");
        engine(handle).begin(width, height);
        for (int y = 0; y < height; y++) {
            env->GetIntArrayRegion(pixels, y * width, width, reinterpret_cast<jint*>(engine(handle).pageRow(y)));
        }
        engine(handle).upload();
    });
}

extern "C" JNIEXPORT void JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_run(
    JNIEnv* env, jobject, jlong handle, jint x, jint y, jint width, jint height) {
    guarded(env, [&] { engine(handle).run(x, y, width, height); });
}

extern "C" JNIEXPORT void JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_finish(JNIEnv* env, jobject, jlong handle) {
    guarded(env, [&] { engine(handle).finish(); });
}

extern "C" JNIEXPORT void JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_read(JNIEnv* env, jobject, jlong handle, jbyteArray output) {
    guarded(env, [&] {
        const int width = engine(handle).pageWidth() * 2;
        const int height = engine(handle).pageHeight() * 2;
        if (static_cast<jlong>(width) * height > env->GetArrayLength(output)) throw hoshi::upscale::Error("The output is too small");
        for (int y = 0; y < height; y++) {
            env->SetByteArrayRegion(output, y * width, width, reinterpret_cast<const jbyte*>(engine(handle).outputRow(y)));
        }
    });
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_pipelineCache(JNIEnv* env, jobject, jlong handle) {
    jbyteArray result = nullptr;
    guarded(env, [&] {
        const auto data = engine(handle).pipelineCache();
        result = env->NewByteArray(static_cast<jsize>(data.size()));
        if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(data.size()), reinterpret_cast<const jbyte*>(data.data()));
    });
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_moe_antimony_hoshi_features_pdf_upscale_UpscaleNative_close(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Engine*>(handle);
}
