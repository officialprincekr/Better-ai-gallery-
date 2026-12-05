package com.localmind.app.engine

import com.localmind.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

enum class Accelerator { CPU, GPU, CPU_GPU }

data class LoadResult(
    val ok: Boolean,
    val gpuLayers: Int,
    val contextSize: Int,
    val info: String,
    val error: String,
    val fellBackToCpu: Boolean,
)

class LlamaEngine {
    companion object {
        @Volatile var loadError: String? = null
            private set
        init {
            loadError = try { System.loadLibrary("llamajni"); null }
            catch (t: Throwable) { t.message ?: t.toString() }
        }
    }

    private var handle: Long = 0L

    private external fun nativeInit()
    private external fun nativeLastError(): String
    private external fun nativeBackends(): String
    private external fun nativeSupportsGpu(): Boolean
    private external fun nativeLayerCount(path: String): Int
    private external fun nativeLoad(path: String, gpuLayers: Int, nCtx: Int, nThreads: Int, nBatch: Int, useMmap: Boolean): Long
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
    var activeMmap: Boolean = true; private set

    fun init() {
        if (loadError != null) return
        nativeInit()
        backendList = runCatching { nativeBackends() }.getOrDefault("unknown")
    }

    fun supportsGpu(): Boolean = loadError == null && runCatching { nativeSupportsGpu() }.getOrDefault(false)
    fun lastError(): String = loadError ?: runCatching { nativeLastError() }.getOrDefault("")

    fun load(path: String, accelerator: Accelerator, threads: Int): LoadResult {
        loadError?.let { return LoadResult(false, 0, 0, "", "Native library missing: $it", false) }
        unload()

        val layers = nativeLayerCount(path)
        if (layers < 0) return LoadResult(false, 0, 0, "", nativeLastError(), false)
        val nLayer = if (layers == 0) 32 else layers
        val wanted = when (accelerator) {
            Accelerator.CPU -> 0
            Accelerator.GPU -> nLayer + 1
            Accelerator.CPU_GPU -> (nLayer / 2).coerceAtLeast(1)
        }

        data class Attempt(val gpu: Int, val ctx: Int, val batch: Int, val mmap: Boolean)
        val attempts = buildList {
            // File providers and some Android kernels can reject a large mmap even when RAM is sufficient.
            add(Attempt(wanted, 2048, 256, true))
            add(Attempt(wanted, 1024, 128, true))
            add(Attempt(wanted, 1024, 128, false))
            if (wanted > 0) {
                add(Attempt(0, 1024, 128, true))
                add(Attempt(0, 1024, 128, false))
            }
        }.distinct()

        val errors = mutableListOf<String>()
        for (a in attempts) {
            val h = nativeLoad(path, a.gpu, a.ctx, threads, a.batch, a.mmap)
            if (h != 0L) {
                handle = h
                activeGpuLayers = a.gpu
                activeContext = a.ctx
                activeMmap = a.mmap
                return LoadResult(true, a.gpu, a.ctx, nativeModelInfo(h), "", wanted > 0 && a.gpu == 0)
            }
            val e = nativeLastError().ifBlank { "Unknown native load failure" }
            errors += "${if (a.gpu > 0) "GPU ${a.gpu}" else "CPU"}, ctx ${a.ctx}, ${if (a.mmap) "mmap" else "direct"}: $e"
        }
        return LoadResult(false, 0, 0, "", errors.distinct().joinToString("\n"), false)
    }

    fun unload() {
        if (handle != 0L) { nativeFree(handle); handle = 0L }
        activeGpuLayers = 0; activeContext = 0; activeMmap = true
    }
    fun stop() { if (handle != 0L) nativeStop(handle) }

    fun formatPrompt(history: List<Turn>): String = if (handle == 0L) "" else nativeApplyTemplate(
        handle, history.map { it.role }.toTypedArray(), history.map { it.content }.toTypedArray()
    )

    fun generate(prompt: String, maxTokens: Int = 1024): Flow<String> = flow {
        if (handle == 0L || nativeStart(handle, prompt, maxTokens) < 0) return@flow
        while (true) {
            val piece = nativeNext(handle) ?: break
            if (piece.isNotEmpty()) emit(piece)
        }
    }.flowOn(Dispatchers.Default)
}

data class Turn(val role: String, val content: String)
