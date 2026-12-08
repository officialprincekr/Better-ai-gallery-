package com.localmind.app.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import com.localmind.app.BuildConfig
import com.localmind.app.R
import com.localmind.app.databinding.ActivityMainBinding
import com.localmind.app.engine.Accelerator
import com.localmind.app.engine.LlamaEngine
import com.localmind.app.engine.LoadResult
import com.localmind.app.engine.ModelStore
import com.localmind.app.features.history.ChatRepository
import com.localmind.app.features.history.HistorySheet
import com.localmind.app.features.incognito.IncognitoSession
import com.localmind.app.features.settings.GenerationSettingsStore
import com.localmind.app.features.settings.SettingsSheet
import com.localmind.app.features.workspace.Workspace
import com.localmind.app.model.ChatRecord
import com.localmind.app.model.Turn
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {
    companion object {
        private const val PREFS = "localmind"
        private const val KEY_MODEL = "model_path"
        private const val KEY_CHAT_ID = "current_chat_id"
        private const val KEY_LOADING = "loading_model_path"
        private const val KEY_LOADING_MODE = "loading_model_mode"
        private const val KEY_ENGINE_CRASH = "engine_crash_reason"
        private const val MIN_VULKAN_VERSION = 1 shl 22 or 2 shl 12
    }

    private lateinit var b: ActivityMainBinding
    private val engine = LlamaEngine
    private lateinit var store: ModelStore
    private lateinit var settingsStore: GenerationSettingsStore
    private lateinit var chats: ChatRepository
    private val incognito = IncognitoSession()
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val history = mutableListOf<Turn>()
    private val loadMutex = Mutex()
    private var genJob: Job? = null
    private var modelPath: String? = null
    private var accelerator = Accelerator.CPU
    private var rendererReady = false
    private var diagnostics = ""
    private var currentChatId = ""
    private var currentChatTitle = "New chat"
    private var currentWorkspace = Workspace.CHAT
    private lateinit var gpuCapability: GpuCapability

    private data class GpuCapability(
        val available: Boolean,
        val version: String,
        val reason: String,
    )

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
        b.toolbar.title = getString(R.string.app_name)
        applyInsets()
        installKeyboardFallback()

        store = ModelStore(this)
        settingsStore = GenerationSettingsStore(this)
        chats = ChatRepository(this)
        engine.init()
        engine.setSampling(settingsStore.current())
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
        setupDrawer()
        setGeneratingUi(false)
        updateIncognitoUi()

        b.modelCard.setOnClickListener { showDiagnostics() }
        b.btnImport.setOnClickListener { closeDrawer(); picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { engine.stop() }
        b.btnScrollBottom.visibility = View.GONE
        b.btnScrollBottom.setOnClickListener { scrollChatToEnd() }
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

    // ------------------------------------------------------------- shell

    /**
     * Connects every control the chat shell owns.
     *
     * The overflow menu is gone on purpose: the drawer is now the single place
     * that holds new chat, history, search, model import, the accelerator
     * selector, settings and the workspace chips, so the chat screen itself
     * stays empty apart from the conversation and the composer.
     */
    private fun setupDrawer() {
        b.toolbar.setNavigationOnClickListener { openDrawer() }
        b.toolbar.navigationContentDescription = getString(R.string.drawer_open)

        b.btnIncognito.setOnClickListener { toggleIncognito(!incognito.enabled) }
        b.btnNewChat.setOnClickListener { closeDrawer(); startNewChat() }
        b.btnSettings.setOnClickListener { closeDrawer(); showSettings() }

        b.etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshHistory(s?.toString().orEmpty())
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        })

        b.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                refreshHistory(b.etHistorySearch.text?.toString().orEmpty())
            }
        })

        b.workspaceGroup.setOnCheckedStateChangeListener { _, checked ->
            val workspace = when (checked.firstOrNull()) {
                R.id.chipImage -> Workspace.IMAGE
                R.id.chipVideo -> Workspace.VIDEO
                R.id.chipAudio -> Workspace.AUDIO
                else -> Workspace.CHAT
            }
            if (workspace == Workspace.CHAT) {
                currentWorkspace = workspace
                closeDrawer()
            } else {
                // A text GGUF cannot generate media. Keep these destinations
                // visible, but never imply the current engine can honour them.
                alert(workspace.title, workspace.message)
                b.chipChat.isChecked = true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    b.drawerLayout.isDrawerOpen(GravityCompat.START) -> closeDrawer()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun openDrawer() = b.drawerLayout.openDrawer(GravityCompat.START)
    private fun closeDrawer() = b.drawerLayout.closeDrawer(GravityCompat.START)

    private fun refreshHistory(query: String = "") {
        val records = chats.search(query)
        b.historyList.removeAllViews()
        if (records.isEmpty()) {
            b.historyList.addView(TextView(this).apply {
                text = if (query.isBlank()) getString(R.string.history_empty)
                else getString(R.string.history_no_results)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_variant))
                textSize = 13f
                setPadding(0, dp(14), 0, dp(14))
            })
            return
        }

        records.forEach { record ->
            b.historyList.addView(TextView(this).apply {
                text = record.title
                maxLines = 2
                isClickable = true
                isFocusable = true
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
                setBackgroundResource(android.R.drawable.list_selector_background)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener { openChat(record) }
                setOnLongClickListener {
                    confirmDelete(record)
                    true
                }
            })
        }
    }

    private fun openChat(record: ChatRecord) {
        if (genJob?.isActive == true) {
            toast(getString(R.string.still_answering))
            return
        }
        currentChatId = record.id
        currentChatTitle = record.title
        prefs.edit().putString(KEY_CHAT_ID, record.id).apply()
        history.clear()
        history.addAll(record.turns)
        replayTranscript()
        closeDrawer()
    }

    private fun confirmDelete(record: ChatRecord) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_chat_title)
            .setMessage(record.title)
            .setPositiveButton(R.string.delete_chat) { _, _ ->
                chats.delete(record.id)
                if (record.id == currentChatId) startNewChat()
                refreshHistory(b.etHistorySearch.text?.toString().orEmpty())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startNewChat() {
        if (genJob?.isActive == true) {
            toast(getString(R.string.still_answering))
            return
        }
        currentChatId = chats.newId()
        currentChatTitle = "New chat"
        prefs.edit().putString(KEY_CHAT_ID, currentChatId).apply()
        history.clear()
        replayTranscript()
    }

    private fun replayTranscript() {
        if (!rendererReady) return
        val payload = history.joinToString(",") {
            "{role:${JSONObject.quote(it.role)},content:${JSONObject.quote(it.content)}}"
        }
        b.webChat.evaluateJavascript("if(window.setMessages)setMessages([$payload]);", null)
    }

    private fun saveChat() {
        val saved = incognito.savedTurns(history)
        if (saved.isEmpty()) return
        if (currentChatId.isBlank()) currentChatId = chats.newId()
        val title = saved.firstOrNull { it.role == "user" }?.content?.trim()?.lineSequence()?.firstOrNull()
            ?.take(80)?.ifBlank { null } ?: currentChatTitle
        currentChatTitle = title
        chats.save(ChatRecord(currentChatId, title, System.currentTimeMillis(), saved))
        prefs.edit().putString(KEY_CHAT_ID, currentChatId).apply()
    }

    private fun toggleIncognito(on: Boolean) {
        if (on) incognito.enable(history.size) else {
            incognito.disable(history.size)
            saveChat()
        }
        updateIncognitoUi()
        toast(if (on) getString(R.string.incognito_on) else getString(R.string.incognito_off))
    }

    private fun updateIncognitoUi() {
        b.btnIncognito.isChecked = incognito.enabled
        val color = ContextCompat.getColor(
            this,
            if (incognito.enabled) R.color.brand else R.color.on_surface_variant,
        )
        b.btnIncognito.iconTint = ColorStateList.valueOf(color)
        b.btnIncognito.contentDescription = getString(
            if (incognito.enabled) R.string.incognito_disable else R.string.incognito_enable,
        )
    }

    private fun showSettings() {
        SettingsSheet.show(
            context = this,
            store = settingsStore,
            onApplied = {
                if (engine.isLoaded) engine.setSampling(settingsStore.current())
            },
        )
    }

    // Kept for the existing non-drawer fallback and future large-screen use.
    private fun showHistory() {
        HistorySheet.show(
            context = this,
            records = chats.list(),
            onOpen = ::openChat,
            onDelete = { chats.delete(it) },
        )
    }

    private fun showWorkspaceChooser() {
        val values = Workspace.entries.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.menu_sections)
            .setSingleChoiceItems(values.map { it.title }.toTypedArray(), currentWorkspace.ordinal) { d, which ->
                val picked = values[which]
                if (picked == Workspace.CHAT) currentWorkspace = picked
                else alert(picked.title, picked.message)
                d.dismiss()
            }
            .show()
    }

    // ------------------------------------------------------------- restore

    private fun restoreLastModel() {
        modelPath = prefs.getString(KEY_MODEL, null)
        currentChatId = prefs.getString(KEY_CHAT_ID, "").orEmpty()
        chats.get(currentChatId)?.let {
            currentChatTitle = it.title
            history.addAll(it.turns)
        }
        replayTranscript()

        val path = modelPath
        if (path != null && File(path).exists()) {
            reload()
        } else {
            b.tvModel.text = getString(R.string.choose_model)
            b.tvStats.text = if (engine.vulkanCompiled && !gpuCapability.available)
                getString(R.string.gpu_unavailable_device)
            else ""
        }
    }

    /**
     * Previous versions could die inside a vendor Vulkan driver before the
     * activity caught the failure. A marker is committed synchronously before
     * every native load so the next launch stays alive on CPU and explains it.
     */
    private fun consumeInterruptedLoad(): String? {
        val path = prefs.getString(KEY_LOADING, null) ?: return null
        val mode = prefs.getString(KEY_LOADING_MODE, "unknown")
        prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()
        accelerator = Accelerator.CPU
        return "The previous $mode load of ${File(path).name} ended before the engine returned. " +
            "LocalMind stayed on CPU for this launch."
    }

    /** Android records why the process left, including native SIGSEGV. */
    private fun previousExitReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exit = am.getHistoricalProcessExitReasons(packageName, 0, 5).firstOrNull() ?: return null
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            ApplicationExitInfo.REASON_CRASH -> "app crash"
            ApplicationExitInfo.REASON_ANR -> "not responding"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "resource limit"
            else -> return null
        }
        return "$reason at ${java.text.DateFormat.getDateTimeInstance().format(exit.timestamp)}"
    }

    private fun initialCrashContext(): String = buildString {
        consumeInterruptedLoad()?.let { append(it) }
        prefs.getString(KEY_ENGINE_CRASH, null)?.let {
            if (isNotEmpty()) append("\n")
            append(it)
            prefs.edit().remove(KEY_ENGINE_CRASH).apply()
        }
        previousExitReason()?.let { exit ->
            if (isNotEmpty()) append("\n")
            append("Previous exit:\n$exit")
        }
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
        b.contentRoot.updatePadding(top = barTop, bottom = bottom)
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
     *     will really face.
     *
     * A non-zero physical-device answer therefore wins over the declaration.
     * The fallback exists only for a broken loader that cannot enumerate GPUs.
     */
    private fun detectGpuCapability(): GpuCapability {
        if (!engine.vulkanCompiled) {
            return GpuCapability(false, "not included", "unavailable in this CPU-only APK")
        }

        val declared = packageManager.getSystemAvailableFeatures()
            .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
            ?.version ?: 0
        val driver = runCatching { engine.vulkanApiVersion() }.getOrDefault(0)

        if (driver <= 0 && declared <= 0) {
            return GpuCapability(false, "not reported", "unavailable: Android reports no Vulkan GPU")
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
                closeDrawer()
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
        // Restored turns are replayed only after the page is ready, otherwise
        // the first messages race the load and vanish.
        b.webChat.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                rendererReady = true
                replayTranscript()
                installScrollReporter()
            }
        }
        b.webChat.addJavascriptInterface(object {
            @JavascriptInterface
            fun copyText(text: String) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("localmind", text))
                runOnUiThread { toast(getString(R.string.copied)) }
            }

            /** Called by the renderer so the jump button only shows when useful. */
            @JavascriptInterface
            fun onScroll(atBottom: Boolean) {
                runOnUiThread {
                    b.btnScrollBottom.visibility = if (atBottom) View.GONE else View.VISIBLE
                }
            }
        }, "Android")
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    /**
     * Teaches the already-shipped renderer to report its scroll position.
     *
     * Injecting this from Kotlin keeps chat.html, and therefore the maths and
     * copy behaviour, completely untouched by this change.
     */
    private fun installScrollReporter() {
        b.webChat.evaluateJavascript(
            "(function(){if(window.__lmScroll)return;window.__lmScroll=1;" +
                "function r(){if(window.Android&&window.Android.onScroll&&window.atBottom)" +
                "window.Android.onScroll(atBottom());}" +
                "window.addEventListener('scroll',r,{passive:true});r();})();",
            null,
        )
    }

    // ------------------------------------------------------------- model I/O

    private fun importModel(uri: Uri) {
        b.tvModel.text = getString(R.string.copying_model)
        b.btnImport.isEnabled = false
        lifecycleScope.launch {
            val result = withContext(kotlinx.coroutines.Dispatchers.IO) { store.import(uri) }
            b.btnImport.isEnabled = true
            when (result) {
                is ModelStore.ImportResult.Success -> {
                    modelPath = result.file.absolutePath
                    prefs.edit().putString(KEY_MODEL, modelPath).apply()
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

        b.tvModel.text = getString(R.string.loading_model, f.name, want.label())
        b.tvStats.text = ""
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false

        lifecycleScope.launch {
            engine.stop()
            genJob?.cancelAndJoin()
            loadMutex.withLock {
                prefs.edit()
                    .putString(KEY_LOADING, path)
                    .putString(KEY_LOADING_MODE, want.label())
                    .commit()
                val free = freeRam()
                val size = f.length()
                val startedAt = SystemClock.elapsedRealtime()
                val r = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    engine.load(path, want, free, size)
                }
                loadSeconds = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
                prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()

                if (r.ok) engine.setSampling(settingsStore.current())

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
        incognito.markTurn(history.size)
        history.add(Turn("user", text))
        if (currentChatTitle == "New chat") currentChatTitle = text
        addMessage("user", text)
        addMessage("assistant", "")

        val prompt = engine.formatPrompt(history, settingsStore.systemPrompt)
        val sb = StringBuilder()
        val started = SystemClock.elapsedRealtime()
        lastFirstTokenSeconds = 0.0
        setGeneratingUi(true)
        b.tvStats.text = getString(R.string.generating_waiting)

        genJob = lifecycleScope.launch {
            var sawFirst = false
            try {
                engine.generate(prompt).collect { piece ->
                    sb.append(piece)
                    if (!sawFirst) {
                        sawFirst = true
                        lastFirstTokenSeconds =
                            (SystemClock.elapsedRealtime() - started) / 1000.0
                    }
                    streamAssistant(sb.toString())
                    updateStats(started)
                }
                updateStats(started)
                if (sb.isBlank()) {
                    streamAssistant("_(no output, try a shorter question)_")
                } else {
                    incognito.markTurn(history.size)
                    history.add(Turn("assistant", sb.toString()))
                    saveChat()
                }
            } finally {
                b.webChat.evaluateJavascript("if(window.finishLast)finishLast();", null)
                setGeneratingUi(false)
            }
        }
    }

    private fun updateStats(startedMs: Long) {
        val tokens = engine.lastGeneratedTokens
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
            val s = engine.sampling
            append("Preset: ${settingsStore.presetName}\n")
            append(String.format(
                Locale.US,
                "Sampling: temp %.2f, top-k %d, top-p %.2f, min-p %.2f, repeat %.2f, max reply %d\n",
                s.temp, s.topK, s.topP, s.minP, s.repeatPenalty, s.maxTokens,
            ))
            append("System prompt: ${if (settingsStore.systemPrompt.isBlank()) "none" else "set"}")
            append(if (engine.supportsSystemRole) "\n" else " (template has no system role)\n")
            if (lastTokensPerSecond > 0.0) {
                append(String.format(
                    Locale.US,
                    "Last reply: %d tokens, %.2f tokens/s, first token after %.1f s\n",
                    engine.lastGeneratedTokens, lastTokensPerSecond, lastFirstTokenSeconds,
                ))
                append("Prompt: ${engine.lastPromptTokens} tokens, ")
                append("${engine.lastReusedTokens} reused from the previous turn\n")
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
