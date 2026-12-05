package com.orimind.gguflite

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.orimind.gguflite.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private val llama = LlamaBridge()
    private var modelPath: String? = null
    private var backend = Backend.CPU
    private var genJob: Job? = null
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

        b.spinnerBackend.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            listOf("CPU", "GPU (Vulkan)", "CPU + GPU (balanced)")
        )
        b.spinnerBackend.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                backend = Backend.entries[pos]
                if (!llama.vulkanCompiled && backend != Backend.CPU) {
                    toast("This build has no Vulkan backend; running on CPU")
                }
                if (modelPath != null) reload()
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }

        setupWebView()
        b.btnImport.setOnClickListener { picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { llama.stop() }
        restoreLastModel()
    }

    private fun setupWebView() {
        b.webChat.settings.javaScriptEnabled = true
        b.webChat.settings.allowFileAccess = true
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

    private fun restoreLastModel() {
        val dir = getExternalFilesDir("models") ?: return
        val last = dir.listFiles()?.filter { it.extension.equals("gguf", true) }
            ?.maxByOrNull { it.lastModified() }
        if (last != null) { modelPath = last.absolutePath; reload() }
    }

    private fun importModel(uri: Uri) {
        b.tvModel.text = "Copying model into app storage..."
        lifecycleScope.launch(Dispatchers.IO) {
            val name = queryName(uri) ?: "model.gguf"
            val dest = File(getExternalFilesDir("models"), name)
            val ok = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it, 1 shl 20) }
                } ?: error("Cannot open file")
            }.isSuccess
            withContext(Dispatchers.Main) {
                if (ok) { modelPath = dest.absolutePath; reload() }
                else { b.tvModel.text = "Import failed"; toast("Import failed") }
            }
        }
    }

    private fun reload() {
        val path = modelPath ?: return
        b.tvModel.text = "Loading ${File(path).name} on ${backend.label()}..."
        b.btnSend.isEnabled = false
        lifecycleScope.launch(Dispatchers.Default) {
            val ok = llama.load(path, backend)
            withContext(Dispatchers.Main) {
                b.btnSend.isEnabled = ok
                b.tvModel.text = when {
                    !ok -> "Load failed - try CPU mode or a smaller model"
                    llama.activeGpuLayers == 0 && backend != Backend.CPU ->
                        "${File(path).name} | CPU (GPU unavailable)"
                    else -> "${File(path).name} | ${backend.label()} | ${llama.activeGpuLayers} GPU layers"
                }
            }
        }
    }

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) { toast("Still generating..."); return }
        if (!llama.isLoaded) { toast("Import a model first"); return }
        b.etInput.setText("")

        history.add("user" to text)
        addMessage("user", text)
        addMessage("assistant", "")
        val prompt = llama.formatPrompt(history)
        val sb = StringBuilder()
        b.btnStop.isEnabled = true
        genJob = lifecycleScope.launch {
            llama.generate(prompt).collect { piece ->
                sb.append(piece)
                streamAssistant(sb.toString())
            }
            if (sb.isNotEmpty()) history.add("assistant" to sb.toString())
            b.btnStop.isEnabled = false
        }
    }

    private fun addMessage(role: String, md: String) {
        b.webChat.evaluateJavascript(
            "addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});", null
        )
    }

    private fun streamAssistant(md: String) {
        b.webChat.evaluateJavascript("updateLast(${JSONObject.quote(md)});", null)
    }

    private fun queryName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return null
    }

    private fun Backend.label() = when (this) {
        Backend.CPU -> "CPU"
        Backend.GPU -> "GPU"
        Backend.CPU_GPU -> "CPU+GPU"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        llama.stop()
        llama.unload()
        super.onDestroy()
    }
}
