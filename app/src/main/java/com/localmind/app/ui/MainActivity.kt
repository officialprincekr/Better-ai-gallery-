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
import android.widget.EditText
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
import com.localmind.app.engine.Turn
import com.localmind.app.history.ChatMessage
import com.localmind.app.history.ChatRepository
import com.localmind.app.history.ChatSession
import com.localmind.app.privacy.IncognitoSession
import com.localmind.app.settings.GenerationSettingsStore
import com.localmind.app.chat.ContextMeter
import com.localmind.app.chat.TranscriptEditor
import com.localmind.app.history.ChatPinStore
import com.localmind.app.share.ShareHelper
import com.localmind.app.skills.SkillRouter
import com.localmind.app.speech.MathToSpeech
import com.localmind.app.speech.ReadAloud
import com.localmind.app.workspace.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        const val PREFS = "localmind"
        const val KEY_LOADING = "loading_path"
        const val KEY_LOADING_MODE = "loading_mode"
        const val MIN_VULKAN_VERSION = (1 shl 22) or (2 shl 12)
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

    // Feature modules.
    private lateinit var settingsStore: GenerationSettingsStore
    private lateinit var chats: ChatRepository
    private val incognito = IncognitoSession()
    private val pins by lazy { ChatPinStore(this) }
    private val speech by lazy { ReadAloud(this) }
    private var workspace = Workspace.DEFAULT

    private var modelPath: String? = null
    private var accelerator = Accelerator.CPU
    private var genJob: Job? = null
    private var diagnostics = ""
    private val history = mutableListOf<Turn>()

    private var currentChatId: String? = null
    private var currentChatTitle: String = "New chat"
    private var editingIndex: Int? = null
    private var loadedContext = 0
    private var pendingTranscript: List<Turn> = emptyList()
    private var rendererReady = false

    private var barTop = 0
    private var barBottom = 0
    private var imeBottom = 0
    private var measuredKeyboard = 0

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importModel(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        gpuCapability = detectGpuCapability()
        setupAcceleratorSpinner()
        setupWebView()
        setupDrawer()
        setGeneratingUi(false)
        updateIncognitoUi()
        updateContextMeter()

        b.modelCard.setOnClickListener { showDiagnostics() }
        b.btnImport.setOnClickListener { closeDrawer(); picker.launch(arrayOf("*/*")) }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { engine.stop() }
        b.btnScrollBottom.visibility = View.GONE
        b.btnScrollBottom.setOnClickListener { scrollChatToEnd() }
        b.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSend(); true } else false
        }
        b.etInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrEmpty() && editingIndex != null) editingIndex = null
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        })
        b.etInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) b.root.postDelayed({ scrollChatToEnd() }, 250)
        }

        restoreLastModel()
    }

    // ------------------------------------------------------------- shell

    private fun setupDrawer() {
        b.toolbar.setNavigationOnClickListener { openDrawer() }
        b.toolbar.navigationContentDescription = getString(R.string.drawer_open)

        b.btnIncognito.setOnClickListener { toggleIncognito(!incognito.enabled) }
        b.btnNewChat.setOnClickListener { closeDrawer(); startNewChat() }
        b.btnSettings.setOnClickListener { closeDrawer(); showSettings() }
        b.btnModels.setOnClickListener {
            closeDrawer()
            val dir = store.modelsDir()
            ModelStorageSheet.show(
                activity    = this,
                modelsDir   = dir,
                currentModelPath = modelPath,
                speech      = speech,
                onDeleted   = { deleted ->
                    if (deleted.absolutePath == modelPath) {
                        engine.unload()
                        modelPath = null
                        b.tvModel.text = getString(R.string.no_model_loaded)
                        updateContextMeter()
                    }
                },
            )
        }

        b.etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshHistory(s?.toString().orEmpty())
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        })

        b.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) = refreshHistory()
        })

        setupWorkspaceChips()
        refreshHistory()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (b.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    b.drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun openDrawer() {
        refreshHistory()
        b.drawerLayout.openDrawer(GravityCompat.START)
    }

    private fun closeDrawer() {
        if (b.drawerLayout.isDrawerOpen(GravityCompat.START)) {
            b.drawerLayout.closeDrawer(GravityCompat.START)
        }
    }

    private fun refreshHistory(query: String = b.etHistorySearch.text?.toString().orEmpty()) {
        b.historyList.removeAllViews()
        val sessions = pins.sortPinnedFirst(chats.search(query)) { it.id }
        if (sessions.isEmpty()) {
            b.historyList.addView(TextView(this).apply {
                text = if (query.isBlank()) {
                    getString(R.string.no_saved_chats)
                } else {
                    "No chats match \"$query\""
                }
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_variant))
                textSize = 13f
                setPadding(0, dp(14), 0, dp(14))
            })
            return
        }
        val stamp = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        sessions.forEach { session -> b.historyList.addView(historyRow(session, stamp)) }
    }

    private fun historyRow(session: ChatSession, stamp: DateFormat): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { closeDrawer(); openChat(session) }
            setOnLongClickListener { showChatActions(session); true }
        }
        row.addView(TextView(this).apply {
            text = (if (pins.isPinned(session.id)) "📌  " else "") + session.title
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface))
            textSize = 15f
            maxLines = 1
        })
        row.addView(TextView(this).apply {
            text = "${session.messages.size} messages  ·  ${stamp.format(Date(session.updatedAt))}"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_surface_variant))
            textSize = 12f
        })
        return row
    }

    private fun showChatActions(session: ChatSession) {
        val pinLabel = if (pins.isPinned(session.id)) "Unpin" else "Pin to top"
        val actions = arrayOf("Rename", pinLabel, "Delete")
        AlertDialog.Builder(this)
            .setTitle(session.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> renameChat(session)
                    1 -> { pins.setPinned(session.id, !pins.isPinned(session.id)); refreshHistory() }
                    else -> confirmDeleteChat(session)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renameChat(session: ChatSession) {
        val input = EditText(this).apply {
            setText(session.title); setSelection(session.title.length)
            setSingleLine(true); setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Rename chat")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val title = input.text.toString().trim()
                if (title.isNotEmpty()) {
                    chats.save(session.copy(title = title, updatedAt = System.currentTimeMillis()))
                    if (currentChatId == session.id) currentChatTitle = title
                    refreshHistory()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteChat(session: ChatSession) {
        AlertDialog.Builder(this)
            .setTitle("Delete this chat?")
            .setMessage("\"${session.title}\" will be removed from this device.")
            .setPositiveButton("Delete") { _, _ ->
                chats.delete(session.id); pins.forget(session.id)
                if (currentChatId == session.id) currentChatId = null
                refreshHistory()
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    private fun setupWorkspaceChips() {
        b.workspaceGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val picked = when (id) {
                R.id.chipImage -> Workspace.IMAGE
                R.id.chipVideo -> Workspace.VIDEO
                R.id.chipAudio -> Workspace.AUDIO
                else -> Workspace.CHAT
            }
            if (picked == workspace) return@setOnCheckedStateChangeListener
            if (picked.available) {
                workspace = picked; toast("${picked.title} workspace")
            } else {
                alert(picked.title, picked.note); group.check(R.id.chipChat)
            }
        }
    }

    private fun showSettings() {
        SettingsSheet.show(this, settingsStore) { settings, systemPrompt ->
            engine.setSampling(settings)
            toast(getString(R.string.settings_applied))
            if (systemPrompt.isNotBlank() && engine.isLoaded && !engine.supportsSystemRole) {
                toast("This model's chat template has no system role, so the system prompt is ignored.")
            }
            updateContextMeter()
        }
    }

    private fun toggleIncognito(enable: Boolean) {
        incognito.setEnabled(enable)
        updateIncognitoUi()
        toast(getString(if (enable) R.string.incognito_on else R.string.incognito_off))
    }

    private fun updateIncognitoUi() {
        val on = incognito.enabled
        b.btnIncognito.isChecked = on
        b.btnIncognito.iconTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (on) R.color.brand else R.color.on_surface_variant)
        )
        b.toolbar.subtitle = if (on) getString(R.string.incognito_subtitle) else null
    }

    private fun startNewChat() {
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        saveChat(); history.clear(); incognito.reset(); updateIncognitoUi()
        currentChatId = null; currentChatTitle = "New chat"; editingIndex = null
        resetTranscript(emptyList()); refreshHistory(); updateContextMeter()
    }

    private fun openChat(session: ChatSession) {
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        saveChat(); history.clear()
        session.messages.forEach { history.add(Turn(it.role, it.content)) }
        incognito.reset(); updateIncognitoUi()
        currentChatId = session.id; currentChatTitle = session.title; editingIndex = null
        resetTranscript(history.toList()); refreshHistory(); updateContextMeter()
    }

    private fun saveChat() {
        if (history.isEmpty()) return
        val keep = incognito.publicIndexes(history.size)
            .mapNotNull { history.getOrNull(it) }
            .map { ChatMessage(it.role, it.content) }
        if (keep.isEmpty()) return
        val id = currentChatId ?: ChatSession().id.also { currentChatId = it }
        chats.save(ChatSession(id = id, title = currentChatTitle, messages = keep))
    }

    private fun persistTranscriptRewrite() {
        val id = currentChatId ?: return
        val keep = incognito.publicIndexes(history.size)
            .mapNotNull { history.getOrNull(it) }
            .map { ChatMessage(it.role, it.content) }
        if (keep.isEmpty()) {
            chats.delete(id); pins.forget(id); currentChatId = null
        } else {
            chats.save(ChatSession(id = id, title = currentChatTitle, messages = keep))
        }
        refreshHistory()
    }

    private fun resetTranscript(turns: List<Turn>) {
        pendingTranscript = turns; rendererReady = false
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    private fun replayTranscript() {
        pendingTranscript.forEach { addMessage(it.role, it.content) }
        pendingTranscript = emptyList()
    }

    // ------------------------------------------------------------- read aloud

    private fun readMessageAloud(text: String) {
        speech.speak(MathToSpeech.speakable(text))
    }

    // ------------------------------------------------------------- skill routing

    /**
     * Builds the system prompt for one generation turn.
     *
     * The user's own instructions (from Settings → Personalised intelligence)
     * always come first. The Skill Router may append one short sentence that
     * tells the model to place paste-ready content inside a fenced block. When
     * personalisation is off, only the router line is sent (or nothing at all
     * when no skill matches). The engine contract is unchanged: a single string
     * reaches formatPrompt, same as before.
     */
    private fun buildSystemPrompt(question: String): String =
        SkillRouter.systemPromptFor(
            question    = question,
            userPrompt  = settingsStore.systemPromptText,
            enabled     = settingsStore.personaEnabled,
        )

    // ------------------------------------------------------------- startup

    private fun restoreLastModel() {
        val last = store.lastModel() ?: return
        val died = prefs.getString(KEY_LOADING, null)
        val diedMode = prefs.getString(KEY_LOADING_MODE, null)
        prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()
        modelPath = last.absolutePath
        if (died == last.absolutePath) {
            val exit = lastExitReason()
            val advice = killedAdvice(last, diedMode, exit)
            diagnostics = killedDiagnostics(last, diedMode, exit)
            b.tvModel.text = getString(R.string.load_killed_short)
            alert(getString(R.string.load_killed_title), advice)
            return
        }
        reload()
    }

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

    private fun killedAdvice(f: File, mode: String?, exit: String): String = buildString {
        append("Loading "); append(f.name); append(" ("); append(fmt(f.length())); append(")")
        if (mode != null) append(" in $mode mode")
        append(" closed LocalMind last time.\n\nAndroid's reason:\n"); append(exit)
        append("\n\nThis phone has "); append(fmt(freeRam())); append(" free right now.\n\n")
        append("LocalMind has not re-opened that model, so the app stays usable. ")
        append("Tap the model chip and press Copy to send this report.")
    }

    private fun killedDiagnostics(f: File, mode: String?, exit: String): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} free\n")
        append("Vulkan: ${gpuCapability.version}\n")
        append("GPU availability: ${gpuCapability.reason}\n\n")
        append("Model: ${f.name} (${fmt(f.length())})\n")
        append("Mode when it died: ${mode ?: "unknown"}\n\nPrevious exit:\n$exit")
    }

    private fun budget(): Long = ((freeRam() - (256L shl 20)) * 10 / 11).coerceAtLeast(0)

    // ------------------------------------------------------------- insets

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(b.contentRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            barTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) bars.top else 0
            barBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) bars.bottom else 0
            imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            applyBottomPadding()
            insets
        }
    }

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

    private fun detectGpuCapability(): GpuCapability {
        if (!engine.vulkanCompiled) {
            return GpuCapability(false, "not compiled", "unavailable in this CPU-only APK")
        }
        if (LlamaEngine.loadError != null) {
            return GpuCapability(false, "unknown", "unavailable because the inference library did not load")
        }

        val pmVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            packageManager.getSystemAvailableFeatures()
                .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
                ?.version ?: 0
        } else 0

        val probeVersion = engine.deviceVulkanVersion()
        val effective = if (probeVersion > 0) probeVersion else pmVersion
        val major = (effective shr 22) and 0x3FF
        val minor = (effective shr 12) and 0x3FF
        val patch = effective and 0xFFF
        val versionStr = "$major.$minor.$patch"

        return when {
            effective == 0 ->
                GpuCapability(false, "unknown", "Vulkan driver version could not be read")
            effective < MIN_VULKAN_VERSION ->
                GpuCapability(
                    false, versionStr,
                    "unavailable: llama.cpp's Vulkan backend needs Vulkan 1.2, " +
                    "and this GPU driver reports $versionStr. The app stays on CPU, " +
                    "which is why GPU modes are not listed."
                )
            else ->
                GpuCapability(
                    true, versionStr,
                    "available (driver $versionStr, Android declares " +
                    "${(pmVersion shr 22) and 0x3FF}.${(pmVersion shr 12) and 0x3FF}.${pmVersion and 0xFFF}" +
                    ", llama.cpp GPU backend ready)"
                )
        }
    }

    private fun setupAcceleratorSpinner() {
        val options = buildList {
            add("CPU")
            if (gpuCapability.available) { add("GPU"); add("CPU + GPU") }
        }
        b.spinnerAccel.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, options
        )
        b.spinnerAccel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                accelerator = when (pos) {
                    1 -> Accelerator.GPU
                    2 -> Accelerator.CPU_GPU
                    else -> Accelerator.CPU
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    }

    // ------------------------------------------------------------- WebView

    private fun setupWebView() {
        b.webChat.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
        }
        b.webChat.addJavascriptInterface(ChatBridge(), "Android")
        b.webChat.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                rendererReady = true
                replayTranscript()
            }
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
            ): Boolean = true
        }
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    // ------------------------------------------------------------- JS bridge

    private inner class ChatBridge {

        @JavascriptInterface
        fun copyText(text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LocalMind", text))
            runOnUiThread { toast("Copied") }
        }

        @JavascriptInterface
        fun showScrollButton(show: Boolean) {
            runOnUiThread {
                b.btnScrollBottom.visibility = if (show) View.VISIBLE else View.GONE
            }
        }

        @JavascriptInterface
        fun messageActions(index: Int, role: String, text: String) {
            runOnUiThread { showMessageActions(index, role, text) }
        }

        @JavascriptInterface
        fun selfTestDone(passed: Boolean, detail: String) {
            if (!passed) runOnUiThread {
                alert("Renderer self-test failed", detail)
            }
        }
    }

    // ------------------------------------------------------------- message actions

    private fun showMessageActions(index: Int, role: String, text: String) {
        MessageActionsMenu.show(this, role, speech.speaking) { action ->
            when (action) {
                MessageAction.COPY -> {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("LocalMind", text))
                    toast("Copied")
                }
                MessageAction.EDIT -> {
                    if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return@show }
                    if (role != "user") return@show
                    editingIndex = index
                    b.etInput.setText(text)
                    b.etInput.setSelection(text.length)
                    b.etInput.requestFocus()
                }
                MessageAction.REGENERATE -> {
                    if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return@show }
                    if (role != "assistant") return@show
                    lifecycleScope.launch {
                        val prevUser = history.take(index).lastOrNull { it.role == "user" }
                            ?: return@launch
                        TranscriptEditor.dropFrom(history, index)
                        incognito.truncate(index)
                        persistTranscriptRewrite()
                        resetTranscript(history.toList())
                        runGeneration(prevUser.content)
                    }
                }
                MessageAction.READ_ALOUD -> readMessageAloud(text)
                MessageAction.STOP_READING -> speech.stop()
                MessageAction.SHARE_REPLY -> ShareHelper.shareText(this, text, "Share reply")
                MessageAction.SHARE_CHAT -> {
                    val full = history.joinToString("\n\n") { t ->
                        val who = if (t.role == "user") "You" else "LocalMind"
                        "$who:\n${t.content}"
                    }
                    ShareHelper.shareText(this, full, "Share chat")
                }
                MessageAction.SHARE_PAIR -> Unit
            }
        }
    }

    // ------------------------------------------------------------- send / edit

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        if (!engine.isLoaded) { toast(getString(R.string.no_model_loaded)); return }
        b.etInput.setText("")

        val editAt = editingIndex
        editingIndex = null
        if (editAt != null && editAt >= 0 && editAt < history.size && history[editAt].role == "user") {
            lifecycleScope.launch { submitEditedMessage(editAt, text) }
        } else {
            addMessage("user", text)
            incognito.markPublicOrPrivate(history.size - 1)
            runGeneration(text)
        }
    }

    private suspend fun submitEditedMessage(index: Int, newText: String) {
        TranscriptEditor.replaceUserTurn(history, index, newText)
        incognito.truncate(index + 1)
        persistTranscriptRewrite()
        resetTranscript(history.toList())
        runGeneration(newText)
    }

    // ------------------------------------------------------------- generation

    private fun runGeneration(question: String) {
        val path = modelPath ?: run { toast(getString(R.string.no_model_loaded)); return }
        val systemPrompt = buildSystemPrompt(question)
        val prompt = engine.formatPrompt(history, systemPrompt)
        if (prompt.isBlank()) { toast("Prompt is empty."); return }

        addMessage("assistant", "")
        val assistantIndex = history.size - 1
        setGeneratingUi(true)

        genJob = lifecycleScope.launch {
            val tokens = engine.sampling.maxTokens
            val collected = StringBuilder()
            engine.generate(prompt, tokens).collect { piece ->
                collected.append(piece)
                val text = LlamaEngine.stripTemplateMarkers(collected.toString(), false)
                runOnUiThread { updateLast(text) }
            }
            val final = LlamaEngine.stripTemplateMarkers(collected.toString())
            if (history.getOrNull(assistantIndex)?.role == "assistant") {
                history[assistantIndex] = Turn("assistant", final)
            }
            incognito.markPublicOrPrivate(assistantIndex)
            runOnUiThread {
                finishLast()
                setGeneratingUi(false)
                updateContextMeter()
                saveChat()
            }
        }
    }

    // ------------------------------------------------------------- model load

    private fun reload() {
        val path = modelPath ?: return
        if (!engine.isLoaded) {
            lifecycleScope.launch { loadModel(path) }
        }
    }

    private suspend fun loadModel(path: String) {
        loadMutex.withLock {
            if (engine.isLoaded) return
            runOnUiThread { b.tvModel.text = getString(R.string.loading) }

            prefs.edit().putString(KEY_LOADING, path)
                .putString(KEY_LOADING_MODE, accelerator.name).commit()

            val file = File(path)
            val result = withContext(Dispatchers.IO) {
                engine.load(path, accelerator, freeRam(), file.length())
            }

            prefs.edit().remove(KEY_LOADING).remove(KEY_LOADING_MODE).commit()

            runOnUiThread {
                if (result.ok) {
                    loadedContext = result.contextSize
                    diagnostics = buildDiagnostics(file, result)
                    b.tvModel.text = modelChipLabel(file, result)
                    updateContextMeter()
                } else {
                    b.tvModel.text = getString(R.string.load_failed)
                    diagnostics = "Load failed:\n${result.error}"
                    alert(getString(R.string.load_failed), result.error)
                }
            }
        }
    }

    private fun importModel(uri: Uri) {
        lifecycleScope.launch {
            runOnUiThread { b.tvModel.text = getString(R.string.importing) }
            val result = withContext(Dispatchers.IO) { store.import(uri) }
            runOnUiThread {
                when (result) {
                    is ModelStore.ImportResult.Success -> {
                        modelPath = result.file.absolutePath
                        engine.unload()
                        loadedContext = 0
                        lifecycleScope.launch { loadModel(modelPath!!) }
                    }
                    is ModelStore.ImportResult.NotEnoughSpace ->
                        alert("Not enough space",
                            "Needed ${fmt(result.needed)}, only ${fmt(result.free)} free.")
                    is ModelStore.ImportResult.Truncated ->
                        alert("Import failed",
                            "Copied ${fmt(result.copied)} of ${fmt(result.expected)}.")
                    is ModelStore.ImportResult.Failed ->
                        alert("Import failed", result.reason)
                }
            }
        }
    }

    // ------------------------------------------------------------- diagnostics

    private fun buildDiagnostics(file: File, result: LoadResult): String = buildString {
        append("LocalMind ${BuildConfig.VERSION_NAME}\n")
        append("Build: ${if (BuildConfig.VULKAN_COMPILED) "GPU (Vulkan) + CPU" else "CPU only"}\n")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n")
        append("ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")}\n")
        append("Cores: ${Runtime.getRuntime().availableProcessors()}\n")
        append("RAM: ${fmt(totalRam())} total, ${fmt(freeRam())} free (${fmt(freeRam())} at load)\n")
        append("Vulkan: driver ${gpuCapability.version}, Android declares ")
        val pmV = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            packageManager.getSystemAvailableFeatures()
                .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }
                ?.version ?: 0
        } else 0
        append("${(pmV shr 22) and 0x3FF}.${(pmV shr 12) and 0x3FF}.${pmV and 0xFFF}\n")
        append("GPU availability: ${gpuCapability.reason}\n")
        append("Backends: ${engine.backendList}\n")
        append("GPU offload supported: ${gpuCapability.available}\n\n")
        append("Model: ${file.name} (${fmt(file.length())})\n")
        append(result.info + "\n")
        append("Requested: ${accelerator.name}\n")
        append("GPU layers: model ${engine.modelLayers}, requested ${engine.requestedGpuLayers}, "
            + "fit in free RAM ${engine.fitGpuLayers}, loaded ${result.gpuLayers}\n")
        append("Loaded: ${result.ok}\n")
        if (result.fellBackToCpu) append("Fell back to CPU (GPU could not load)\n")
        append("Running: ${result.gpuLayers} GPU layers, context ${result.contextSize}, "
            + "${engine.activeThreads} threads, "
            + "${if (engine.activeMmap) "mapped" else "direct read"}\n")
        append("Load took: (see last run)\n")
        append("Last reply: nothing generated yet")
    }

    private fun showDiagnostics() {
        if (diagnostics.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Diagnostics")
            .setMessage(diagnostics)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("LocalMind diagnostics", diagnostics))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun modelChipLabel(file: File, result: LoadResult): String {
        val arch = Regex("arch=([a-z0-9_]+)").find(result.info)?.groupValues?.get(1) ?: "?"
        val layers = result.gpuLayers
        val ctx = result.contextSize
        val mode = when {
            layers == 0 -> "CPU only"
            layers >= engine.modelLayers -> "GPU"
            else -> "CPU + GPU ($layers/${engine.modelLayers} layers)"
        }
        return "${file.nameWithoutExtension.take(28)} | ctx $ctx | devices: $mode"
    }

    // ------------------------------------------------------------- context meter

    private fun updateContextMeter() {
        val ctx = if (loadedContext > 0) loadedContext else 2048
        val used = ContextMeter.estimate(history)
        b.tvContext.text = ContextMeter.label(used, ctx)
    }

    // ------------------------------------------------------------- renderer helpers

    private fun addMessage(role: String, text: String) {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "")
        val idx = history.size
        if (role == "assistant" && (history.isEmpty() || history.last().role != "assistant")) {
            history.add(Turn(role, text))
        } else if (role == "user") {
            history.add(Turn(role, text))
        }
        b.webChat.evaluateJavascript(
            "if(window.addMessage)addMessage('$role','$escaped',$idx);", null
        )
    }

    private fun updateLast(text: String) {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "")
        b.webChat.evaluateJavascript("if(window.updateLast)updateLast('$escaped');", null)
    }

    private fun finishLast() {
        b.webChat.evaluateJavascript("if(window.finishLast)finishLast();", null)
    }

    // ------------------------------------------------------------- UI state

    private fun setGeneratingUi(generating: Boolean) {
        b.btnSend.visibility = if (generating) View.GONE else View.VISIBLE
        b.btnStop.visibility = if (generating) View.VISIBLE else View.GONE
        b.etInput.isEnabled = !generating
    }

    // ------------------------------------------------------------- helpers

    private fun alert(title: String, msg: String) {
        AlertDialog.Builder(this)
            .setTitle(title).setMessage(msg)
            .setPositiveButton("OK", null).show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        speech.shutdown()
        engine.stop()
        if (genJob?.isActive != true) engine.unload()
        super.onDestroy()
    }

    private fun totalRam(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem
    }

    private fun freeRam(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.availMem
    }

    private fun fmt(bytes: Long): String {
        if (bytes < 0) return "? B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
            else -> String.format(Locale.US, "%.0f KB", kb)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
