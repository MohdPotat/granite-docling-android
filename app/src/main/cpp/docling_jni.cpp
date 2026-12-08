// JNI bridge for io.github.mohdpotat.gdv2.engine.NativeEngine.
// All calls except nativeCancel() come from one Kotlin worker thread.
#include "docling_engine.h"

#include "ggml.h"
#include "llama.h"
#include "mtmd-helper.h"

#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <cstdlib>
#include <mutex>
#include <string>
#include <vector>

#define TAG "gdv2"

namespace {

gdv2::Engine g_engine;
gdv2::PageStats g_stats;
std::string g_error;

void log_to_logcat(ggml_log_level level, const char * text, void *) {
    int prio = ANDROID_LOG_INFO;
    switch (level) {
        case GGML_LOG_LEVEL_DEBUG: return;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN; break;
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        default: break;
    }
    __android_log_write(prio, TAG, text);
}

std::string to_string(JNIEnv * env, jstring s) {
    if (s == nullptr) return {};
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// ARGB_8888 Android bitmap (stored as RGBA bytes) -> packed RGB.
bool bitmap_to_rgb(JNIEnv * env, jobject bitmap, std::vector<uint8_t> & rgb, int & w, int & h, std::string & err) {
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        err = "AndroidBitmap_getInfo failed";
        return false;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        err = "bitmap must be ARGB_8888";
        return false;
    }
    void * px = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS || px == nullptr) {
        err = "AndroidBitmap_lockPixels failed";
        return false;
    }
    w = static_cast<int>(info.width);
    h = static_cast<int>(info.height);
    rgb.resize(static_cast<size_t>(w) * h * 3);
    for (int y = 0; y < h; ++y) {
        const uint8_t * row = static_cast<const uint8_t *>(px) + static_cast<size_t>(y) * info.stride;
        uint8_t * dst = rgb.data() + static_cast<size_t>(y) * w * 3;
        for (int x = 0; x < w; ++x) {
            dst[x * 3 + 0] = row[x * 4 + 0];
            dst[x * 3 + 1] = row[x * 4 + 1];
            dst[x * 3 + 2] = row[x * 4 + 2];
        }
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeInit(JNIEnv * env, jobject, jstring native_lib_dir,
                                                             jstring kernel_cache_dir) {
    static std::once_flag once;
    const std::string lib_dir = to_string(env, native_lib_dir);
    const std::string cache_dir = to_string(env, kernel_cache_dir);
    std::call_once(once, [&]() {
        // Android app processes have no TMPDIR, so ggml's OpenCL kernel cache would disable itself and the
        // Adreno driver would recompile every kernel on each launch. Point it at the app's cache directory.
        setenv("GGML_OPENCL_KERNEL_CACHE_DIR", cache_dir.c_str(), 1);
        llama_log_set(log_to_logcat, nullptr);
        mtmd_helper_log_set(log_to_logcat, nullptr);
        gdv2::Engine::load_backends(lib_dir.c_str());
        llama_backend_init();
    });
    return env->NewStringUTF(gdv2::Engine::list_devices().c_str());
}

JNIEXPORT jstring JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeLoad(JNIEnv * env, jobject, jstring text_path,
                                                             jstring mmproj_path, jboolean use_gpu, jint threads,
                                                             jint n_ctx) {
    gdv2::EngineConfig cfg;
    cfg.text_model_path = to_string(env, text_path);
    cfg.mmproj_path = to_string(env, mmproj_path);
    cfg.use_gpu = use_gpu == JNI_TRUE;
    cfg.n_threads = threads;
    cfg.n_ctx = n_ctx;
    std::string err;
    if (!g_engine.load(cfg, err)) {
        return env->NewStringUTF(err.c_str());
    }
    return nullptr;
}

JNIEXPORT void JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeUnload(JNIEnv *, jobject) {
    g_engine.unload();
}

JNIEXPORT void JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeCancel(JNIEnv *, jobject) {
    g_engine.request_cancel();
}

// Returns the page's DocLang as UTF-8 bytes, or null on error (see nativeLastError).
// Bytes, not jstring: NewStringUTF takes modified UTF-8 and aborts on 4-byte characters such as emoji.
JNIEXPORT jbyteArray JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeConvert(JNIEnv * env, jobject, jobject bitmap,
                                                                jint max_tokens, jstring prompt,
                                                                jobject listener) {
    g_error.clear();
    std::vector<uint8_t> rgb;
    int w = 0, h = 0;
    if (!bitmap_to_rgb(env, bitmap, rgb, w, h, g_error)) {
        return nullptr;
    }

    jmethodID on_progress = nullptr;
    if (listener != nullptr) {
        jclass cls = env->GetObjectClass(listener);
        on_progress = env->GetMethodID(cls, "onProgress", "(I)Z");
    }
    gdv2::ProgressFn progress = [&](int n) -> bool {
        if (on_progress == nullptr) return true;
        const jboolean keep = env->CallBooleanMethod(listener, on_progress, static_cast<jint>(n));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        return keep == JNI_TRUE;
    };

    std::string out;
    if (!g_engine.convert_page(rgb.data(), w, h, max_tokens, to_string(env, prompt), out, g_stats, g_error,
                               progress)) {
        return nullptr;
    }
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

// [prompt tokens, image tokens, generated tokens, prompt ms, generate ms, truncated, cancelled]
JNIEXPORT jdoubleArray JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeLastStats(JNIEnv * env, jobject) {
    const jdouble v[7] = {
        static_cast<jdouble>(g_stats.n_prompt_tokens), static_cast<jdouble>(g_stats.n_image_tokens),
        static_cast<jdouble>(g_stats.n_generated), g_stats.t_prompt_ms, g_stats.t_generate_ms,
        g_stats.truncated ? 1.0 : 0.0, g_stats.cancelled ? 1.0 : 0.0,
    };
    jdoubleArray arr = env->NewDoubleArray(7);
    env->SetDoubleArrayRegion(arr, 0, 7, v);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_io_github_mohdpotat_gdv2_engine_NativeEngine_nativeLastError(JNIEnv * env, jobject) {
    return env->NewStringUTF(g_error.c_str());
}

}  // extern "C"
