package com.orimind.gguflite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

enum class Backend { CPU, GPU, CPU_GPU }

/** Result of a load attempt, so the UI can tell the user what actually happened. */
data class LoadResult(
    val ok: Boolean,
    val gpuLayers: Int,
    val contextSize: Int,
    val info: String,
    val error: String,
    val fellBackToCpu: Boolean
)

class LlamaBridge {

    companion object {
        @Volatile private var libraryError: String? = null

        init {
            libraryError = try {
                System.loadLibrary("gguflite"); null
            } catch (t: Throwable) {
                t.message ?: t.toString()
            }
        }
    }

    private var handle: Long = 0L

    private external fun nativeInit()
    private external fun nativeLastError(): String
    private external fun nativeBackends(): String
    private external fun nativeSupportsGpu(): Boolean
    private external fun nativeLayerCount(path: String): Int
    private external fun nativeLoadModel(
        path: String, nGpuLayers: Int, nCtx: Int, nThreads: Int, nBatch: Int
    ): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeModelInfo(handle: Long): String
    private external fun nativeApplyTemplate(
        handle: Long, roles: Array<String>, contents: Array<String>
    ): String
    private external fun nativeStart(handle: Long, prompt: String, nPredict: Int): Int
    private external fun nativeNext(handle: Long): String?
    private external fun nativeStop(handle: Long)

    /** Null when the native library loaded; otherwise the linker error. */
    val loadError: String? get() = libraryError

    val isLoaded: Boolean get() = handle != 0L

    /** True only when a GPU backend was compiled into this APK. */
    val vulkanCompiled: Boolean get() = BuildConfig.VULKAN_COMPILED

    var activeGpuLayers: Int = 0; private set
    var activeContext: Int = 0; private set
    var backendList: String = "unknown"; private set

    fun init() {
        if (libraryError != null) return
        nativeInit()
        backendList = runCatching { nativeBackends() }.getOrDefault("unknown")
    }

    fun supportsGpu(): Boolean =
        libraryError == null && runCatching { nativeSupportsGpu() }.getOrDefault(false)

    /**
     * Loads [path] for [backend]. Tries, in order:
     *   1. the requested placement at 2048 context,
     *   2. the same placement at 1024 context,
     *   3. pure CPU at 1024 context (only when GPU was requested).
     */
    fun load(path: String, backend: Backend, threads: Int): LoadResult {
        libraryError?.let {
            return LoadResult(false, 0, 0, "", "Native library missing: $it", false)
        }
        unload()

        val layers = nativeLayerCount(path)
        if (layers < 0) {
            return LoadResult(false, 0, 0, "", nativeLastError(), false)
        }
        val nLayer = if (layers == 0) 32 else layers

        val wanted = when (backend) {
            Backend.CPU -> 0
            Backend.GPU -> nLayer + 1          // llama.cpp clamps to the real count
            Backend.CPU_GPU -> nLayer / 2
        }

        data class Attempt(val gpu: Int, val ctx: Int, val batch: Int)

        val attempts = buildList {
            add(Attempt(wanted, 2048, 256))
            add(Attempt(wanted, 1024, 128))
            if (wanted > 0) add(Attempt(0, 1024, 128))
        }

        var lastError = ""
        for (a in attempts) {
            val h = nativeLoadModel(path, a.gpu, a.ctx, threads, a.batch)
            if (h != 0L) {
                handle = h
                activeGpuLayers = a.gpu
                activeContext = a.ctx
                return LoadResult(
                    ok = true,
                    gpuLayers = a.gpu,
                    contextSize = a.ctx,
                    info = nativeModelInfo(h),
                    error = "",
                    fellBackToCpu = wanted > 0 && a.gpu == 0
                )
            }
            lastError = nativeLastError()
        }
        return LoadResult(false, 0, 0, "", lastError, false)
    }

    fun unload() {
        if (handle != 0L) { nativeFree(handle); handle = 0L }
        activeGpuLayers = 0
        activeContext = 0
    }

    fun stop() { if (handle != 0L) nativeStop(handle) }

    /** Formats the conversation with the model's own chat template. */
    fun formatPrompt(history: List<Pair<String, String>>): String {
        if (handle == 0L) return ""
        return nativeApplyTemplate(
            handle,
            history.map { it.first }.toTypedArray(),
            history.map { it.second }.toTypedArray()
        )
    }

    fun generate(prompt: String, maxTokens: Int = 1024): Flow<String> = flow {
        if (handle == 0L) return@flow
        if (nativeStart(handle, prompt, maxTokens) < 0) return@flow
        while (true) {
            val piece = nativeNext(handle) ?: break
            if (piece.isNotEmpty()) emit(piece)
        }
    }.flowOn(Dispatchers.Default)
}
