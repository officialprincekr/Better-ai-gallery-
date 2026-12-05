package com.orimind.gguflite

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

enum class Backend { CPU, GPU, CPU_GPU }

class LlamaBridge {
    companion object {
        init { System.loadLibrary("gguflite") }
    }

    private var handle: Long = 0L

    external fun nativeInit()
    external fun nativeLayerCount(path: String): Int
    external fun nativeLoadModel(path: String, nGpuLayers: Int, nCtx: Int, nThreads: Int): Long
    external fun nativeFree(handle: Long)
    external fun nativeApplyTemplate(handle: Long, roles: Array<String>, contents: Array<String>): String
    external fun nativeStart(handle: Long, prompt: String): Int
    external fun nativeNext(handle: Long): String?
    external fun nativeStop(handle: Long)

    fun init() = nativeInit()

    val isLoaded: Boolean get() = handle != 0L

    /** True only when the Vulkan GPU backend was compiled into this APK. */
    val vulkanCompiled: Boolean get() = BuildConfig.VULKAN_COMPILED

    /** Layer placement actually used by the last successful load. */
    var activeGpuLayers: Int = 0
        private set

    /**
     * Loads [path] with the chosen [backend]. Frees any model already open.
     *
     * CPU     -> 0 GPU layers
     * GPU     -> every transformer layer offloaded to Vulkan
     * CPU_GPU -> half the layers on GPU, half on CPU
     *
     * If a GPU mode fails to load (driver/VRAM limits), it retries on CPU so the
     * app stays usable instead of leaving the user with a dead screen.
     */
    fun load(path: String, backend: Backend, nCtx: Int = 4096): Boolean {
        unload()
        val layers = nativeLayerCount(path).let { if (it <= 0) 999 else it }
        val requested = when {
            !vulkanCompiled         -> 0
            backend == Backend.CPU  -> 0
            backend == Backend.GPU  -> layers
            else                    -> layers / 2
        }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        handle = nativeLoadModel(path, requested, nCtx, threads)
        if (handle != 0L) { activeGpuLayers = requested; return true }

        if (requested > 0) {
            handle = nativeLoadModel(path, 0, nCtx, threads)
            if (handle != 0L) { activeGpuLayers = 0; return true }
        }
        return false
    }

    fun unload() {
        if (handle != 0L) { nativeFree(handle); handle = 0L }
    }

    fun stop() { if (handle != 0L) nativeStop(handle) }

    /**
     * Formats [messages] with the model's own chat template from GGUF metadata.
     * Falls back to ChatML when the model ships no template.
     */
    fun formatPrompt(messages: List<Pair<String, String>>): String {
        if (handle == 0L) return ""
        val roles = messages.map { it.first }.toTypedArray()
        val contents = messages.map { it.second }.toTypedArray()
        val applied = runCatching { nativeApplyTemplate(handle, roles, contents) }.getOrDefault("")
        if (applied.isNotEmpty()) return applied
        return buildString {
            for ((role, text) in messages) append("<|im_start|>$role\n$text<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    /** Streams the reply token by token, off the main thread. */
    fun generate(prompt: String): Flow<String> = flow {
        if (handle == 0L) return@flow
        if (nativeStart(handle, prompt) <= 0) return@flow
        while (true) {
            val piece = nativeNext(handle) ?: break
            if (piece.isNotEmpty()) emit(piece)
        }
    }.flowOn(Dispatchers.Default)
}
