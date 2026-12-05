package com.orimind.gguflite

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.orimind.gguflite.databinding.ActivityMainBinding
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
    private val llama = LlamaBridge()
    private val loadMutex = Mutex()

    private var modelPath: String? = null
    private var backend = Backend.CPU
    private var genJob: Job? = null
    private var lastDiagnostics = ""
    private val history = mutableListOf<Pair<String, String>>()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        setSupportActionBar(b.toolbar)

        llama.init()
        llama.loadError?.let {
            b.tvModel.text = "Engine failed to start"
            alert("Engine failed to start", "The inference library did not load:\n\n$it")
        }

        b.spinnerBackend.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item,
            listOf("CPU", "GPU", "CPU + GPU (balanced)")
        )
        b.spinnerBackend.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                val picked = Backend.entries[pos]
                if (picked == backend) return
                backend = picked
                if (picked != Backend.CPU && !llama.vulkanCompiled) {
                    toast("This APK is CPU-only. Install the GPU build to use this mode.")
                }
                if (modelPath != null) reload()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }

        setupWebView()

        b.btnImport.setOnClickListener { picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { llama.stop() }
        b.tvModel.setOnClickListener { showDiagnostics() }

        b.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSend(); true } else false
        }

        restoreLastModel()
    }

    // ------------------------------------------------------------------ chat view

    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(false)
        b.webChat.settings.javaScriptEnabled = true
        b.webChat.settings.allowFileAccess = true
        b.webChat.setBackgroundColor(0xFFF7F7FB.toInt())
        b.webChat.addJavascriptInterface(object {
            @JavascriptInterface
            fun copyText(text: String) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("gguf", text))
                runOnUiThread { toast("Copied") }
            }
        }, "Android")
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    // ------------------------------------------------------------------ model I/O

    private fun modelsDir(): File =
        getExternalFilesDir("models") ?: File(filesDir, "models").apply { mkdirs() }

    private fun restoreLastModel() {
        val last = modelsDir().listFiles()
            ?.filter { it.isFile && it.length() > 0 }
            ?.maxByOrNull { it.lastModified() } ?: return
        modelPath = last.absolutePath
        reload()
    }

    private fun importModel(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val name = (queryName(uri) ?: "model.gguf").let {
                if (it.endsWith(".gguf", true)) it else "$it.gguf"
            }
            val expected = querySize(uri)
            val free = StatFs(modelsDir().path).availableBytes

            if (expected > 0 && free < expected + (64L shl 20)) {
                withContext(Dispatchers.Main) {
                    b.tvModel.text = "Not enough free storage"
                    alert(
                        "Not enough storage",
                        "The model is ${fmt(expected)} but only ${fmt(free)} is free.\n\n" +
                            "The app copies the model into its own folder so it can be " +
                            "memory-mapped. Free up space and try again."
                    )
                }
                return@launch
            }

            withContext(Dispatchers.Main) { b.tvModel.text = "Copying ${fmt(expected)}..." }

            val dest = File(modelsDir(), name)
            val copied = runCatching {
                contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Android could not open that file" }
                    dest.outputStream().use { input.copyTo(it, 1 shl 20) }
                }
                dest.length()
            }.getOrElse { -1L }

            // A short copy is the most common cause of "load failed".
            val bad = copied <= 0L || (expected > 0 && copied != expected)
            withContext(Dispatchers.Main) {
                if (bad) {
                    dest.delete()
                    b.tvModel.text = "Import failed"
                    alert(
                        "Import failed",
                        "Only ${fmt(maxOf(copied, 0))} of ${fmt(expected)} was copied.\n\n" +
                            "Copy the .gguf to internal storage first, then import it from there. " +
                            "Cloud folders such as Drive often stop partway."
                    )
                } else {
                    dest.setLastModified(System.currentTimeMillis())
                    modelPath = dest.absolutePath
                    reload()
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
        val want = backend
        val f = File(path)

        b.tvModel.text = "Loading ${f.name} on ${want.label()}..."
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false

        lifecycleScope.launch {
            llama.stop()
            genJob?.cancelAndJoin()
            loadMutex.withLock {
                val r = withContext(Dispatchers.Default) { llama.load(path, want, threadCount()) }
                b.btnImport.isEnabled = true
                b.btnSend.isEnabled = r.ok
                lastDiagnostics = diagnostics(f, r)

                b.tvModel.text = when {
                    !r.ok -> "Could not load. Tap for details."
                    r.fellBackToCpu ->
                        "${f.name} | CPU (this phone's GPU could not take it)"
                    r.gpuLayers > 0 ->
                        "${f.name} | ${want.label()} | ${r.gpuLayers} layers on GPU"
                    else -> "${f.name} | CPU | ${threadCount()} threads"
                }

                if (!r.ok) {
                    alert("Could not load this model", loadAdvice(f, r))
                } else if (r.fellBackToCpu) {
                    toast("GPU unavailable on this device, running on CPU")
                }
            }
        }
    }

    private fun loadAdvice(f: File, r: LoadResult): String = buildString {
        append(r.error.ifBlank { "The engine refused the file." })
        append("\n\nWhat usually fixes it:\n")
        append("1. Use a small model first: 1B to 3B parameters, Q4_K_M.\n")
        append("2. Close other apps; this phone has ${fmt(totalRam())} of RAM.\n")
        append("3. Re-copy the file; a partial copy looks exactly like this.\n")
        append("4. Keep the dropdown on CPU unless the GPU build is installed.\n\n")
        append("Model file: ${fmt(f.length())}")
    }

    private fun diagnostics(f: File, r: LoadResult): String = buildString {
        append("GGUF Lite ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("ABI: ${Build.SUPPORTED_ABIS.joinToString()}\n")
        append("Cores: ${Runtime.getRuntime().availableProcessors()}, using ${threadCount()} threads\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} available\n")
        append("Registered backends: ${llama.backendList}\n")
        append("GPU offload supported: ${llama.supportsGpu()}\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Mode: ${backend.label()}\n")
        append("Loaded: ${r.ok}")
        if (r.ok) append(", ${r.gpuLayers} GPU layers, ${r.contextSize} context\n${r.info}")
        if (r.error.isNotBlank()) append("\nError: ${r.error}")
    }

    private fun showDiagnostics() {
        if (lastDiagnostics.isBlank()) { toast("Import a model first"); return }
        AlertDialog.Builder(this)
            .setTitle("Diagnostics")
            .setMessage(lastDiagnostics)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("diagnostics", lastDiagnostics))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ------------------------------------------------------------------ chat

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) { toast("Still answering"); return }
        if (!llama.isLoaded || loadMutex.isLocked) { toast("Model not ready"); return }

        b.etInput.setText("")
        history.add("user" to text)
        addMessage("user", text)
        addMessage("assistant", "")

        val prompt = llama.formatPrompt(history)
        val sb = StringBuilder()
        b.btnStop.isEnabled = true
        b.btnSend.isEnabled = false

        genJob = lifecycleScope.launch {
            try {
                llama.generate(prompt).collect { piece ->
                    sb.append(piece)
                    streamAssistant(sb.toString())
                }
                if (sb.isBlank()) streamAssistant("_(no output, try a shorter question)_")
                else history.add("assistant" to sb.toString())
            } finally {
                b.btnStop.isEnabled = false
                b.btnSend.isEnabled = llama.isLoaded
            }
        }
    }

    private fun addMessage(role: String, md: String) =
        b.webChat.evaluateJavascript(
            "addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});", null)

    private fun streamAssistant(md: String) =
        b.webChat.evaluateJavascript("updateLast(${JSONObject.quote(md)});", null)

    // ------------------------------------------------------------------ helpers

    private fun queryName(uri: Uri): String? = contentResolver
        .query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        }

    private fun querySize(uri: Uri): Long = contentResolver
        .query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
            if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getLong(i) else -1L
        } ?: -1L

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

    private fun Backend.label() = when (this) {
        Backend.CPU -> "CPU"
        Backend.GPU -> "GPU"
        Backend.CPU_GPU -> "CPU+GPU"
    }

    private fun alert(title: String, msg: String) =
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("OK", null).show()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        llama.stop()
        if (genJob?.isActive != true) llama.unload()
        super.onDestroy()
    }
}
