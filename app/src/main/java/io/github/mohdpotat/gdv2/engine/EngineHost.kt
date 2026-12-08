package io.github.mohdpotat.gdv2.engine

import android.content.Context
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/** Owns the single native engine and the one thread that talks to it. */
object EngineHost {
    val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(null, r, "gdv2-engine", 64L shl 20) }
        .asCoroutineDispatcher()

    @Volatile var devices: String = ""
        private set
    @Volatile var loadedWithGpu: Boolean? = null
        private set
    private var loadedKey: String? = null

    val hasGpu: Boolean get() = devices.lineSequence().any { "[GPU]" in it || "[iGPU]" in it }

    suspend fun init(context: Context): String = withContext(dispatcher) {
        if (devices.isEmpty()) {
            val cache = File(context.cacheDir, "cl-cache").apply { mkdirs() }
            devices = NativeEngine.init(context.applicationInfo.nativeLibraryDir, cache.path)
        }
        devices
    }

    /** Loads the model if not loaded with these settings. Returns null or an error message. */
    suspend fun load(context: Context, useGpu: Boolean, threads: Int, contextSize: Int = 12288): String? =
        withContext(dispatcher) {
            init(context)
            val key = "$useGpu/$threads/$contextSize"
            if (key == loadedKey) return@withContext null
            NativeEngine.unload()
            loadedKey = null
            loadedWithGpu = null
            val err = NativeEngine.load(
                ModelFiles.file(context, ModelFiles.TEXT).path, ModelFiles.file(context, ModelFiles.MMPROJ).path,
                useGpu, threads, contextSize,
            )
            if (err == null) { loadedKey = key; loadedWithGpu = useGpu }
            err
        }
}
