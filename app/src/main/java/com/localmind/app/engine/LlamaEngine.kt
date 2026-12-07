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
 * Every method below except nativeDeviceVulkanVersion is bound by
 * RegisterNatives in JNI_OnLoad. The Vulkan probe uses ordinary JNI name
 * lookup because it is compiled only into the GPU APK. A method registered in
 * C++ but missing here makes RegisterNatives fail the whole library, so the
 * two lists must always change together.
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

        /**
         * Threads for decoding, derived from the device itself.
         *
         * llama.cpp's own guidance is to leave headroom rather than claim every
         * core: the UI thread, the WebView renderer and the system still need
         * one. A fixed ceiling, however, punishes capable phones. A typical
         * 8-core mobile SoC pairs 4 performance cores with 4 efficiency cores,
         * and decoding is memory-bandwidth bound, so threads beyond the
         * performance cluster add scheduling cost without adding speed. Half
         * the reported cores tracks that split on 4, 6, 8 and 12-core parts
         * alike without naming a single chip, and two threads remain the floor
         * so a low-end device still works.
         */
        fun recommendedThreads(): Int {
            val cores = Runtime.getRuntime().availableProcessors()
            val half = cores / 2
            val leaveHeadroom = cores - 2
            return minOf(half, leaveHeadroom).coerceIn(2, 8)
        }

        /**
         * Chat-template control tokens that must never survive into stored
         * history. If one does, it is sent back to the model on the next turn
         * as ordinary text, the transcript stops being valid for that template,
         * and replies degrade into fragments. The JNI cutter keeps the same
         * list; both cover ChatML, Gemma 1-3, Gemma 4, Llama 3 and Phi.
         */
        private val TEMPLATE_MARKERS = listOf(
            "<|im_end|>", "<|im_start|>", "<end_of_turn>", "<start_of_turn>",
            "<|eot_id|>", "<|start_header_id|>", "<|end_header_id|>",
            "<|endoftext|>", "<|end|>", "</s>", "<s>",
            "<|user|>", "<|assistant|>", "<|system|>",
            // Gemma 4 control tokens.
            "<|turn>", "<turn|>", "<|think|>", "<|channel>", "<channel|>",
            "<|tool|>", "<tool|>", "<|tool_call>", "<tool_call|>",
            "<|tool_response>", "<tool_response|>",
        )

        fun stripTemplateMarkers(text: String): String {
            if (text.isEmpty()) return text
            var out = text
            for (marker in TEMPLATE_MARKERS) {
                if (out.contains(marker)) out = out.replace(marker, "")
            }
            return out.trimEnd()
        }
    }

    private var handle: Long = 0L

    private external fun nativeInit()
    private external fun nativeLastError(): String
    private external fun nativeBackends(): String
    private external fun nativeSupportsGpu(): Boolean
    private external fun nativeDeviceVulkanVersion(): Int
    private external fun nativeLayerCount(path: String): Int
    private external fun nativeProbe(path: String): String
    private external fun nativeLoad(
        path: String, gpuLayers: Int, nCtx: Int, nThreads: Int, nBatch: Int, useMmap: Boolean,
    ): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeSetSampling(
        handle: Long, temp: Float, topK: Int, topP: Float, minP: Float,
        repeatPenalty: Float, repeatLastN: Int,
    )
    private external fun nativeReusedTokens(handle: Long): Int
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
    var modelLayers: Int = 0; private set
    var requestedGpuLayers: Int = 0; private set
    var fitGpuLayers: Int = 0; private set

    /** Sampling applied to every load and every reply. Defaults to Auto. */
    var sampling: SamplingSettings = SamplingPreset.DEFAULT.settings; private set

    /** Prompt tokens of the last reply that were served from memory. */
    var lastPromptTokens: Int = 0; private set
    var lastReusedTokens: Int = 0; private set

    /**
     * Tokens decoded in the reply being generated.
     *
     * This is the real token count. Counting emitted strings instead
     * undercounts badly: the native side returns an empty string while a UTF-8
     * sequence is incomplete, and buffers text whenever a stop marker might
     * still be forming, so one visible chunk can cover many tokens.
     */
    var lastGeneratedTokens: Int = 0; private set

    /** Whether the loaded model's own template accepts a system role. */
    var supportsSystemRole: Boolean = true; private set

    fun init() {
        if (loadError != null) return
        nativeInit()
        backendList = runCatching { nativeBackends() }.getOrDefault("unknown")
    }

    fun supportsGpu(): Boolean =
        loadError == null && runCatching { nativeSupportsGpu() }.getOrDefault(false)

    /** Packed VK_MAKE_API_VERSION reported by the physical GPU, or 0. */
    fun deviceVulkanVersion(): Int =
        if (!vulkanCompiled || loadError != null) 0
        else runCatching { nativeDeviceVulkanVersion() }.getOrDefault(0)

    fun lastError(): String =
        loadError ?: runCatching { nativeLastError() }.getOrDefault("")

    fun probe(path: String): String =
        if (loadError != null) "" else runCatching { nativeProbe(path) }.getOrDefault("")

    /**
     * Changes how tokens are chosen. Takes effect on the next reply and never
     * reloads the model, so switching presets is instant.
     */
    fun setSampling(settings: SamplingSettings) {
        sampling = settings
        applySampling()
    }

    private fun applySampling() {
        if (handle == 0L) return
        val s = sampling
        runCatching {
            nativeSetSampling(handle, s.temp, s.topK, s.topP, s.minP, s.repeatPenalty, s.repeatLastN)
        }
    }

    fun load(
        path: String,
        accelerator: Accelerator,
        freeRamBytes: Long = Long.MAX_VALUE,
        fileBytes: Long = 0L,
    ): LoadResult {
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
        modelLayers = nLayer

        val perLayer = if (fileBytes > 0L && nLayer > 0) fileBytes / nLayer else 0L
        val gpuHeadroom = 640L shl 20
        val fit = if (perLayer > 0L)
            (((freeRamBytes - gpuHeadroom) / perLayer).toInt()).coerceIn(0, nLayer + 1)
        else
            nLayer + 1
        fitGpuLayers = fit

        val requested = when (accelerator) {
            Accelerator.CPU -> 0
            Accelerator.GPU -> nLayer + 1
            Accelerator.CPU_GPU -> (nLayer / 2).coerceAtLeast(1)
        }
        requestedGpuLayers = requested

        val wanted = if (requested == 0) 0 else minOf(requested, fit)
        val threads = recommendedThreads()

        data class Attempt(val gpu: Int, val ctx: Int, val batch: Int, val mmap: Boolean)

        val attempts = buildList {
            if (wanted > 0) {
                add(Attempt(wanted, 1024, 64, true))
                add(Attempt(wanted, 512, 64, true))
                val fewer = (wanted / 2).coerceAtLeast(1)
                if (fewer < wanted) add(Attempt(fewer, 1024, 64, true))
            }
            add(Attempt(0, 2048, 256, true))
            add(Attempt(0, 1024, 128, true))
            add(Attempt(0, 1024, 128, false))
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
                supportsSystemRole = probeSystemRole()
                applySampling()
                return LoadResult(
                    ok = true,
                    gpuLayers = a.gpu,
                    contextSize = a.ctx,
                    info = nativeModelInfo(h),
                    error = "",
                    fellBackToCpu = requested > 0 && a.gpu == 0,
                )
            }
            val where = if (a.gpu > 0) "GPU x${a.gpu}" else "CPU"
            val how = if (a.mmap) "mapped" else "direct read"
            errors += "[$where, context ${a.ctx}, $how] " +
                nativeLastError().ifBlank { "the engine gave no reason" }
        }
        return LoadResult(false, 0, 0, "", errors.joinToString("\n\n"), false)
    }

    /**
     * Asks the model's own template to format a system turn once, at load time.
     *
     * Several widely used templates, Gemma's among them, have no system role
     * and make the formatter fail outright. Discovering that here means a user
     * who sets a system prompt gets it silently dropped on those models instead
     * of an unusable chat.
     */
    private fun probeSystemRole(): Boolean {
        if (handle == 0L) return false
        val formatted = runCatching {
            nativeApplyTemplate(
                handle,
                arrayOf("system", "user"),
                arrayOf("probe", "probe"),
            )
        }.getOrDefault("")
        return formatted.isNotBlank()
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
        lastPromptTokens = 0
        lastReusedTokens = 0
        lastGeneratedTokens = 0
        supportsSystemRole = true
    }

    fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    /**
     * Renders the transcript with the model's own chat template.
     *
     * The system prompt is included only when this model's template accepts
     * one; if the formatter still fails with it, the transcript is rendered
     * again without it rather than returning nothing.
     */
    fun formatPrompt(history: List<Turn>, systemPrompt: String = ""): String {
        if (handle == 0L) return ""
        val clean = history
            .map { Turn(it.role, stripTemplateMarkers(it.content)) }
            .filter { it.content.isNotBlank() }
        if (clean.isEmpty()) return ""

        val system = systemPrompt.trim()
        if (system.isNotEmpty() && supportsSystemRole) {
            val withSystem = listOf(Turn("system", system)) + clean
            val formatted = render(withSystem)
            if (formatted.isNotBlank()) return formatted
            supportsSystemRole = false
        }
        return render(clean)
    }

    private fun render(turns: List<Turn>): String = runCatching {
        nativeApplyTemplate(
            handle,
            turns.map { it.role }.toTypedArray(),
            turns.map { it.content }.toTypedArray(),
        )
    }.getOrDefault("")

    /** maxTokens <= 0 uses the active preset's reply limit. */
    fun generate(prompt: String, maxTokens: Int = 0): Flow<String> = flow {
        if (handle == 0L) return@flow
        val limit = if (maxTokens > 0) maxTokens else sampling.maxTokens
        lastGeneratedTokens = 0
        val n = nativeStart(handle, prompt, limit)
        if (n < 0) return@flow
        lastPromptTokens = n
        lastReusedTokens = runCatching { nativeReusedTokens(handle) }.getOrDefault(0)
        while (true) {
            val piece = nativeNext(handle) ?: break
            // One decode step happened, whether or not it produced visible text.
            lastGeneratedTokens++
            if (piece.isEmpty()) continue
            val clean = stripTemplateMarkers(piece)
            if (clean.isNotEmpty()) emit(clean)
        }
    }.flowOn(Dispatchers.Default)
}
