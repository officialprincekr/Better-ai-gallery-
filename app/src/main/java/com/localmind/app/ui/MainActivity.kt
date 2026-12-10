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
import com.localmind.app.attach.FileAttach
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

    // Feature modules. Each owns one concern and can be replaced on its own.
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

    /** Identity of the chat being written to, so edits update rather than duplicate. */
    private var currentChatId: String? = null
    private var currentChatTitle: String = "New chat"

    /** Set while a user message is being edited; cleared when the edit is sent or cancelled. */
    private var editingIndex: Int? = null

    /** Context window of the loaded model, 0 when none is loaded. */
    private var loadedContext = 0

    /** Turns replayed into the renderer once the page reports it is ready. */
    private var pendingTranscript: List<Turn> = emptyList()
    private var rendererReady = false

    /** System bar and IME insets, kept apart so either can update alone. */
    private var barTop = 0
    private var barBottom = 0
    private var imeBottom = 0
    private var measuredKeyboard = 0

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importModel(it) } }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { attachTextFile(it) } }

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
        updateContextMeter()

        b.modelCard.setOnClickListener { showDiagnostics() }
        b.btnImport.setOnClickListener { closeDrawer(); picker.launch(arrayOf("*/*")) }
        b.btnAttach.setOnClickListener {
            closeDrawer()
            filePicker.launch(arrayOf("text/*", "application/json", "application/xml", "application/javascript", "application/x-sh", "application/x-yaml"))
        }
        b.btnSend.setOnClickListener { onSend() }
        b.btnStop.setOnClickListener { engine.stop() }
        b.btnScrollBottom.visibility = View.GONE
        b.btnScrollBottom.setOnClickListener { scrollChatToEnd() }
        b.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) { onSend(); true } else false
        }
        // Clearing the composer while editing cancels the edit, so a later
        // ordinary message is never mistaken for a rewrite of an old turn.
        b.etInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                if (s.isNullOrEmpty() && editingIndex != null) editingIndex = null
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        })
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
        b.btnModels.setOnClickListener {
            closeDrawer()
            ModelStorageSheet.show(
                activity = this,
                modelsDir = store.modelsDir(),
                currentModelPath = modelPath,
                speech = speech,
                onDeleted = { deleted ->
                    if (deleted.absolutePath == modelPath) {
                        engine.unload()
                        modelPath = null
                        b.tvModel.text = getString(R.string.no_model_loaded)
                    }
                },
            )
        }

        b.etHistorySearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refreshHistory(s?.toString().orEmpty())
            override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) = Unit
        })

        // Chats saved during this session must appear without reopening the app.
        b.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) = refreshHistory()
        })

        setupWorkspaceChips()
        refreshHistory()

        // Back closes the drawer first; a second Back leaves the app as usual.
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

    /**
     * Rebuilds the drawer's chat list from the repository.
     *
     * The list is always derived from ChatRepository.search, so the search box
     * and the list can never drift apart. Incognito turns were filtered out
     * before they were saved, so nothing private can surface here. Pinned
     * chats are listed first; the order inside each group is unchanged.
     */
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
            setOnClickListener {
                closeDrawer()
                openChat(session)
            }
            setOnLongClickListener {
                showChatActions(session)
                true
            }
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

    /** Long-press on a drawer row: rename, pin or unpin, delete. */
    private fun showChatActions(session: ChatSession) {
        val pinLabel = if (pins.isPinned(session.id)) "Unpin" else "Pin to top"
        val actions = arrayOf("Rename", pinLabel, "Delete")
        AlertDialog.Builder(this)
            .setTitle(session.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> renameChat(session)
                    1 -> {
                        pins.setPinned(session.id, !pins.isPinned(session.id))
                        refreshHistory()
                    }
                    else -> confirmDeleteChat(session)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renameChat(session: ChatSession) {
        val input = EditText(this).apply {
            setText(session.title)
            setSelection(session.title.length)
            setSingleLine(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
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
                chats.delete(session.id)
                pins.forget(session.id)
                // Deleting the open chat must not leave the screen writing back
                // into a record that no longer exists.
                if (currentChatId == session.id) currentChatId = null
                refreshHistory()
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    /**
     * Workspace chips switch the section without ever pretending a text model
     * can produce media. An unavailable chip explains what engine is missing
     * and the selection snaps back to Chat.
     */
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
                workspace = picked
                toast("${picked.title} workspace")
            } else {
                alert(picked.title, picked.note)
                group.check(R.id.chipChat)
            }
        }
    }

    /**
     * Applies new sampling to the running model immediately.
     *
     * llama.cpp's sampler chain is rebuilt in place, so nothing reloads and the
     * conversation keeps its cached context. A system prompt is stored here and
     * used on the next prompt; models whose template has no system role drop it
     * automatically inside the engine.
     */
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

    /**
     * Incognito can be switched at any point in a conversation.
     *
     * The engine still receives every turn, so context is unbroken; only the
     * turns marked private are withheld from disk. Leaving incognito resumes
     * saving for later turns without retroactively exposing the private ones.
     */
    private fun toggleIncognito(enable: Boolean) {
        incognito.setEnabled(enable)
        updateIncognitoUi()
        toast(getString(if (enable) R.string.incognito_on else R.string.incognito_off))
    }

    /** Keeps the top-bar icon and the subtitle telling the same story. */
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
        saveChat()
        history.clear()
        incognito.reset()
        updateIncognitoUi()
        currentChatId = null
        currentChatTitle = "New chat"
        editingIndex = null
        resetTranscript(emptyList())
        refreshHistory()
        updateContextMeter()
    }

    private fun openChat(session: ChatSession) {
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        saveChat()
        history.clear()
        session.messages.forEach { history.add(Turn(it.role, it.content)) }
        incognito.reset()
        updateIncognitoUi()
        currentChatId = session.id
        currentChatTitle = session.title
        editingIndex = null
        resetTranscript(history.toList())
        refreshHistory()
        updateContextMeter()
    }

    /**
     * Persists the public part of this conversation.
     *
     * Incognito turns are filtered out here rather than at capture time, so the
     * live context the model sees is never altered by the privacy setting.
     */
    private fun saveChat() {
        if (history.isEmpty()) return
        val keep = incognito.publicIndexes(history.size)
            .mapNotNull { history.getOrNull(it) }
            .map { ChatMessage(it.role, it.content) }
        if (keep.isEmpty()) return
        val id = currentChatId ?: ChatSession().id.also { currentChatId = it }
        chats.save(ChatSession(id = id, title = currentChatTitle, messages = keep))
    }

    /**
     * Rewrites the saved copy after edit or regenerate removed turns.
     *
     * saveChat only ever adds, so without this a dropped reply would come back
     * the next time the chat is opened. If nothing public is left the saved
     * record is removed, so an old prompt cannot linger in the drawer.
     */
    private fun persistTranscriptRewrite() {
        val id = currentChatId ?: return
        val keep = incognito.publicIndexes(history.size)
            .mapNotNull { history.getOrNull(it) }
            .map { ChatMessage(it.role, it.content) }
        if (keep.isEmpty()) {
            chats.delete(id)
            pins.forget(id)
            currentChatId = null
        } else {
            chats.save(ChatSession(id = id, title = currentChatTitle, messages = keep))
        }
        refreshHistory()
    }

    /**
     * Clears the transcript by reloading the renderer, then replays the given
     * turns once the page reports ready. Replaying before onPageFinished would
     * race the load and silently drop messages.
     */
    private fun resetTranscript(turns: List<Turn>) {
        pendingTranscript = turns
        rendererReady = false
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    private fun replayTranscript() {
        pendingTranscript.forEach { addMessage(it.role, it.content) }
        pendingTranscript = emptyList()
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
    /** Speaks a reply after turning its Markdown and LaTeX into words. */
    @Suppress("unused")
    private fun readMessageAloud(text: String) {
        speech.speak(MathToSpeech.speakable(text))
    }

    /**
     * The system prompt for one turn: the user's own instructions, plus at
     * most one short routed line asking for paste-ready content inside a
     * fenced block. No second model, no network, no permission.
     */
    private fun buildSystemPrompt(question: String): String =
        SkillRouter.systemPromptFor(
            question = question,
            userPrompt = settingsStore.systemPromptText,
            enabled = settingsStore.personaEnabled,
        )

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
        append("Mode when it died: ${mode ?: "unknown"}\n\n")
        append("Previous exit:\n$exit")
    }

    /** Conservative advisory estimate, not a load limit. */
    private fun budget(): Long = ((freeRam() - (256L shl 20)) * 10 / 11).coerceAtLeast(0)

    // ------------------------------------------------------------- insets

    /**
     * On API 30 and above the IME inset is authoritative. Older releases resize
     * the window instead, so only the system bars are padded there.
     *
     * Insets go to the chat content, not the DrawerLayout root: DrawerLayout
     * lays its children out from its own edges and ignores its padding, which
     * left the top bar under the status bar and the composer under the
     * keyboard. This listener also replaces contentRoot's fitsSystemWindows
     * handling, so the padding is applied exactly once.
     */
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
                installMessageActions()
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

            /** Opens the per-message action sheet for the tapped message. */
            @JavascriptInterface
            fun messageActions(index: Int, role: String) {
                runOnUiThread { showMessageActions(index, role) }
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

    /**
     * Turns each message's single icon into a compact actions button.
     *
     * Injected from Kotlin so chat.html, and with it KaTeX, output cards, code
     * copy and manual text selection, stays untouched. The handler runs in the
     * capture phase and only reacts to the message-level icon, never to the
     * code-block or output-card copy buttons. A small observer gives messages
     * added later the same icon. __lmTruncate drops trailing bubbles that are
     * not part of the transcript, such as an empty reply.
     */
    private fun installMessageActions() {
        b.webChat.evaluateJavascript(
            "(function(){if(window.__lmActions)return;window.__lmActions=1;" +
                "window.__lmTruncate=function(n){var a=document.querySelectorAll('#chat .msg');" +
                "for(var i=a.length-1;i>=n;i--){a[i].parentNode.removeChild(a[i]);}" +
                "if(window.sources&&sources.length>n){sources.length=n;}};" +
                "function idx(m){var a=document.querySelectorAll('#chat .msg');" +
                "for(var i=0;i<a.length;i++){if(a[i]===m)return i;}return -1;}" +
                "function fix(){var bs=document.querySelectorAll('.copybar .cbtn');" +
                "for(var j=0;j<bs.length;j++){if(bs[j].getAttribute('data-lm')!=='1'){" +
                "bs[j].setAttribute('data-lm','1');bs[j].innerHTML='&#8942;';" +
                "bs[j].style.fontSize='18px';bs[j].style.lineHeight='16px';" +
                "bs[j].setAttribute('aria-label','Message actions');}}}" +
                "fix();var c=document.getElementById('chat');" +
                "if(c&&window.MutationObserver)new MutationObserver(fix).observe(c,{childList:true});" +
                "document.addEventListener('click',function(e){" +
                "if(!(window.Android&&window.Android.messageActions))return;" +
                "var t=e.target;var b=t&&t.closest?t.closest('.copybar .cbtn'):null;if(!b)return;" +
                "var m=b.closest('.msg');if(!m)return;" +
                "e.preventDefault();e.stopImmediatePropagation();" +
                "var role=m.classList.contains('user')?'user':'assistant';" +
                "window.Android.messageActions(idx(m),role);},true);})();",
            null,
        )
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

                // A fresh handle starts with default sampling, so the user's
                // stored preset is re-applied after every successful load.
                if (r.ok) engine.setSampling(settingsStore.current())
                loadedContext = if (r.ok) r.contextSize else 0
                updateContextMeter()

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

    /** Inserts a small text/code file into the composer for the next prompt. */
    private fun attachTextFile(uri: Uri) {
        when (val result = FileAttach.read(this, uri)) {
            is FileAttach.Result.Success -> {
                val a = result.attachment
                val current = b.etInput.text?.toString().orEmpty()
                val header = "Attached file: ${a.name} (${fmt(a.bytes)})${if (a.truncated) " — truncated" else ""}"
                val block = "\n\n---\n$header\n```text\n${a.content}\n```\n---\n"
                b.etInput.setText((current + block).trimStart())
                b.etInput.setSelection(b.etInput.text?.length ?: 0)
                toast(getString(R.string.attached_toast, a.name))
            }
            is FileAttach.Result.TooLarge -> toast(getString(R.string.attach_too_large, result.limit / 1024))
            is FileAttach.Result.Unsupported -> toast(getString(R.string.attach_unsupported))
            is FileAttach.Result.Failed -> toast(getString(R.string.attach_failed, result.reason))
        }
    }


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

        // Read before clearing the field: clearing it cancels an edit.
        val edit = editingIndex
        b.etInput.setText("")
        if (edit != null) {
            applyEditedMessage(edit, text)
            return
        }

        // The turn is marked before it is appended, so a message typed while
        // incognito is on never reaches disk even though the model still sees it.
        incognito.markTurn(history.size)
        history.add(Turn(TranscriptEditor.ROLE_USER, text))
        if (currentChatTitle == "New chat") currentChatTitle = text
        addMessage(TranscriptEditor.ROLE_USER, text)
        updateContextMeter()
        runGeneration()
    }

    /**
     * Rewrites one user turn, drops the replies that answered the old text and
     * answers again. The edited turn follows the current incognito setting.
     */
    private fun applyEditedMessage(index: Int, text: String) {
        editingIndex = null
        if (!TranscriptEditor.canEdit(history, index)) {
            toast("That message can no longer be edited.")
            return
        }
        val rewritten = TranscriptEditor.withEditedUserTurn(history, index, text)
        history.clear()
        history.addAll(rewritten)
        incognito.truncate(index)
        incognito.markTurn(index)
        if (index == 0) currentChatTitle = text
        resetTranscript(history.toList())
        persistTranscriptRewrite()
        updateContextMeter()
        runGeneration()
    }

    /** Drops the chosen reply and everything after it, then answers again. */
    private fun regenerateReply(index: Int) {
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        if (!engine.isLoaded || loadMutex.isLocked) { toast(getString(R.string.model_not_ready)); return }
        if (!TranscriptEditor.canRegenerate(history, index)) {
            toast("That reply can no longer be regenerated.")
            return
        }
        val trimmed = TranscriptEditor.forRegenerate(history, index)
        history.clear()
        history.addAll(trimmed)
        incognito.truncate(history.size)
        editingIndex = null
        b.etInput.setText("")
        resetTranscript(history.toList())
        persistTranscriptRewrite()
        updateContextMeter()
        runGeneration()
    }

    /**
     * The one generation path, shared by Send, Edit and Regenerate, so prompt
     * building, streaming, stats and saving cannot drift apart. The engine
     * reuses the common prefix of its KV cache, so a shortened history needs no
     * native change.
     */
    private fun runGeneration() {
        addMessage(TranscriptEditor.ROLE_ASSISTANT, "")
        val prompt = engine.formatPrompt(history, buildSystemPrompt(history.lastOrNull { it.role == "user" }?.content ?: ""))
        val sb = StringBuilder()
        val started = SystemClock.elapsedRealtime()
        lastFirstTokenSeconds = 0.0
        setGeneratingUi(true)
        // A slow device can take tens of seconds before the first token. An
        // empty bubble with no counter looks identical to a hang, so the wait
        // is reported from the first second instead of from the first token.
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
                    // The empty bubble is not part of the transcript. Removing it
                    // keeps on-screen positions equal to history positions, which
                    // the message menu relies on.
                    b.webChat.evaluateJavascript(
                        "if(window.__lmTruncate)__lmTruncate(${history.size});", null)
                    toast("No output. Try a shorter question.")
                } else {
                    incognito.markTurn(history.size)
                    history.add(Turn(TranscriptEditor.ROLE_ASSISTANT, sb.toString()))
                    saveChat()
                    updateContextMeter()
                }
            } finally {
                // Finalises any equation that was held back mid stream.
                b.webChat.evaluateJavascript("if(window.finishLast)finishLast();", null)
                setGeneratingUi(false)
            }
        }
    }

    /** The role is re-checked against the transcript; the page is never trusted. */
    private fun showMessageActions(index: Int, claimedRole: String) {
        if (index !in history.indices) return
        val role = history[index].role
        if (role != claimedRole) return
        MessageActionsMenu.show(this, role) { action ->
            when (action) {
                MessageAction.COPY -> copyMessage(index)
                MessageAction.EDIT -> beginEdit(index)
                MessageAction.REGENERATE -> regenerateReply(index)
                MessageAction.SHARE_REPLY ->
                    ShareHelper.shareText(this, ShareHelper.reply(history, index), "Share reply")
                MessageAction.SHARE_PAIR ->
                    ShareHelper.shareText(this, ShareHelper.promptAndReply(history, index), "Share prompt and reply")
                MessageAction.SHARE_CHAT ->
                    ShareHelper.shareText(this, ShareHelper.wholeChat(history), "Share chat")
            }
        }
    }

    private fun copyMessage(index: Int) {
        val text = history.getOrNull(index)?.content ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("localmind message", text))
        toast(getString(R.string.copied))
    }

    private fun beginEdit(index: Int) {
        if (genJob?.isActive == true) { toast(getString(R.string.still_answering)); return }
        if (!TranscriptEditor.canEdit(history, index)) return
        val text = history[index].content
        b.etInput.setText(text)
        b.etInput.setSelection(text.length)
        // Set after setText: the composer watcher clears the edit on empty text.
        editingIndex = index
        b.etInput.requestFocus()
        toast("Edit, then tap Send. Replies after this message will be replaced.")
    }

    private fun updateContextMeter() {
        val used = ContextMeter.estimateTokens(history, settingsStore.systemPrompt)
        b.tvContext.text = ContextMeter.label(used, loadedContext)
    }

    /**
     * Speed is reported from the engine's decode count, not from the number of
     * emitted strings: the native side returns an empty piece while a UTF-8
     * sequence is incomplete and buffers text while a stop marker may still be
     * forming, so counting emissions once showed a full sentence as "1 tokens".
     */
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
            // With no model loaded the chip doubles as the renderer check, so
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
        speech.shutdown()
        engine.stop()
        if (genJob?.isActive != true) engine.unload()
        super.onDestroy()
    }
}
