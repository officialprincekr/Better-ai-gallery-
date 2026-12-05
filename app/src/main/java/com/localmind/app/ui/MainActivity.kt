package com.localmind.app.ui

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val engine = LlamaEngine()
    private lateinit var store: ModelStore
    private val loadMutex = Mutex()

    private var modelPath: String? = null
    private var accelerator = Accelerator.CPU
    private var genJob: Job? = null
    private var diagnostics = ""
    private val history = mutableListOf<Turn>()

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importModel(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        setSupportActionBar(b.toolbar)
        applyInsets()

        store = ModelStore(this)
        engine.init()
        LlamaEngine.loadError?.let {
            b.tvModel.text = getString(com.localmind.app.R.string.engine_error_title)
            alert(getString(com.localmind.app.R.string.engine_error_title),
                "The inference library did not load:\n\n$it")
        }

        b.spinnerBackend.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("CPU", "GPU", "CPU + GPU (balanced)")
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        b.spinnerBackend.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                val picked = Accelerator.entries[pos]
                if (picked == accelerator) return
                accelerator = picked
                if (picked != Accelerator.CPU && !engine.vulkanCompiled)
                    toast("This build is CPU-only. Install the GPU APK for this mode.")
                if (modelPath != null) reload()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }

        setupWebView()
        b.modelCard.setOnClickListener { showDiagnostics() }
        b.btnImport.setOnClickListener { picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { engine.stop() }
        b.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSend(); true } else false
        }

        store.lastModel()?.let { modelPath = it.absolutePath; reload() }
    }

    // The one fix that makes the keyboard behave on every device: add the system
    // bar and IME insets as padding on the root, so the composer (anchored to the
    // root's bottom) always sits directly above the keyboard.
    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                top = bars.top,
                bottom = maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
    }

    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(false)
        b.webChat.settings.javaScriptEnabled = true
        b.webChat.settings.allowFileAccess = true
        b.webChat.setBackgroundColor(0xFFF7F7FB.toInt())
        b.webChat.addJavascriptInterface(object {
            @JavascriptInterface
            fun copyText(text: String) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("localmind", text))
                runOnUiThread { toast(getString(com.localmind.app.R.string.copied)) }
            }
        }, "Android")
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    // ------------------------------------------------------------- model I/O

    private fun importModel(uri: Uri) {
        b.tvModel.text = "Copying model into app storage..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { store.import(uri) }
            when (result) {
                is ModelStore.ImportResult.Success -> {
                    modelPath = result.file.absolutePath
                    reload()
                }
                is ModelStore.ImportResult.NotEnoughSpace -> {
                    b.tvModel.text = "Not enough free storage"
                    alert("Not enough storage",
                        "The model is ${fmt(result.needed)} but only ${fmt(result.free)} is free. " +
                            "Free up space and try again.")
                }
                is ModelStore.ImportResult.Truncated -> {
                    b.tvModel.text = "Import failed"
                    alert("Import failed",
                        "Only ${fmt(result.copied)} of ${fmt(result.expected)} copied.\n\n" +
                            "Copy the .gguf to internal storage first, then import from there. " +
                            "Cloud folders such as Drive often stop partway.")
                }
                is ModelStore.ImportResult.Failed -> {
                    b.tvModel.text = "Import failed"
                    alert("Import failed", result.reason)
                }
            }
        }
    }

    private fun threadCount(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        return maxOf(2, minOf(4, cores - 2))
    }

    private fun reload() {
        val path = modelPath ?: return
        val want = accelerator
        val f = File(path)
        b.tvModel.text = "Loading ${f.name} on ${want.label()}..."
        b.tvStats.text = ""
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false

        lifecycleScope.launch {
            engine.stop()
            genJob?.cancelAndJoin()
            loadMutex.withLock {
                val r = withContext(Dispatchers.Default) { engine.load(path, want, threadCount()) }
                b.btnImport.isEnabled = true
                b.btnSend.isEnabled = r.ok
                diagnostics = buildDiagnostics(f, r)
                b.tvModel.text = when {
                    !r.ok -> "Could not load. Tap for details."
                    r.fellBackToCpu -> "${f.name}  \u00b7  CPU (GPU unavailable here)"
                    r.gpuLayers > 0 -> "${f.name}  \u00b7  ${want.label()}  \u00b7  ${r.gpuLayers} layers on GPU"
                    else -> "${f.name}  \u00b7  CPU  \u00b7  ${threadCount()} threads"
                }
                if (!r.ok) alert(getString(com.localmind.app.R.string.load_failed_title), loadAdvice(f, r))
                else if (r.fellBackToCpu) toast(getString(com.localmind.app.R.string.load_falling_back_cpu))
            }
        }
    }

    // ------------------------------------------------------------- chat

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) { toast("Still answering"); return }
        if (!engine.isLoaded || loadMutex.isLocked) { toast("Model not ready"); return }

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
                b.btnStop.isEnabled = false
                b.btnSend.isEnabled = engine.isLoaded
            }
        }
    }

    private fun updateStats(tokens: Int, startedMs: Long) {
        val secs = (SystemClock.elapsedRealtime() - startedMs) / 1000.0
        val tps = if (secs > 0) tokens / secs else 0.0
        b.tvStats.text = String.format("%d tokens  \u00b7  %.1f tok/s", tokens, tps)
    }

    private fun addMessage(role: String, md: String) =
        b.webChat.evaluateJavascript(
            "addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});", null)

    private fun streamAssistant(md: String) =
        b.webChat.evaluateJavascript("updateLast(${JSONObject.quote(md)});", null)

    // ------------------------------------------------------------- diagnostics

    private fun loadAdvice(f: File, r: LoadResult): String = buildString {
        append(r.error.ifBlank { "The engine refused the file." })
        append("\n\nWhat usually fixes it:\n")
        append("1. Use a small model first: 1B to 3B parameters, Q4_K_M.\n")
        append("2. Close other apps; this phone has ${fmt(totalRam())} of RAM.\n")
        append("3. Re-copy the file; a partial copy looks exactly like this.\n")
        append("4. Keep the selector on CPU unless the GPU build is installed.\n\n")
        append("Model file: ${fmt(f.length())}")
    }

    private fun buildDiagnostics(f: File, r: LoadResult): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("ABI: ${Build.SUPPORTED_ABIS.joinToString()}\n")
        append("Cores: ${Runtime.getRuntime().availableProcessors()}, using ${threadCount()} threads\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} available\n")
        append("Registered backends: ${engine.backendList}\n")
        append("GPU offload supported: ${engine.supportsGpu()}\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Accelerator: ${accelerator.label()}\n")
        append("Loaded: ${r.ok}")
        if (r.ok) append(", ${r.gpuLayers} GPU layers, ${r.contextSize} context\n${r.info}")
        if (r.error.isNotBlank()) append("\nError: ${r.error}")
    }

    private fun showDiagnostics() {
        if (diagnostics.isBlank()) { toast("Import a model first"); return }
        AlertDialog.Builder(this)
            .setTitle(com.localmind.app.R.string.diagnostics_title)
            .setMessage(diagnostics)
            .setPositiveButton(com.localmind.app.R.string.diagnostics_copy) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("diagnostics", diagnostics))
                toast(getString(com.localmind.app.R.string.copied))
            }
            .setNegativeButton(com.localmind.app.R.string.diagnostics_close, null)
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
        bytes < 0 -> "unknown size"
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / 1048576.0)
        else -> "$bytes B"
    }

    private fun Accelerator.label() = when (this) {
        Accelerator.CPU -> "CPU"
        Accelerator.GPU -> "GPU"
        Accelerator.CPU_GPU -> "CPU+GPU"
    }

    private fun alert(title: String, msg: String) =
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("OK", null).show()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        engine.stop()
        if (genJob?.isActive != true) engine.unload()
        super.onDestroy()
    }
}
