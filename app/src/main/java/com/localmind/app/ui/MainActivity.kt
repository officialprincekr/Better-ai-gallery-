package com.localmind.app.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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

        /**
         * Memory a load needs beyond the weights themselves: KV cache for the
         * context, compute buffers and the allocator's own overhead. A tenth of
         * the file plus a fixed floor matches what a 2048-token context costs
         * for the 1B to 8B models this app targets.
         */
        fun overheadFor(modelBytes: Long): Long = (modelBytes / 10) + (256L shl 20)
    }

    private lateinit var b: ActivityMainBinding
    private val engine = LlamaEngine()
    private lateinit var store: ModelStore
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

        setupAcceleratorSpinner()
        setupWebView()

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
        prefs.edit().remove(KEY_LOADING).apply()

        modelPath = last.absolutePath

        if (died == last.absolutePath) {
            b.tvModel.text = getString(R.string.load_killed_short)
            alert(getString(R.string.load_killed_title), killedAdvice(last))
            return
        }
        reload()
    }

    /** Explains a process kill, which leaves no engine error to quote. */
    private fun killedAdvice(f: File): String = buildString {
        append("Loading ")
        append(f.name)
        append(" (")
        append(fmt(f.length()))
        append(") closed LocalMind last time.\n\n")
        append("Android removes an app that asks for more memory than the phone ")
        append("can give, without reporting an error first. This phone has ")
        append(fmt(freeRam()))
        append(" free right now.\n\n")
        append("LocalMind has not re-opened that model, so the app stays usable. ")
        append("Import a smaller one, around ")
        append(fmt(budget()))
        append(" or less: a 1B to 3B model in Q4_K_M fits comfortably.\n\n")
        append("Tap Choose GGUF to pick a different file, or tap this card again ")
        append("and select the same model to retry anyway.")
    }

    /** Largest model worth attempting on this device right now. */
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

    private fun setupAcceleratorSpinner() {
        // A CPU-only APK cannot honour the GPU entries. Offering them would
        // promise something the installed binary cannot do.
        val labels = if (engine.vulkanCompiled)
            listOf("CPU", "GPU", "CPU + GPU (balanced)")
        else
            listOf("CPU")

        b.spinnerBackend.adapter = ArrayAdapter(this, R.layout.item_spinner, labels)
            .also { it.setDropDownViewResource(R.layout.item_spinner) }
        b.spinnerBackend.isEnabled = labels.size > 1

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

        // Checked before the native call, because exceeding memory does not
        // produce a failure to report: the process is killed instead, and the
        // advice in loadAdvice() never gets the chance to run.
        val needed = f.length() + overheadFor(f.length())
        val free = freeRam()
        if (needed > free) {
            b.tvModel.text = getString(R.string.load_too_big_short)
            b.btnSend.isEnabled = false
            b.btnImport.isEnabled = true
            diagnostics = tooBigDiagnostics(f, needed, free)
            alert(getString(R.string.load_too_big_title), tooBigAdvice(f, needed, free))
            return
        }

        b.tvModel.text = getString(R.string.loading_model, f.name, want.label())
        b.tvStats.text = ""
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false

        lifecycleScope.launch {
            engine.stop()
            genJob?.cancelAndJoin()
            loadMutex.withLock {
                // Survives a process kill; cleared as soon as the call returns,
                // however it returned.
                prefs.edit().putString(KEY_LOADING, path).apply()
                val r = withContext(Dispatchers.Default) { engine.load(path, want) }
                prefs.edit().remove(KEY_LOADING).apply()

                b.btnImport.isEnabled = true
                b.btnSend.isEnabled = r.ok
                diagnostics = buildDiagnostics(f, r)
                b.tvModel.text = when {
                    !r.ok -> getString(R.string.load_failed_short)
                    r.gpuLayers > 0 ->
                        "${f.name}  \u00b7  ${r.gpuLayers} layers on GPU  \u00b7  ctx ${r.contextSize}"
                    else ->
                        "${f.name}  \u00b7  CPU, ${engine.activeThreads} threads  \u00b7  ctx ${r.contextSize}"
                }
                if (!r.ok) alert(getString(R.string.load_failed_title), loadAdvice(f, r))
                else if (r.fellBackToCpu) toast(getString(R.string.load_falling_back_cpu))
            }
        }
    }

    // ------------------------------------------------------------- chat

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
        b.btnStop.isEnabled = true
        b.btnSend.isEnabled = false

        genJob = lifecycleScope.launch {
            try {
                engine.generate(prompt).collect { piece ->
                    sb.append(piece)
                    tokens++
                    streamAssistant(sb.toString())
                    if (tokens % 4 == 0) updateStats(tokens, started)
                }
                updateStats(tokens, started)
                if (sb.isBlank()) streamAssistant("_(no output, try a shorter question)_")
                else history.add(Turn("assistant", sb.toString()))
            } finally {
                // Finalises any equation that was held back mid stream.
                b.webChat.evaluateJavascript("if(window.finishLast)finishLast();", null)
                b.btnStop.isEnabled = false
                b.btnSend.isEnabled = engine.isLoaded
            }
        }
    }

    private fun updateStats(tokens: Int, startedMs: Long) {
        val secs = (SystemClock.elapsedRealtime() - startedMs) / 1000.0
        val tps = if (secs > 0) tokens / secs else 0.0
        b.tvStats.text = String.format(Locale.US, "%d tokens  \u00b7  %.1f per second", tokens, tps)
    }

    private fun addMessage(role: String, md: String) =
        b.webChat.evaluateJavascript(
            "addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});", null)

    private fun streamAssistant(md: String) =
        b.webChat.evaluateJavascript("updateLast(${JSONObject.quote(md)});", null)

    // ------------------------------------------------------------- diagnostics

    private fun tooBigAdvice(f: File, needed: Long, free: Long): String = buildString {
        append(f.name)
        append(" is ")
        append(fmt(f.length()))
        append(". Running it needs about ")
        append(fmt(needed))
        append(" of memory once the context and working buffers are counted, ")
        append("but this phone has ")
        append(fmt(free))
        append(" free.\n\n")
        append("LocalMind stopped before asking llama.cpp to load it. Attempting ")
        append("it anyway does not produce an error: Android closes the app ")
        append("instead, which is what happened before.\n\n")
        append("Models that fit this phone right now are around ")
        append(fmt(budget()))
        append(" or smaller:\n")
        append("1. Llama-3.2-1B-Instruct Q4_K_M, about 0.8 GB\n")
        append("2. Gemma-3-1B-it Q4_K_M, about 0.8 GB\n")
        append("3. Qwen2.5-1.5B-Instruct Q4_K_M, about 1.0 GB\n\n")
        append("Closing other apps first frees more memory and raises that limit.")
    }

    private fun tooBigDiagnostics(f: File, needed: Long, free: Long): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(free)} free\n\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Estimated requirement: ${fmt(needed)}\n")
        append("Not loaded: the estimate exceeds free memory, so the attempt was ")
        append("refused rather than risking the process being killed.")
    }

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
            tips += "This model is ${fmt(f.length())} but only ${fmt(free)} of memory is free. " +
                "A model must fit in memory, so try a 1B to 3B model in Q4_K_M."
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

    private fun buildDiagnostics(f: File, r: LoadResult): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("ABI: ${Build.SUPPORTED_ABIS.joinToString()}\n")
        append("Cores: ${Runtime.getRuntime().availableProcessors()}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} free\n")
        append("Backends: ${engine.backendList}\n")
        append("GPU offload supported: ${engine.supportsGpu()}\n\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Contents: ${engine.lastProbe.ifBlank { "not probed" }}\n")
        append("Requested: ${accelerator.label()}\n")
        append("Loaded: ${r.ok}\n")
        if (r.ok) {
            append("Running: ${r.gpuLayers} GPU layers, context ${r.contextSize}, ")
            append("${engine.activeThreads} threads, ${if (engine.activeMmap) "mapped" else "direct read"}\n")
            append(r.info)
            if (r.fellBackToCpu) append("\nNote: GPU was requested but the engine fell back to CPU.")
        }
        if (r.error.isNotBlank()) append("\n\nAttempts:\n${r.error}")
    }

    private fun showDiagnostics() {
        if (diagnostics.isBlank()) {
            // With no model loaded the card doubles as the renderer check, so
            // maths support can be confirmed before any download finishes.
            AlertDialog.Builder(this)
                .setTitle(R.string.diagnostics_title)
                .setMessage("No model is loaded yet.\n\nRun the maths renderer self test instead?")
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
