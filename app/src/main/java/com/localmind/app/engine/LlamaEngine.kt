package com.localmind.app.engine

import com.localmind.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Where to run the model's transformer layers. */
enum class Accelerator { CPU, GPU, CPU_GPU }

/** Outcome of a load attempt, detailed enough for the diagnostics sheet. */
data class LoadResult(
    val ok: Boolean,
    val gpuLayers: Int,
    val contextSize: Int,
    val info: String,
    val error: String,
    val fellBackToCpu: Boolean,
)

/**
 * Thin Kotlin wrapper over the llama.cpp JNI bridge. Native methods are bound
 * by [JNI_OnLoad] with RegisterNatives, so the signatures here must match
 * kMethods in llama-jni.cpp exactly.
 */
class LlamaEngine {

    companion object {
        @Volatile
        var loadError: String? = null
            private set

        init {
            loadError = try {
                System.loadLibrary("llamajni")
                null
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
    private external fun nativeLoad(path: String, gpuLayers: Int, nCtx: Int, nThreads: Int, nBatch: Int): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeModelInfo(handle: Long): String
    private external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String
    private external fun nativeStart(handle: Long, prompt: String, nPredict: Int): Int
    private external fun nativeNext(handle: Long): String?
    private external fun nativeStop(handle: Long)

    val isLoaded: Boolean get() = handle != 0L
    val vulkanCompiled: Boolean get() = BuildConfig.VULKAN_COMPILED

    var backendList: String = "unknown"; private set
    var activeGpuLayers: Int = 0; private set
    var activeContext: Int = 0; private set

    fun init() {
        if (loadError != null) return
        nativeInit()
        backendList = runCatching { nativeBackends() }.getOrDefault("unknown")
    }

    fun supportsGpu(): Boolean =
        loadError == null && runCatching { nativeSupportsGpu() }.getOrDefault(false)

    fun lastError(): String =
        if (loadError != null) loadError!! else runCatching { nativeLastError() }.getOrDefault("")

    /**
     * Loads [path] for [accelerator], degrading gracefully:
     *   1. requested placement at 2048 context,
     *   2. requested placement at 1024 context,
     *   3. pure CPU at 1024 context (only if a GPU placement was requested).
     */
    fun load(path: String, accelerator: Accelerator, threads: Int): LoadResult {
        loadError?.let { return LoadResult(false, 0, 0, "", "Native library missing: $it", false) }
        unload()

        val layers = nativeLayerCount(path)
        if (layers < 0) return LoadResult(false, 0, 0, "", nativeLastError(), false)
        val nLayer = if (layers == 0) 32 else layers

        val wanted = when (accelerator) {
            Accelerator.CPU -> 0
            Accelerator.GPU -> nLayer + 1   // llama.cpp clamps to the real count
            Accelerator.CPU_GPU -> nLayer / 2
        }

        data class Attempt(val gpu: Int, val ctx: Int, val batch: Int)
        val attempts = buildList {
            add(Attempt(wanted, 2048, 256))
            add(Attempt(wanted, 1024, 128))
            if (wanted > 0) add(Attempt(0, 1024, 128))
        }

        var lastError = ""
        for (a in attempts) {
            val h = nativeLoad(path, a.gpu, a.ctx, threads, a.batch)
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
                    fellBackToCpu = wanted > 0 && a.gpu == 0,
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

    fun formatPrompt(history: List<Turn>): String {
        if (handle == 0L) return ""
        return nativeApplyTemplate(
            handle,
            history.map { it.role }.toTypedArray(),
            history.map { it.content }.toTypedArray(),
        )
    }

    /** Streams reply text. [onFirstToken] fires once, for time-to-first-token. */
    fun generate(prompt: String, maxTokens: Int = 1024): Flow<String> = flow {
        if (handle == 0L) return@flow
        if (nativeStart(handle, prompt, maxTokens) < 0) return@flow
        while (true) {
            val piece = nativeNext(handle) ?: break
            if (piece.isNotEmpty()) emit(piece)
        }
    }.flowOn(Dispatchers.Default)
}

/** One message in the conversation. */
data class Turn(val role: String, val content: String)
