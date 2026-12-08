package io.github.mohdpotat.gdv2.engine

import android.graphics.Bitmap

/** Kotlin side of app/src/main/cpp/docling_jni.cpp. Call everything except [cancel] from one thread. */
object NativeEngine {
    init {
        System.loadLibrary("gdv2")
    }

    fun interface ProgressListener {
        /** Called every few generated tokens. Return false to stop the page. */
        fun onProgress(generated: Int): Boolean
    }

    class Stats(
        val promptTokens: Int,
        val imageTokens: Int,
        val generatedTokens: Int,
        val promptMs: Double,
        val generateMs: Double,
        val truncated: Boolean,
        val cancelled: Boolean,
    ) {
        val tokensPerSecond: Double get() = if (generateMs > 0) generatedTokens * 1000.0 / generateMs else 0.0
    }

    /** Loads the ggml backends from [nativeLibDir]; returns one line per device. */
    fun init(nativeLibDir: String, kernelCacheDir: String): String = nativeInit(nativeLibDir, kernelCacheDir)

    /** Returns null on success, else the error message. */
    fun load(textModel: String, mmproj: String, useGpu: Boolean, threads: Int, contextSize: Int): String? =
        nativeLoad(textModel, mmproj, useGpu, threads, contextSize)

    fun unload() = nativeUnload()

    fun cancel() = nativeCancel()

    /** Converts one rendered page (ARGB_8888) to DocLang. Returns null on error, see [lastError]. */
    fun convert(page: Bitmap, maxTokens: Int, prompt: String, listener: ProgressListener?): String? =
        nativeConvert(page, maxTokens, prompt, listener)?.toString(Charsets.UTF_8)

    fun lastStats(): Stats {
        val v = nativeLastStats()
        return Stats(v[0].toInt(), v[1].toInt(), v[2].toInt(), v[3], v[4], v[5] != 0.0, v[6] != 0.0)
    }

    fun lastError(): String = nativeLastError()

    private external fun nativeInit(nativeLibDir: String, kernelCacheDir: String): String
    private external fun nativeLoad(textModel: String, mmproj: String, useGpu: Boolean, threads: Int, nCtx: Int): String?
    private external fun nativeUnload()
    private external fun nativeCancel()
    private external fun nativeConvert(page: Bitmap, maxTokens: Int, prompt: String, listener: ProgressListener?): ByteArray?
    private external fun nativeLastStats(): DoubleArray
    private external fun nativeLastError(): String
}
