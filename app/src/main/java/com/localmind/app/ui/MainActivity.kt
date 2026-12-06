package com.localmind.app.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.localmind.app.BuildConfig
import com.localmind.app.R
import com.localmind.app.databinding.ActivityMainBinding
import com.localmind.app.engine.Accelerator
import com.localmind.app.engine.LlamaEngine
import com.localmind.app.engine.LoadResult
import com.localmind.app.engine.ModelStore
import com.localmind.app.engine.Turn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        const val PREFS = "localmind"

        /**
         * Path of the model currently being handed to llama.cpp. Present at
         * startup means the previous attempt never returned, which on Android
         * means the process was killed rather than that the load failed.
         */
        const val KEY_LOADING = "loading_path"

        /** Mode of the load that was in flight, for the post-kill report. */
        const val KEY_LOADING_MODE = "loading_mode"

        // ggml-vulkan in the pinned llama.cpp v1.1.1 engine requires Vulkan
        // 1.2: ggml_vk_instance_init() aborts the process below that, and a
        // driver that reports less can fault inside its own 1.2 code paths.
        const val MIN_VULKAN_VERSION = (1 shl 22) or (2 shl 12)

        /**
         * Advisory memory estimate only. GGUF weights are memory-mapped, so
         * file size plus this overhead must never be used as a hard load gate.
         */
        fun overheadFor(modelBytes: Long): Long = (modelBytes / 10) + (256L shl 20)
    }

    private data class GpuCapability(
        val available: Boolean,
        val version: String,
        val reason: String,
    )

    private lateinit var b: ActivityMainBinding
    private val engine = LlamaEngine()
    private lateinit var store: ModelStore
    private lateinit var gpuCapability: GpuCapability
    private val loadMutex = Mutex()

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private var modelPath: String? = null
    private var accelerator = Accelerator.CPU
    private var genJob: Job? = null
    private var diagnostics = ""
    private val history = mutableListOf<Turn>()

    /** System bar and IME insets, kept apart so either can update alone. */
    private var barTop = 0
    private var barBottom = 0
    private var imeBottom = 0
    private var measuredKeyboard = 0

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importModel(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge to edge only where IME insets are actually reported. Below API 30
        // turning decor fitting off also disables the adjustResize behaviour that
        // lifts the composer, which left the input bar stuck at the bottom.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        setSupportActionBar(b.toolbar)
        applyInsets()
        installKeyboardFallback()

        store = ModelStore(this)
        engine.init()
        LlamaEngine.loadError?.let {
            b.tvModel.text = getString(R.string.engine_error_title)
            alert(getString(R.string.engine_error_title), "The inference library did not load:\n\n$it")
        }

        // Capability detection is device-driven, not phone-model-driven. A GPU
        // APK exposes acceleration on every phone whose actual GPU driver and
        // llama.cpp backend both qualify, while older drivers get a safe
        // CPU-only UI instead of a native crash.
        gpuCapability = detectGpuCapability()
        setupAcceleratorSpinner()
        setupWebView()
        setGeneratingUi(false)

        b.modelCard.setOnClickListener { showDiagnostics() }
        b.btnImport.setOnClickListener { picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { engine.stop() }
        b.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSend(); true } else false
        }
        // Focusing the field must bring the newest message and the composer into
        // view together, not just open the keyboard over them.
        b.etInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) b.root.postDelayed({ scrollChatToEnd() }, 250)
        }

        restoreLastModel()
    }

    // ------------------------------------------------------------- startup

    /**
     * Reopens the model used last, unless that model is what closed the app.
     *
     * A load that exhausts memory does not return an error. Android's
     * low-memory killer takes the process, so nothing here runs again until the
     * next launch, where auto-loading the same file repeats the kill. The
     * marker breaks that cycle: it is written before the native call and
     * cleared once the call returns, so finding it means the previous attempt
     * died rather than failed.
     */
    private fun restoreLastModel() {
        val last = store.lastModel() ?: return
        val died = prefs.getString(KEY_LOADING, null)
        val diedMode = prefs.getString(KEY_LOADING_MODE, null)
        prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()

        modelPath = last.absolutePath

        if (died == last.absolutePath) {
            val exit = lastExitReason()
            val advice = killedAdvice(last, diedMode, exit)
            // Keep the report so the Copy button works after a kill, when no
            // load ever finished to build normal diagnostics.
            diagnostics = killedDiagnostics(last, diedMode, exit)
            b.tvModel.text = getString(R.string.load_killed_short)
            alert(getString(R.string.load_killed_title), advice)
            return
        }
        reload()
    }

    /**
     * Android's own record of why the previous main process ended. WebView and
     * isolated helper exits are deliberately ignored; they otherwise produce
     * misleading reports such as "isolated not needed" with zero memory.
     */
    private fun lastExitReason(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "not available (needs Android 11 or newer)"
        }
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = runCatching {
            am.getHistoricalProcessExitReasons(packageName, 0, 10)
                .firstOrNull { it.processName == packageName }
        }.getOrNull() ?: return "not recorded for LocalMind's main process"

        val reason = when (info.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY (Android killed it to free RAM)"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE CRASH (engine or GPU driver)"
            ApplicationExitInfo.REASON_CRASH -> "JAVA CRASH"
            ApplicationExitInfo.REASON_SIGNALED -> "KILLED BY SIGNAL"
            ApplicationExitInfo.REASON_ANR -> "NOT RESPONDING"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE RESOURCE USE"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "CLOSED BY USER"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXITED ITSELF"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> "code ${info.reason}"
        }
        return buildString {
            append(reason)
            append("\nSignal/status: ${info.status}")
            info.description?.takeIf { it.isNotBlank() }?.let { append("\nDetail: $it") }
            append("\nMemory at exit: PSS ${fmt(info.pss * 1024)}, RSS ${fmt(info.rss * 1024)}")
        }
    }

    /** Explains a process kill, which leaves no engine error to quote. */
    private fun killedAdvice(f: File, mode: String?, exit: String): String = buildString {
        append("Loading ")
        append(f.name)
        append(" (")
        append(fmt(f.length()))
        append(")")
        if (mode != null) append(" in $mode mode")
        append(" closed LocalMind last time.\n\n")
        append("Android's reason:\n")
        append(exit)
        append("\n\nThis phone has ")
        append(fmt(freeRam()))
        append(" free right now.\n\n")
        append("LocalMind has not re-opened that model, so the app stays usable. ")
        append("Tap the model card and press Copy to send this report.")
    }

    private fun killedDiagnostics(f: File, mode: String?, exit: String): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} free\n")
        append("Vulkan: ${gpuCapability.version}\n")
        append("GPU availability: ${gpuCapability.reason}\n\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Mode when it died: ${mode ?: "unknown"}\n\n")
        append("Previous exit:\n$exit")
    }

    /** Conservative advisory estimate, not a load limit. */
    private fun budget(): Long = ((freeRam() - (256L shl 20)) * 10 / 11).coerceAtLeast(0)

    // ------------------------------------------------------------- insets

    /**
     * On API 30 and above the IME inset is authoritative. Older releases resize
     * the window instead, so only the system bars are padded there.
     */
    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            barTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) bars.top else 0
            barBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) bars.bottom else 0
            imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            applyBottomPadding()
            insets
        }
    }

    /**
     * Some keyboards, and some manufacturer skins, report a zero IME inset even
     * on recent releases. Measuring the visible window frame catches those, so
     * the composer is never left under the keyboard.
     */
    private fun installKeyboardFallback() {
        b.root.viewTreeObserver.addOnGlobalLayoutListener {
            val visible = Rect()
            b.root.getWindowVisibleDisplayFrame(visible)
            val screenHeight = b.root.rootView.height
            val hidden = screenHeight - visible.bottom
            val measured = if (hidden > screenHeight * 0.15) hidden else 0
            if (measured != measuredKeyboard) {
                measuredKeyboard = measured
                applyBottomPadding()
                if (measured > 0) scrollChatToEnd()
            }
        }
    }

    private fun applyBottomPadding() {
        val keyboard = maxOf(imeBottom, measuredKeyboard)
        val bottom = if (keyboard > 0) keyboard else barBottom
        b.root.updatePadding(top = barTop, bottom = bottom)
    }

    private fun scrollChatToEnd() {
        b.webChat.evaluateJavascript("if(window.scrollToEnd)scrollToEnd();", null)
    }

    // ------------------------------------------------------------- setup

    /**
     * Decides whether this phone can really run the Vulkan backend.
     *
     * Two independent numbers are consulted and the lower one wins:
     *
     *  1. PackageManager's FEATURE_VULKAN_HARDWARE_VERSION, a platform-wide
     *     declaration. It is cheap but optimistic: Android frequently reports
     *     1.3 on devices whose GPU driver implements only 1.1.
     *  2. The apiVersion each VkPhysicalDevice reports, read by the probe in
     *     vulkan-probe.cpp using Vulkan 1.0 calls only. This is what the engine
     *     actually has to run against, so it is authoritative.
     *
     * Relying on (1) alone is why a driver at 1.1.128 still saw GPU modes and
     * then crashed. No phone model or GPU name appears anywhere in this logic.
     */
    private fun detectGpuCapability(): GpuCapability {
        if (!engine.vulkanCompiled) {
            return GpuCapability(false, "not compiled", "unavailable in this CPU-only APK")
        }
        if (LlamaEngine.loadError != null) {
            return GpuCapability(false, "unknown", "unavailable because the inference library did not load")
        }

        val declared = packageManager.systemAvailableFeatures.firstOrNull {
            it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
        }?.version ?: 0
        val driver = engine.deviceVulkanVersion()

        if (declared <= 0 && driver <= 0) {
            return GpuCapability(false, "not available", "unavailable because this device exposes no Vulkan GPU")
        }

        // The driver's own number decides when it is known; the declaration is
        // only a fallback for a device where the probe could not open Vulkan.
        val effective = if (driver > 0) driver else declared
        val version = buildString {
            append(if (driver > 0) "driver ${formatVulkanVersion(driver)}" else "driver unknown")
            if (declared > 0) append(", Android declares ${formatVulkanVersion(declared)}")
        }

        if (effective < MIN_VULKAN_VERSION) {
            return GpuCapability(
                false,
                version,
                "unavailable: llama.cpp's Vulkan backend needs Vulkan 1.2, and this GPU driver " +
                    "reports ${formatVulkanVersion(effective)}. The app stays on CPU, which is " +
                    "why GPU modes are not listed.",
            )
        }

        val backendReady = runCatching { engine.supportsGpu() }.getOrDefault(false)
        return if (backendReady) {
            GpuCapability(true, version, "available ($version, llama.cpp GPU backend ready)")
        } else {
            GpuCapability(false, version, "unavailable: llama.cpp did not find a usable GPU backend")
        }
    }

    private fun setupAcceleratorSpinner() {
        // Only offer modes this installed APK and this phone can honour. This
        // is a general capability gate: qualifying Vulkan 1.2+ phones get all
        // three modes; older or CPU-only devices remain stable on CPU.
        val labels = if (gpuCapability.available)
            listOf("CPU", "GPU", "CPU + GPU (balanced)")
        else
            listOf("CPU")

        b.spinnerBackend.adapter = ArrayAdapter(this, R.layout.item_spinner, labels)
            .also { it.setDropDownViewResource(R.layout.item_spinner) }
        b.spinnerBackend.isEnabled = labels.size > 1

        if (engine.vulkanCompiled && !gpuCapability.available) {
            b.tvStats.text = "GPU unavailable on this device"
        }

        b.spinnerBackend.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val picked = Accelerator.entries[pos]
                if (picked == accelerator) return
                accelerator = picked
                if (modelPath != null) reload()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    }

    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(false)
        b.webChat.settings.javaScriptEnabled = true
        b.webChat.settings.allowFileAccess = true
        b.webChat.setBackgroundColor(Color.BLACK)
        b.webChat.addJavascriptInterface(object {
            @JavascriptInterface
            fun copyText(text: String) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("localmind", text))
                runOnUiThread { toast(getString(R.string.copied)) }
            }
        }, "Android")
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    // ------------------------------------------------------------- model I/O

    private fun importModel(uri: Uri) {
        b.tvModel.text = getString(R.string.copying_model)
        b.btnImport.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { store.import(uri) }
            b.btnImport.isEnabled = true
            when (result) {
                is ModelStore.ImportResult.Success -> {
                    modelPath = result.file.absolutePath
                    reload()
                }
                is ModelStore.ImportResult.NotEnoughSpace -> {
                    b.tvModel.text = getString(R.string.import_failed)
                    alert("Not enough storage",
                        "This model needs ${fmt(result.needed)} but only ${fmt(result.free)} is free.")
                }
                is ModelStore.ImportResult.Truncated -> {
                    b.tvModel.text = getString(R.string.import_failed)
                    alert("The copy stopped early",
                        "Only ${fmt(result.copied)} of ${fmt(result.expected)} arrived.\n\n" +
                            "Move the .gguf to this phone's internal storage, then import it from " +
                            "there. Cloud folders such as Drive often stop partway.")
                }
                is ModelStore.ImportResult.Failed -> {
                    b.tvModel.text = getString(R.string.import_failed)
                    alert(getString(R.string.import_failed), result.reason)
                }
            }
        }
    }

    private fun reload() {
        val path = modelPath ?: return
        val want = accelerator
        val f = File(path)

        // Defence in depth for restored state or future callers: an unsupported
        // device must never reach native GPU initialisation even if the UI was
        // bypassed. CPU remains available for every readable GGUF.
        if (want != Accelerator.CPU && !gpuCapability.available) {
            accelerator = Accelerator.CPU
            b.spinnerBackend.setSelection(0)
            alert("GPU unavailable", gpuCapability.reason)
            return
        }

        // GGUF weights are memory-mapped and paged on demand. A file can be
        // larger than ActivityManager.availMem and still load successfully, as
        // these Gemma 4 test models already proved on this device. CPU mode is
        // never gated. GPU buffers are not evictable, so the engine caps the
        // number of offloaded layers to what free RAM can hold.
        b.tvModel.text = getString(R.string.loading_model, f.name, want.label())
        b.tvStats.text = ""
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false

        lifecycleScope.launch {
            engine.stop()
            genJob?.cancelAndJoin()
            loadMutex.withLock {
                // Survives a process kill; cleared as soon as the call returns,
                // however it returned. This must be synchronous: apply() can be
                // lost if Android kills the process during the native load.
                prefs.edit()
                    .putString(KEY_LOADING, path)
                    .putString(KEY_LOADING_MODE, want.label())
                    .commit()
                val free = freeRam()
                val size = f.length()
                val startedAt = SystemClock.elapsedRealtime()
                val r = withContext(Dispatchers.Default) { engine.load(path, want, free, size) }
                loadSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
                prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()

                b.btnImport.isEnabled = true
                b.btnSend.isEnabled = r.ok
                diagnostics = buildDiagnostics(f, r, free)
                b.tvModel.text = when {
                    !r.ok -> getString(R.string.load_failed_short)
                    r.gpuLayers > 0 ->
                        "${f.name}  ·  ${r.gpuLayers}/${engine.modelLayers} layers on GPU  ·  ctx ${r.contextSize}"
                    else ->
                        "${f.name}  ·  CPU, ${engine.activeThreads} threads  ·  ctx ${r.contextSize}"
                }
                if (!r.ok) alert(getString(R.string.load_failed_title), loadAdvice(f, r))
                else if (r.fellBackToCpu) toast(getString(R.string.load_falling_back_cpu))
            }
        }
    }

    // ------------------------------------------------------------- chat

    private var loadSeconds = 0.0
    private var lastFirstTokenSeconds = 0.0
    private var lastTokensPerSecond = 0.0

    /**
     * Stop belongs to generation only, and an idle Stop button has repeatedly
     * been read as "the app is stuck". Send is the opposite: enabled only when
     * a model is loaded and nothing is being generated.
     */
    private fun setGeneratingUi(active: Boolean) {
        b.btnStop.isEnabled = active
        b.btnStop.visibility = if (active) View.VISIBLE else View.GONE
        b.btnSend.visibility = if (active) View.GONE else View.VISIBLE
        b.btnSend.isEnabled = !active && engine.isLoaded
    }

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        if (!engine.isLoaded || loadMutex.isLocked) { toast(getString(R.string.model_not_ready)); return }

        b.etInput.setText("")
        history.add(Turn("user", text))
        addMessage("user", text)
        addMessage("assistant", "")

        val prompt = engine.formatPrompt(history)
        val sb = StringBuilder()
        var tokens = 0
        val started = SystemClock.elapsedRealtime()
        lastFirstTokenSeconds = 0.0
        setGeneratingUi(true)
        // A slow device can take tens of seconds before the first token. An
        // empty bubble with no counter looks identical to a hang, so the wait
        // is reported from the first second instead of from the first token.
        b.tvStats.text = getString(R.string.generating_waiting)

        genJob = lifecycleScope.launch {
            try {
                engine.generate(prompt).collect { piece ->
                    sb.append(piece)
                    tokens++
                    if (tokens == 1) {
                        lastFirstTokenSeconds =
                            (SystemClock.elapsedRealtime() - started) / 1000.0
                    }
                    streamAssistant(sb.toString())
                    updateStats(tokens, started)
                }
                updateStats(tokens, started)
                if (sb.isBlank()) streamAssistant("_(no output, try a shorter question)_")
                else history.add(Turn("assistant", sb.toString()))
            } finally {
                // Finalises any equation that was held back mid stream.
                b.webChat.evaluateJavascript("if(window.finishLast)finishLast();", null)
                setGeneratingUi(false)
            }
        }
    }

    private fun updateStats(tokens: Int, startedMs: Long) {
        val secs = (SystemClock.elapsedRealtime() - startedMs) / 1000.0
        val tps = if (secs > 0) tokens / secs else 0.0
        lastTokensPerSecond = tps
        b.tvStats.text = String.format(
            Locale.US,
            "%d tokens  ·  %.2f per second  ·  first token %.1fs",
            tokens, tps, lastFirstTokenSeconds,
        )
    }

    private fun addMessage(role: String, md: String) =
        b.webChat.evaluateJavascript(
            "addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});", null)

    private fun streamAssistant(md: String) =
        b.webChat.evaluateJavascript("updateLast(${JSONObject.quote(md)});", null)

    // ------------------------------------------------------------- diagnostics

    /**
     * llama.cpp's own message leads. The suggestions that follow are filtered
     * to the ones this failure and this device actually support, so the dialog
     * stops listing causes that cannot apply.
     */
    private fun loadAdvice(f: File, r: LoadResult): String = buildString {
        append(r.error.ifBlank { "The engine refused the file without giving a reason." })

        val tips = mutableListOf<String>()
        val free = freeRam()
        if (f.length() > free) {
            tips += "Android currently reports ${fmt(free)} free for this ${fmt(f.length())} model. " +
                "Close other apps or retry with a smaller context/model if loading keeps failing."
        }
        if (engine.lastProbe.contains("unreadable")) {
            tips += "The file header could not be read, which usually means the copy is incomplete " +
                "or the file is not a GGUF."
        }
        if (accelerator != Accelerator.CPU) {
            tips += "Switch the selector to CPU: this device's GPU driver may reject the model."
        }
        if (tips.isEmpty()) {
            tips += "Try a smaller model (1B to 3B, Q4_K_M), then re-copy the file in case the " +
                "transfer stopped early."
        }
        append("\n\n")
        tips.forEachIndexed { i, t -> append("${i + 1}. $t\n") }
        append("\nModel: ${f.name}, ${fmt(f.length())}")
        if (engine.lastProbe.isNotBlank()) append("\nContents: ${engine.lastProbe}")
    }

    private fun buildDiagnostics(f: File, r: LoadResult, freeAtLoad: Long): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("ABI: ${Build.SUPPORTED_ABIS.joinToString()}\n")
        append("Cores: ${Runtime.getRuntime().availableProcessors()}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} free (${fmt(freeAtLoad)} at load)\n")
        append("Vulkan: ${gpuCapability.version}\n")
        append("GPU availability: ${gpuCapability.reason}\n")
        append("Backends: ${engine.backendList}\n")
        append("GPU offload supported: ${engine.supportsGpu()}\n\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Contents: ${engine.lastProbe.ifBlank { "not probed" }}\n")
        append("Requested: ${accelerator.label()}\n")
        append("GPU layers: model ${engine.modelLayers}, requested ${engine.requestedGpuLayers}, ")
        append("fit in free RAM ${engine.fitGpuLayers}, loaded ${r.gpuLayers}\n")
        append("Loaded: ${r.ok}\n")
        if (r.ok) {
            append("Running: ${r.gpuLayers} GPU layers, context ${r.contextSize}, ")
            append("${engine.activeThreads} threads, ${if (engine.activeMmap) "mapped" else "direct read"}\n")
            append(String.format(Locale.US, "Load took: %.1f s\n", loadSeconds))
            if (lastTokensPerSecond > 0.0) {
                append(String.format(
                    Locale.US,
                    "Last reply: %.2f tokens/s, first token after %.1f s\n",
                    lastTokensPerSecond, lastFirstTokenSeconds,
                ))
            } else {
                append("Last reply: nothing generated yet\n")
            }
            append(r.info)
            if (r.fellBackToCpu) append("\nNote: GPU was requested but the engine fell back to CPU.")
        }
        if (r.error.isNotBlank()) append("\n\nAttempts:\n${r.error}")
    }

    private fun showDiagnostics() {
        if (diagnostics.isBlank()) {
            val capability = if (engine.vulkanCompiled) {
                "\n\nGPU: ${gpuCapability.reason}"
            } else {
                "\n\nGPU: unavailable in this CPU-only APK"
            }
            // With no model loaded the card doubles as the renderer check, so
            // maths support can be confirmed before any download finishes.
            AlertDialog.Builder(this)
                .setTitle(R.string.diagnostics_title)
                .setMessage("No model is loaded yet.$capability\n\nRun the maths renderer self test instead?")
                .setPositiveButton("Self test") { _, _ ->
                    b.webChat.evaluateJavascript("if(window.selfTest)selfTest();", null)
                }
                .setNegativeButton(R.string.diagnostics_close, null)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_title)
            .setMessage(diagnostics)
            .setPositiveButton(R.string.diagnostics_copy) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("diagnostics", diagnostics))
                toast(getString(R.string.copied))
            }
            .setNegativeButton(R.string.diagnostics_close, null)
            .show()
    }

    // ------------------------------------------------------------- helpers

    private fun formatVulkanVersion(packed: Int): String {
        val major = packed ushr 22
        val minor = (packed ushr 12) and 0x3ff
        val patch = packed and 0xfff
        return "$major.$minor.$patch"
    }

    private fun memInfo(): ActivityManager.MemoryInfo {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }

    private fun totalRam(): Long = memInfo().totalMem
    private fun freeRam(): Long = memInfo().availMem

    private fun fmt(bytes: Long): String = when {
        bytes < 0 -> "unknown"
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / 1048576.0)
        else -> "$bytes B"
    }

    private fun Accelerator.label() = when (this) {
        Accelerator.CPU -> "CPU"
        Accelerator.GPU -> "GPU"
        Accelerator.CPU_GPU -> "CPU + GPU"
    }

    private fun alert(title: String, msg: String) =
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton(android.R.string.ok, null).show()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        engine.stop()
        if (genJob?.isActive != true) engine.unload()
        super.onDestroy()
    }
}
