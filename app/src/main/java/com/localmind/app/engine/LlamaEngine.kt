package com.localmind.app.engine

import com.localmind.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Where the model's transformer layers run. */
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

data class Turn(val role: String, val content: String)

/**
 * Kotlin side of the llama.cpp bridge.
 *
 * Every method below is bound by RegisterNatives in JNI_OnLoad. The native
 * table and this class must stay in exact agreement: one missing declaration
 * fails registration and makes the entire library unloadable.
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

        /** llama.cpp's own guidance: leave headroom, never use every core. */
        fun recommendedThreads(): Int =
            (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
    }

    private var handle: Long = 0L

    private external fun nativeInit()
    private external fun nativeLastError(): String
    private external fun nativeBackends(): String
    private external fun nativeSupportsGpu(): Boolean
    private external fun nativeLayerCount(path: String): Int
    private external fun nativeProbe(path: String): String
    private external fun nativeLoad(
        path: String, gpuLayers: Int, nCtx: Int, nThreads: Int, nBatch: Int, useMmap: Boolean,
    ): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeModelInfo(handle: Long): String
    private external fun nativeApplyTemplate(
        handle: Long, roles: Array<String>, contents: Array<String>,
    ): String
    private external fun nativeStart(handle: Long, prompt: String, nPredict: Int): Int
    private external fun nativeNext(handle: Long): String?
    private external fun nativeStop(handle: Long)

    val isLoaded: Boolean get() = handle != 0L
    val vulkanCompiled: Boolean get() = BuildConfig.VULKAN_COMPILED

    var backendList: String = "unknown"; private set
    var activeGpuLayers: Int = 0; private set
    var activeContext: Int = 0; private set
    var activeThreads: Int = 0; private set
    var activeMmap: Boolean = true; private set
    var lastProbe: String = ""; private set

    fun init() {
        if (loadError != null) return
        nativeInit()
        backendList = runCatching { nativeBackends() }.getOrDefault("unknown")
    }

    fun supportsGpu(): Boolean =
        loadError == null && runCatching { nativeSupportsGpu() }.getOrDefault(false)

    fun lastError(): String =
        loadError ?: runCatching { nativeLastError() }.getOrDefault("")

    fun probe(path: String): String =
        if (loadError != null) "" else runCatching { nativeProbe(path) }.getOrDefault("")

    /**
     * Loads [path], degrading step by step rather than giving up at the first
     * refusal. Each fallback targets a different real cause:
     *   - a smaller context and batch, for a device that cannot spare the KV cache
     *   - direct reads instead of mmap, for storage that refuses a large mapping
     *   - CPU placement, for a GPU driver that rejects the model
     */
    fun load(path: String, accelerator: Accelerator): LoadResult {
        loadError?.let {
            return LoadResult(false, 0, 0, "", "Inference library unavailable: $it", false)
        }
        unload()

        lastProbe = probe(path)
        val layers = nativeLayerCount(path)
        if (layers < 0) {
            return LoadResult(false, 0, 0, "", nativeLastError(), false)
        }
        val nLayer = if (layers == 0) 32 else layers
        val wanted = when (accelerator) {
            Accelerator.CPU -> 0
            Accelerator.GPU -> nLayer + 1          // +1 also offloads the output layer
            Accelerator.CPU_GPU -> (nLayer / 2).coerceAtLeast(1)
        }
        val threads = recommendedThreads()

        data class Attempt(val gpu: Int, val ctx: Int, val batch: Int, val mmap: Boolean)

        val attempts = buildList {
            add(Attempt(wanted, 2048, 256, true))
            add(Attempt(wanted, 1024, 128, true))
            add(Attempt(wanted, 1024, 128, false))
            if (wanted > 0) {
                add(Attempt(0, 2048, 256, true))
                add(Attempt(0, 1024, 128, true))
                add(Attempt(0, 1024, 128, false))
            }
        }.distinct()

        val errors = linkedSetOf<String>()
        for (a in attempts) {
            val h = nativeLoad(path, a.gpu, a.ctx, threads, a.batch, a.mmap)
            if (h != 0L) {
                handle = h
                activeGpuLayers = a.gpu
                activeContext = a.ctx
                activeThreads = threads
                activeMmap = a.mmap
                return LoadResult(
                    ok = true,
                    gpuLayers = a.gpu,
                    contextSize = a.ctx,
                    info = nativeModelInfo(h),
                    error = "",
                    fellBackToCpu = wanted > 0 && a.gpu == 0,
                )
            }
            val where = if (a.gpu > 0) "GPU x${a.gpu}" else "CPU"
            val how = if (a.mmap) "mapped" else "direct read"
            errors += "[$where, context ${a.ctx}, $how] " +
                nativeLastError().ifBlank { "the engine gave no reason" }
        }
        return LoadResult(false, 0, 0, "", errors.joinToString("\n\n"), false)
    }

    fun unload() {
        if (handle != 0L) {
            nativeFree(handle)
            handle = 0L
        }
        activeGpuLayers = 0
        activeContext = 0
        activeThreads = 0
        activeMmap = true
    }

    fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    fun formatPrompt(history: List<Turn>): String =
        if (handle == 0L) "" else nativeApplyTemplate(
            handle,
            history.map { it.role }.toTypedArray(),
            history.map { it.content }.toTypedArray(),
        )

    fun generate(prompt: String, maxTokens: Int = 1024): Flow<String> = flow {
        if (handle == 0L) return@flow
        if (nativeStart(handle, prompt, maxTokens) < 0) return@flow
        while (true) {
            val piece = nativeNext(handle) ?: break
            if (piece.isNotEmpty()) emit(piece)
        }
    }.flowOn(Dispatchers.Default)
}
