package com.localmind.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Activity
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.print.PrintAttributes
import android.print.PrintManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListPopupWindow
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.localmind.app.BuildConfig
import com.localmind.app.R
import com.localmind.app.databinding.ActivityMainBinding
import com.localmind.app.databinding.DialogTtsSettingsBinding
import com.localmind.app.engine.Accelerator
import com.localmind.app.engine.BackupManager
import com.localmind.app.engine.DeviceCapabilityGuard
import com.localmind.app.engine.GenerationSettings
import com.localmind.app.engine.LlamaEngine
import com.localmind.app.engine.LoadResult
import com.localmind.app.engine.ModelStore
import com.localmind.app.engine.RamLevel
import com.localmind.app.engine.SettingsStore
import com.localmind.app.engine.TtsEngine
import com.localmind.app.engine.Turn
import com.localmind.app.security.AppLockManager
import com.localmind.app.skills.NetworkMonitor
import com.localmind.app.skills.Skill
import com.localmind.app.skills.SkillManager
import com.localmind.app.skills.SkillMediator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        const val ACTION_NEW_CHAT = "com.localmind.app.ACTION_NEW_CHAT"
        const val ACTION_VOICE_CHAT = "com.localmind.app.ACTION_VOICE_CHAT"
        const val ACTION_OPEN_NOTES = "com.localmind.app.ACTION_OPEN_NOTES"
        const val DRAFT_SAVE_DELAY_MS = 250L
        const val UNDO_SNACKBAR_MS = 5000
    }

    private lateinit var b: ActivityMainBinding
    private val engine = LlamaEngine()
    private lateinit var ttsEngine: TtsEngine
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var skillManager: SkillManager
    private lateinit var skillMediator: SkillMediator
    private lateinit var store: ModelStore
    private lateinit var settingsStore: SettingsStore
    private var genSettings = GenerationSettings()
    private val loadMutex = Mutex()

    private var modelPath: String? = null
    private var accelerator = Accelerator.CPU
    private var genJob: Job? = null
    private var diagnostics = ""
    private val history = mutableListOf<Turn>()
    private var autoReadTts = false
    private var waitingForTtsRestart = false

    // App lock state (only active when settingsStore.appLockEnabled is true).
    private var appUnlocked = false
    private var lockPromptShowing = false
    private var skipNextLockOnce = false

    // Battery / thermal warning dedup so healthy/unchanged states never spam.
    private var lastGuardWarning: String? = null

    // Speaking pulse animation on btnListen.
    private var listenPulseAnimator: ObjectAnimator? = null

    // Draft debounce & slash autocomplete popup.
    private var draftSaveRunnable: Runnable? = null
    private var slashPopup: ListPopupWindow? = null
    private var slashMatches: List<Skill> = emptyList()

    // Voice input (SpeechRecognizer -> composer text).
    private var recognizer: SpeechRecognizer? = null
    private var voiceActive = false
    /** True once a partial result has replaced the composer text. */
    private var voicePartialShown = false

    /** System bar and IME insets, kept apart so either can update alone. */
    private var barTop = 0
    private var barBottom = 0
    private var imeBottom = 0
    private var measuredKeyboard = 0

    // Earphone disconnect receiver (auto-pauses TTS playback).
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && ttsEngine.isSpeaking) {
                ttsEngine.stop()
                toast("Audio paused (headphones disconnected)")
            }
        }
    }
    private var noisyRegistered = false

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { importModel(it) } }

    private val ttsManifestPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { loadTtsManifest(it) } }

    private val exportMdLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri -> uri?.let { exportChatMarkdown(it) } }

    private val backupExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let { performBackupExport(it) } }

    private val backupRestoreLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { performBackupRestore(it) } }

    private val keyguardLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        lockPromptShowing = false
        if (result.resultCode == Activity.RESULT_OK) {
            appUnlocked = true
        } else if (settingsStore.appLockEnabled) {
            showAppLockRetryDialog("Authentication cancelled.")
        }
    }

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startListening() else toast(getString(R.string.voice_permission))
    }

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
        settingsStore = SettingsStore(this)
        genSettings = settingsStore.load()
        autoReadTts = settingsStore.ttsAutoRead || genSettings.continuousVoice
        networkMonitor = NetworkMonitor(this)
        skillManager = SkillManager(this)
        skillMediator = SkillMediator(skillManager)
        engine.init()
        ttsEngine = TtsEngine(this).also { tts ->
            tts.speed = settingsStore.ttsSpeed
            tts.initFallback()
            tts.onSpeakingChanged = { speaking ->
                runOnUiThread {
                    b.btnListen.setIconResource(if (speaking) R.drawable.ic_stop else R.drawable.ic_listen)
                    b.btnListen.contentDescription = getString(
                        if (speaking) R.string.tts_stop else R.string.action_listen
                    )
                    if (speaking) startListenPulse() else stopListenPulse()
                    updateWakeLock()
                    if (!speaking && waitingForTtsRestart && genSettings.continuousVoice) {
                        waitingForTtsRestart = false
                        b.root.postDelayed({
                            if (genSettings.continuousVoice && !voiceActive && genJob?.isActive != true) {
                                startListening()
                            }
                        }, 300)
                    }
                }
            }
        }
        LlamaEngine.loadError?.let {
            b.tvModel.text = getString(R.string.engine_error_title)
            showErrorDialog(
                getString(R.string.engine_error_title),
                "The inference library did not load.",
                it,
            )
        }

        setupAcceleratorSpinner()
        setupWebView()
        setupComposerListeners()
        applyEnterBehavior()

        b.modelCard.setOnClickListener { showDiagnostics() }
        b.tvRamBadge.setOnClickListener {
            hapticTap()
            showModelsDialog()
        }
        b.tvOfflineBanner.setOnClickListener { b.tvOfflineBanner.visibility = View.GONE }
        b.fabScrollBottom.setOnClickListener {
            hapticTap()
            scrollChatToEnd()
        }
        b.btnImport.setOnClickListener {
            skipNextLockOnce = true
            runCatching { picker.launch(arrayOf("*/*")) }
                .onFailure { err -> showErrorDialog(getString(R.string.import_failed), err.message ?: "", "$err") }
        }
        b.btnSend.setOnClickListener {
            hapticTap()
            onSend()
        }
        b.btnStop.setOnClickListener {
            hapticTap()
            waitingForTtsRestart = false
            engine.stop()
            ttsEngine.stop()
            updateWakeLock()
        }
        b.btnMic.setOnClickListener {
            hapticTap()
            onMicTap()
        }
        b.btnListen.setOnClickListener {
            hapticTap()
            onListenClick()
        }
        b.btnListen.setOnLongClickListener {
            hapticTap()
            showTtsSettingsDialog()
            true
        }
        // Focusing the field must bring the newest message and the composer into
        // view together, not just open the keyboard over them.
        b.etInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) b.root.postDelayed({ scrollChatToEnd() }, 250)
        }

        val handledIntent = handleIncomingIntent(intent)
        if (!handledIntent) {
            val savedDraft = settingsStore.draftText
            if (savedDraft.isNotEmpty()) {
                b.etInput.setText(savedDraft)
                b.etInput.setSelection(savedDraft.length)
            }
        }

        updateContextMeter()
        updateDeviceGuards()
        store.lastModel()?.let {
            modelPath = it.absolutePath
            updateRamBadge(modelPath)
            reload()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        runCatching { networkMonitor.register() }
        if (networkMonitor.isOnline()) {
            b.tvOfflineBanner.visibility = View.GONE
        }
        registerNoisyReceiver()
    }

    override fun onResume() {
        super.onResume()
        if (settingsStore.appLockEnabled && !appUnlocked && !lockPromptShowing) {
            promptAppLock()
        }
    }

    override fun onStop() {
        runCatching { networkMonitor.unregister() }
        unregisterNoisyReceiver()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dismissSlashPopup()
        if (settingsStore.appLockEnabled && !isChangingConfigurations) {
            if (skipNextLockOnce) {
                skipNextLockOnce = false
            } else {
                appUnlocked = false
            }
        } else {
            skipNextLockOnce = false
        }
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_new_chat -> {
                hapticTap()
                startNewChat()
                true
            }
            R.id.action_skills -> {
                SkillsSheet.show(
                    context = this,
                    skillManager = skillManager,
                    isOnline = networkMonitor.isOnline(),
                    onImportUrl = { url ->
                        lifecycleScope.launch {
                            val res = skillManager.importFromGitHub(url)
                            if (res.ok && res.skill != null) {
                                toast(getString(R.string.skill_import_ok, res.skill.displayName))
                            } else {
                                alert(getString(R.string.skill_import_title), res.error)
                            }
                        }
                    },
                ) { skill ->
                    b.etInput.setText(skill.example)
                    b.etInput.setSelection(b.etInput.text.length)
                    b.etInput.requestFocus()
                }
                true
            }
            R.id.action_models -> {
                hapticTap()
                showModelsDialog()
                true
            }
            R.id.action_export -> {
                hapticTap()
                showExportDialog()
                true
            }
            R.id.action_clear_chat -> {
                hapticTap()
                clearChatWithUndo()
                true
            }
            R.id.action_settings -> {
                SettingsDialog.show(
                    this,
                    settingsStore,
                    modelPath,
                    onSaved = { updated, contextChanged ->
                        genSettings = updated
                        settingsStore.save(updated)
                        if (updated.continuousVoice) {
                            autoReadTts = true
                        } else {
                            waitingForTtsRestart = false
                            autoReadTts = settingsStore.ttsAutoRead
                        }
                        if (contextChanged && modelPath != null) {
                            reload()
                        } else {
                            engine.applySampling(updated)
                            updateContextMeter()
                            toast(getString(R.string.settings_saved))
                        }
                    },
                    onBackup = { launchBackupExport() },
                    onRestore = { launchBackupRestore() },
                    onPrefsChanged = { applyExperiencePrefs() },
                )
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ------------------------------------------------------------- experience prefs

    private fun applyExperiencePrefs() {
        runCatching {
            b.webChat.settings.textZoom = settingsStore.chatFontScale.coerceIn(85, 140)
        }
        applySyntaxHighlightSetting()
        applyEnterBehavior()
        updateDeviceGuards()
    }

    private fun applySyntaxHighlightSetting() {
        val enabled = settingsStore.isSyntaxHighlightEnabled(this)
        evalJs("if(window.setSyntaxHighlight)setSyntaxHighlight($enabled);")
    }

    private fun applyEnterBehavior() {
        if (settingsStore.enterToSend) {
            b.etInput.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            b.etInput.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    hapticTap()
                    onSend()
                    true
                } else {
                    false
                }
            }
            b.etInput.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN &&
                    !event.isShiftPressed
                ) {
                    hapticTap()
                    onSend()
                    true
                } else {
                    false
                }
            }
        } else {
            b.etInput.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            b.etInput.setOnEditorActionListener(null)
            b.etInput.setOnKeyListener(null)
        }
    }

    private fun updateDeviceGuards() {
        val check = DeviceCapabilityGuard.checkBatteryAndThermal(this)
        if (!check.capable && check.message.isNotBlank()) {
            if (lastGuardWarning != check.message) {
                lastGuardWarning = check.message
                toast(check.message)
            }
        } else {
            lastGuardWarning = null
        }
    }

    private fun hapticTap() {
        if (settingsStore.hapticsEnabled) {
            runCatching { b.root.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
        }
    }

    private fun updateWakeLock() {
        val keepAwake = genJob?.isActive == true || voiceActive || ttsEngine.isSpeaking
        if (keepAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ------------------------------------------------------------- intents & shortcuts

    private fun handleIncomingIntent(intent: Intent?): Boolean {
        intent ?: return false
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("text/") == true) {
                    val text = runCatching {
                        intent.getStringExtra(Intent.EXTRA_TEXT)
                            ?: intent.clipData?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(this)?.toString()
                    }.getOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        b.root.post { showSharedTextDialog(text) }
                        return true
                    }
                }
                false
            }
            ACTION_NEW_CHAT -> {
                b.root.post { startNewChat() }
                true
            }
            ACTION_VOICE_CHAT -> {
                b.root.post { onMicTap() }
                true
            }
            ACTION_OPEN_NOTES -> {
                b.root.post { openNotesShortcut() }
                true
            }
            else -> false
        }
    }

    private fun showSharedTextDialog(text: String) {
        val activeCtx = activeCtxForEstimate()
        val sizeCheck = DeviceCapabilityGuard.checkSharedTextSize(this, text.length, activeCtx)
        val preview = if (text.length > 260) text.take(260) + "…" else text
        val msg = buildString {
            append(preview)
            if (!sizeCheck.capable && sizeCheck.message.isNotBlank()) {
                append("\n\n⚠ ")
                append(sizeCheck.message)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.share_title)
            .setMessage(msg)
            .setPositiveButton(R.string.share_summarize) { _, _ ->
                sendSharedPrompt("Summarize the following text clearly:\n\n$text")
            }
            .setNeutralButton(R.string.share_translate) { _, _ ->
                sendSharedPrompt("Translate the following text into natural Hinglish and English:\n\n$text")
            }
            .setNegativeButton(R.string.share_read_aloud) { _, _ ->
                hapticTap()
                runCatching { ttsEngine.speak(text) }
                    .onFailure { err -> showErrorDialog(getString(R.string.tts_permission), "$err") }
            }
            .show()
    }

    private fun sendSharedPrompt(prompt: String) {
        b.etInput.setText(prompt)
        b.etInput.setSelection(prompt.length)
        onSend()
    }

    private fun openNotesShortcut() {
        lifecycleScope.launch {
            val res = skillManager.execute("notes", "", isOnline = true)
            addMessage("assistant", res.content)
            history.add(Turn("assistant", res.content))
            updateContextMeter()
        }
    }

    // ------------------------------------------------------------- app lock

    private fun promptAppLock() {
        if (!AppLockManager.canAuthenticate(this)) {
            appUnlocked = true
            return
        }
        lockPromptShowing = true
        AppLockManager.authenticate(
            activity = this,
            title = getString(R.string.app_lock_title),
            subtitle = getString(R.string.app_lock_subtitle),
            onSuccess = {
                runOnUiThread {
                    lockPromptShowing = false
                    appUnlocked = true
                }
            },
            onError = { err ->
                runOnUiThread {
                    lockPromptShowing = false
                    if (!appUnlocked && settingsStore.appLockEnabled) {
                        showAppLockRetryDialog(err)
                    }
                }
            },
            onFallbackIntent = { fallback ->
                runOnUiThread {
                    skipNextLockOnce = true
                    runCatching { keyguardLauncher.launch(fallback) }
                        .onFailure {
                            skipNextLockOnce = false
                            lockPromptShowing = false
                            showAppLockRetryDialog("Device credential prompt unavailable.")
                        }
                }
            },
        )
    }

    private fun showAppLockRetryDialog(reason: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.app_lock_title)
            .setMessage(reason.ifBlank { getString(R.string.app_lock_subtitle) })
            .setCancelable(false)
            .setPositiveButton("Unlock") { _, _ -> promptAppLock() }
            .setNegativeButton("Exit") { _, _ -> finish() }
            .show()
    }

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
        evalJs("if(window.scrollToEnd)scrollToEnd();")
    }

    private fun evalJs(script: String) {
        runCatching { b.webChat.evaluateJavascript(script, null) }
    }

    // ------------------------------------------------------------- setup

    private fun setupAcceleratorSpinner() {
        // A CPU-only APK cannot honour the GPU entries. Offering them would
        // promise something the installed binary cannot do.
        val labels = if (engine.vulkanCompiled) {
            listOf("CPU", "GPU", "CPU + GPU (balanced)")
        } else {
            listOf("CPU")
        }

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
        b.webChat.settings.textZoom = settingsStore.chatFontScale.coerceIn(85, 140)
        b.webChat.setBackgroundColor(Color.BLACK)
        b.webChat.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                applySyntaxHighlightSetting()
                runCatching {
                    b.webChat.settings.textZoom = settingsStore.chatFontScale.coerceIn(85, 140)
                }
            }
        }
        b.webChat.addJavascriptInterface(WebBridge(), "Android")
        b.webChat.loadUrl("file:///android_asset/chat.html")
    }

    private inner class WebBridge {
        @JavascriptInterface
        fun copyText(text: String) {
            runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("localmind", text))
            }
            runOnUiThread {
                hapticTap()
                toast(getString(R.string.copied))
            }
        }

        @JavascriptInterface
        fun onScrollState(atBottom: Boolean) {
            runOnUiThread {
                if (atBottom) {
                    if (b.fabScrollBottom.visibility == View.VISIBLE) {
                        b.fabScrollBottom.hide()
                    }
                } else {
                    if (b.fabScrollBottom.visibility != View.VISIBLE) {
                        b.fabScrollBottom.show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun useStarter(prompt: String) {
            runOnUiThread {
                hapticTap()
                b.etInput.setText(prompt)
                b.etInput.setSelection(prompt.length)
                b.etInput.requestFocus()
            }
        }
    }

    private fun setupComposerListeners() {
        b.etInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                scheduleDraftSave(text)
                updateSlashAutocomplete(text)
                updateContextMeter()
            }
        })
    }

    private fun scheduleDraftSave(text: String) {
        draftSaveRunnable?.let { b.etInput.removeCallbacks(it) }
        val r = Runnable { settingsStore.draftText = text }
        draftSaveRunnable = r
        b.etInput.postDelayed(r, DRAFT_SAVE_DELAY_MS)
    }

    private fun clearDraft() {
        draftSaveRunnable?.let { b.etInput.removeCallbacks(it) }
        draftSaveRunnable = null
        settingsStore.draftText = ""
    }

    private fun updateSlashAutocomplete(text: String) {
        if (!text.startsWith("/") || text.contains(" ") || text.contains("\n")) {
            dismissSlashPopup()
            return
        }
        val query = text.lowercase(Locale.US)
        val matches = skillManager.allSkills().filter {
            "/${it.id}".lowercase(Locale.US).startsWith(query)
        }
        if (matches.isEmpty()) {
            dismissSlashPopup()
            return
        }
        slashMatches = matches
        val labels = matches.map { "/${it.id} — ${it.displayName}" }
        val popup = slashPopup ?: ListPopupWindow(this).also { lp ->
            lp.anchorView = b.composerCard
            lp.isModal = false
            lp.setOnItemClickListener { _, _, position, _ ->
                val picked = slashMatches.getOrNull(position) ?: return@setOnItemClickListener
                val fill = "/${picked.id} "
                b.etInput.setText(fill)
                b.etInput.setSelection(fill.length)
                hapticTap()
                lp.dismiss()
            }
            slashPopup = lp
        }
        popup.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels))
        popup.width = b.composerCard.width.takeIf { it > 0 } ?: ListPopupWindow.MATCH_PARENT
        popup.height = ListPopupWindow.WRAP_CONTENT
        if (!popup.isShowing) {
            runCatching { popup.show() }
        }
    }

    private fun dismissSlashPopup() {
        runCatching {
            if (slashPopup?.isShowing == true) slashPopup?.dismiss()
        }
    }

    // ------------------------------------------------------------- model I/O

    private fun importModel(uri: Uri) {
        b.tvModel.text = getString(R.string.copying_model)
        b.btnImport.isEnabled = false
        b.progressLoad.isIndeterminate = false
        b.progressLoad.progress = 0
        b.progressLoad.visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    store.import(uri) { pct ->
                        runOnUiThread {
                            b.progressLoad.isIndeterminate = false
                            b.progressLoad.progress = pct
                        }
                    }
                }
                b.btnImport.isEnabled = true
                when (result) {
                    is ModelStore.ImportResult.Success -> {
                        modelPath = result.file.absolutePath
                        updateRamBadge(modelPath)
                        reload()
                    }
                    is ModelStore.ImportResult.NotEnoughSpace -> {
                        b.tvModel.text = getString(R.string.import_failed)
                        showErrorDialog(
                            "Not enough storage",
                            "This model needs ${fmt(result.needed)} but only ${fmt(result.free)} is free.",
                        )
                    }
                    is ModelStore.ImportResult.Truncated -> {
                        b.tvModel.text = getString(R.string.import_failed)
                        showErrorDialog(
                            "The copy stopped early",
                            "Only ${fmt(result.copied)} of ${fmt(result.expected)} arrived.\n\n" +
                                "Move the .gguf to this phone's internal storage, then import it from " +
                                "there. Cloud folders such as Drive often stop partway.",
                        )
                    }
                    is ModelStore.ImportResult.Failed -> {
                        b.tvModel.text = getString(R.string.import_failed)
                        showErrorDialog(getString(R.string.import_failed), result.reason)
                    }
                }
            } finally {
                b.progressLoad.visibility = View.GONE
            }
        }
    }

    private fun reload() {
        val path = modelPath ?: return
        val want = accelerator
        val f = File(path)
        val defaultThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val maxThreads = DeviceCapabilityGuard.effectiveThreads(this, defaultThreads)
        val btCheck = DeviceCapabilityGuard.checkBatteryAndThermal(this)
        if (!btCheck.capable && btCheck.message.isNotBlank()) {
            lastGuardWarning = btCheck.message
            toast(btCheck.message)
        }

        b.tvModel.text = getString(R.string.loading_model, f.name, want.label())
        b.tvStats.text = ""
        b.btnSend.isEnabled = false
        b.btnImport.isEnabled = false
        b.progressLoad.isIndeterminate = true
        b.progressLoad.visibility = View.VISIBLE
        updateRamBadge(path)

        lifecycleScope.launch {
            try {
                engine.stop()
                genJob?.cancelAndJoin()
                loadMutex.withLock {
                    val r = withContext(Dispatchers.Default) {
                        engine.load(path, want, genSettings.contextSize, maxThreads = maxThreads).also { res ->
                            if (res.ok) engine.applySampling(genSettings)
                        }
                    }
                    b.btnImport.isEnabled = true
                    b.btnSend.isEnabled = true
                    diagnostics = buildDiagnostics(f, r)
                    b.tvModel.text = when {
                        !r.ok -> getString(R.string.load_failed_short)
                        r.gpuLayers > 0 ->
                            "${f.name}  \u00b7  ${r.gpuLayers} layers on GPU  \u00b7  ctx ${r.contextSize}"
                        else ->
                            "${f.name}  \u00b7  CPU, ${engine.activeThreads} threads  \u00b7  ctx ${r.contextSize}"
                    }
                    if (!r.ok) {
                        showErrorDialog(getString(R.string.load_failed_title), loadAdvice(f, r), diagnostics)
                    } else {
                        settingsStore.addRecentModel(path)
                        updateContextMeter()
                        if (r.fellBackToCpu) toast(getString(R.string.load_falling_back_cpu))
                    }
                }
            } finally {
                b.progressLoad.visibility = View.GONE
            }
        }
    }

    private fun updateRamBadge(path: String?) {
        val file = path?.let { File(it) }?.takeIf { it.exists() }
        if (file == null) {
            b.tvRamBadge.visibility = View.GONE
            return
        }
        val level = DeviceCapabilityGuard.ramHeadroomLevel(this, file.length())
        val (labelRes, colorRes) = when (level) {
            RamLevel.GOOD -> R.string.ram_good to R.color.success
            RamLevel.TIGHT -> R.string.ram_tight to R.color.warning
            RamLevel.CRITICAL -> R.string.ram_critical to R.color.error
        }
        b.tvRamBadge.setText(labelRes)
        b.tvRamBadge.setTextColor(ContextCompat.getColor(this, colorRes))
        b.tvRamBadge.visibility = View.VISIBLE
    }

    private fun showModelsDialog() {
        val models = store.listModels()
        if (models.isEmpty()) {
            alert(getString(R.string.models_title), getString(R.string.models_empty))
            return
        }
        val favPath = settingsStore.favoriteModel
        val labels = models.map { file ->
            val star = if (file.absolutePath == favPath) "★ " else ""
            val active = if (file.absolutePath == modelPath) "  • Active" else ""
            "$star${file.name} (${fmt(file.length())})$active"
        }.toTypedArray()

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.models_title)
            .setItems(labels) { _, idx ->
                val picked = models[idx]
                modelPath = picked.absolutePath
                updateRamBadge(modelPath)
                reload()
            }
            .setNegativeButton(R.string.diagnostics_close, null)
            .create()

        dialog.setOnShowListener {
            dialog.listView?.setOnItemLongClickListener { _, _, pos, _ ->
                dialog.dismiss()
                showModelActionsDialog(models[pos])
                true
            }
        }
        dialog.show()
    }

    private fun showModelActionsDialog(file: File) {
        val isFav = settingsStore.favoriteModel == file.absolutePath
        val favLabel = if (isFav) "Remove favorite" else getString(R.string.models_set_favorite)
        val actions = arrayOf(favLabel, getString(R.string.models_delete))
        MaterialAlertDialogBuilder(this)
            .setTitle(file.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        settingsStore.favoriteModel = if (isFav) "" else file.absolutePath
                        toast(if (isFav) "Favorite cleared" else "Saved as favorite")
                    }
                    1 -> {
                        val deleted = store.deleteModel(file)
                        if (deleted) {
                            if (modelPath == file.absolutePath) {
                                modelPath = null
                                engine.unload()
                                b.tvModel.setText(R.string.model_card_placeholder)
                                updateRamBadge(null)
                                updateContextMeter()
                            }
                            toast("Deleted ${file.name}")
                        } else {
                            toast("Could not delete ${file.name}")
                        }
                    }
                }
            }
            .setNegativeButton(R.string.diagnostics_close, null)
            .show()
    }

    // ------------------------------------------------------------- chat

    private fun onSend() {
        val text = b.etInput.text.toString().trim()
        if (text.isEmpty()) return
        if (genJob?.isActive == true) {
            toast(getString(R.string.still_answering))
            return
        }

        // Check offline/online skills first so skills like /calc and /info work even without a GGUF loaded.
        val match = skillMediator.match(text)
        val promptSkill = match?.skill as? com.localmind.app.skills.PromptSkill
        if (match != null && promptSkill == null) {
            dismissSlashPopup()
            clearDraft()
            b.etInput.setText("")
            addMessage("user", text)
            history.add(Turn("user", text))
            updateContextMeter()
            lifecycleScope.launch {
                val online = networkMonitor.isOnline()
                val res = skillMediator.execute(match, online)
                val reply = if (res.offlineBlocked) {
                    b.tvOfflineBanner.visibility = View.VISIBLE
                    toast(getString(R.string.skill_requires_internet, match.skill.displayName))
                    "_${res.content}_"
                } else {
                    if (online) b.tvOfflineBanner.visibility = View.GONE
                    res.content
                }
                addMessage("assistant", reply)
                history.add(Turn("assistant", reply))
                updateContextMeter()
                if (autoReadTts && res.ok) ttsEngine.speak(reply)
            }
            return
        }

        if (!engine.isLoaded || loadMutex.isLocked) {
            toast(getString(R.string.model_not_ready))
            return
        }

        val userTurnText = if (promptSkill != null) match.input.ifBlank { text } else text
        val effectiveSystemPrompt = promptSkill?.systemPrompt ?: genSettings.systemPrompt

        dismissSlashPopup()
        clearDraft()
        b.etInput.setText("")
        history.add(Turn("user", userTurnText))
        addMessage("user", text)
        addMessage("assistant", "")
        evalJs("if(window.setThinking)setThinking(true);")
        updateContextMeter()

        val prompt = engine.formatPrompt(history, effectiveSystemPrompt)
        val sb = StringBuilder()
        var tokens = 0
        var firstTokenMs = 0L
        val started = SystemClock.elapsedRealtime()
        b.btnStop.isEnabled = true
        b.btnSend.isEnabled = false

        val useTts = autoReadTts || genSettings.continuousVoice
        val streamNativeTts = useTts && ttsEngine.isNativeVoiceReady
        if (useTts) ttsEngine.stop()
        waitingForTtsRestart = genSettings.continuousVoice

        genJob = lifecycleScope.launch {
            try {
                engine.generate(prompt, maxTokens = genSettings.maxTokens).collect { piece ->
                    if (firstTokenMs == 0L && piece.isNotEmpty()) {
                        firstTokenMs = SystemClock.elapsedRealtime() - started
                        evalJs("if(window.setThinking)setThinking(false);")
                    }
                    sb.append(piece)
                    tokens++
                    streamAssistant(sb.toString())
                    if (streamNativeTts) ttsEngine.pushStreamText(piece)
                    if (tokens % 4 == 0) updateStats(tokens, started, firstTokenMs)
                    if (tokens % 8 == 0) updateContextMeter(sb.length)
                }
                updateStats(tokens, started, firstTokenMs)
                if (sb.isBlank()) {
                    waitingForTtsRestart = false
                    streamAssistant("_(no output, try a shorter question)_")
                } else {
                    val reply = sb.toString()
                    history.add(Turn("assistant", reply))
                    updateContextMeter()
                    if (useTts && !streamNativeTts) ttsEngine.speak(reply)
                }
            } finally {
                if (streamNativeTts) ttsEngine.flushStream()
                evalJs("if(window.setThinking)setThinking(false);")
                // Finalises any equation that was held back mid stream.
                evalJs("if(window.finishLast)finishLast();")
                b.btnStop.isEnabled = false
                b.btnSend.isEnabled = true
                updateWakeLock()
            }
        }
        updateWakeLock()
    }

    private fun startNewChat() {
        waitingForTtsRestart = false
        genJob?.cancel()
        genJob = null
        engine.stop()
        ttsEngine.stop()
        history.clear()
        clearDraft()
        b.etInput.setText("")
        b.tvStats.text = ""
        evalJs("if(window.setThinking)setThinking(false);")
        evalJs("if(window.clearChat)clearChat();")
        updateContextMeter()
        updateWakeLock()
    }

    private fun clearChatWithUndo() {
        if (history.isEmpty()) {
            evalJs("if(window.clearChat)clearChat();")
            return
        }
        val prevHistory = history.toList()
        runCatching {
            b.webChat.evaluateJavascript("if(window.getSnapshotHtml)getSnapshotHtml();else '';") { raw ->
                val snapshotHtml = runCatching {
                    JSONArray("[$raw]").optString(0, "")
                }.getOrDefault("")
                history.clear()
                evalJs("if(window.clearChat)clearChat();")
                updateContextMeter()
                Snackbar.make(b.root, R.string.chat_cleared, UNDO_SNACKBAR_MS)
                    .setAction(R.string.action_undo) {
                        history.clear()
                        history.addAll(prevHistory)
                        if (snapshotHtml.isNotEmpty()) {
                            val quoted = JSONObject.quote(snapshotHtml)
                            evalJs("if(window.restoreSnapshotHtml)restoreSnapshotHtml($quoted);")
                        }
                        updateContextMeter()
                    }
                    .show()
            }
        }
    }

    private fun activeCtxForEstimate(): Int =
        if (engine.activeContext > 0) engine.activeContext else genSettings.contextSize.coerceAtLeast(512)

    private fun estimateHistoryTokens(extraOutputChars: Int = 0): Int {
        val histChars = history.sumOf { it.content.length + 16 }
        val sysChars = genSettings.systemPrompt.length
        val draftChars = b.etInput.text?.length ?: 0
        return (histChars + sysChars + draftChars + extraOutputChars) / 4
    }

    private fun updateContextMeter(extraOutputChars: Int = 0) {
        if (history.isEmpty() && !engine.isLoaded) {
            b.tvContextMeter.visibility = View.GONE
            return
        }
        val maxCtx = activeCtxForEstimate()
        val used = estimateHistoryTokens(extraOutputChars)
        b.tvContextMeter.text = getString(R.string.context_meter_fmt, used, maxCtx)
        val colorRes = when {
            used >= (maxCtx * 90) / 100 -> R.color.error
            used >= (maxCtx * 75) / 100 -> R.color.warning
            else -> R.color.on_surface_variant
        }
        b.tvContextMeter.setTextColor(ContextCompat.getColor(this, colorRes))
        b.tvContextMeter.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------- export & backup

    private fun showExportDialog() {
        if (history.isEmpty()) {
            toast("No chat messages to export yet.")
            return
        }
        val options = arrayOf(getString(R.string.export_markdown), getString(R.string.export_pdf))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.export_title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        skipNextLockOnce = true
                        runCatching { exportMdLauncher.launch("localmind-chat.md") }
                            .onFailure { err -> showErrorDialog(getString(R.string.export_failed), "$err") }
                    }
                    1 -> exportChatPdf()
                }
            }
            .setNegativeButton(R.string.diagnostics_close, null)
            .show()
    }

    private fun exportChatMarkdown(uri: Uri) {
        val snapshot = history.toList()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val md = buildString {
                        append("# LocalMind Chat\n\n")
                        for (turn in snapshot) {
                            val label = when (turn.role) {
                                "user" -> "You"
                                "assistant" -> "Assistant"
                                else -> turn.role.replaceFirstChar { it.uppercase(Locale.US) }
                            }
                            append("## ").append(label).append("\n\n")
                            append(turn.content).append("\n\n")
                        }
                    }
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(md.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Could not open destination file.")
                }
            }
            if (result.isSuccess) {
                toast(getString(R.string.export_success))
            } else {
                showErrorDialog(getString(R.string.export_failed), result.exceptionOrNull()?.message ?: "")
            }
        }
    }

    private fun exportChatPdf() {
        runCatching {
            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val adapter = b.webChat.createPrintDocumentAdapter("LocalMind_Chat")
            pm.print("LocalMind_Chat", adapter, PrintAttributes.Builder().build())
        }.onFailure { err ->
            showErrorDialog(getString(R.string.export_failed), err.message ?: "", "$err")
        }
    }

    private fun launchBackupExport() {
        skipNextLockOnce = true
        runCatching { backupExportLauncher.launch("localmind-backup.json") }
            .onFailure { err -> showErrorDialog(getString(R.string.backup_failed), "$err") }
    }

    private fun launchBackupRestore() {
        skipNextLockOnce = true
        runCatching { backupRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
            .onFailure { err -> showErrorDialog(getString(R.string.restore_failed), "$err") }
    }

    private fun performBackupExport(uri: Uri) {
        val snapshot = history.toList()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = BackupManager.exportJson(
                        this@MainActivity,
                        settingsStore,
                        skillManager.notesDb,
                        snapshot,
                    )
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Could not open backup destination.")
                }
            }
            if (result.isSuccess) {
                toast(getString(R.string.backup_success))
            } else {
                showErrorDialog(getString(R.string.backup_failed), result.exceptionOrNull()?.message ?: "")
            }
        }
    }

    private fun performBackupRestore(uri: Uri) {
        lifecycleScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Could not read backup file.")
                }
            }
            val jsonText = readResult.getOrElse { err ->
                showErrorDialog(getString(R.string.restore_failed), err.message ?: "")
                return@launch
            }
            val (summary, restoredTurns) = withContext(Dispatchers.IO) {
                BackupManager.importJson(jsonText, settingsStore, skillManager.notesDb)
            }
            if (!summary.settingsRestored && summary.notesImported == 0 && summary.chatTurnsImported == 0) {
                showErrorDialog(getString(R.string.restore_failed), "Backup file is empty or unsupported.")
                return@launch
            }
            genSettings = settingsStore.load()
            autoReadTts = settingsStore.ttsAutoRead || genSettings.continuousVoice
            ttsEngine.speed = settingsStore.ttsSpeed
            applyExperiencePrefs()
            engine.applySampling(genSettings)
            toast(getString(R.string.restore_success))

            if (restoredTurns.isNotEmpty()) {
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(R.string.restore_success)
                    .setMessage(
                        "Restored settings and ${summary.notesImported} notes.\n\n" +
                            "Replace current chat with ${restoredTurns.size} backed-up messages?"
                    )
                    .setPositiveButton("Replace chat") { _, _ ->
                        history.clear()
                        history.addAll(restoredTurns)
                        evalJs("if(window.clearChat)clearChat();")
                        for (turn in restoredTurns) {
                            addMessage(turn.role, turn.content)
                        }
                        updateContextMeter()
                    }
                    .setNegativeButton("Keep current", null)
                    .show()
            }
        }
    }

    // ------------------------------------------------------------- voice input

    private fun onMicTap() {
        if (voiceActive) {
            waitingForTtsRestart = false
            runCatching { recognizer?.stopListening() }
            voicePartialShown = false
            setVoiceActive(false)
            return
        }
        // Barge-in: interrupt active TTS before listening.
        ttsEngine.stop()
        if (genSettings.continuousVoice) {
            val btCheck = DeviceCapabilityGuard.checkBatteryAndThermal(this)
            val voiceCheck = DeviceCapabilityGuard.checkContinuousVoice(this, modelPath)
            val warnings = buildString {
                if (!btCheck.capable && btCheck.message.isNotBlank()) append(btCheck.message).append("\n\n")
                if (!voiceCheck.capable && voiceCheck.message.isNotBlank()) append(voiceCheck.message)
            }.trim()
            if (warnings.isNotEmpty()) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(voiceCheck.title.ifBlank { btCheck.title })
                    .setMessage(warnings)
                    .setPositiveButton(R.string.settings_enable_anyway) { _, _ -> requestMicAndStart() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                return
            }
        }
        requestMicAndStart()
    }

    private fun requestMicAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            skipNextLockOnce = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startListening()
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast(getString(R.string.voice_unavailable))
            return
        }
        val rec = runCatching {
            recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        }.getOrElse {
            toast(getString(R.string.voice_unavailable))
            return
        }
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = setVoiceActive(false)
            override fun onError(error: Int) {
                voicePartialShown = false
                setVoiceActive(false)
                toast(getString(R.string.voice_unavailable))
            }
            override fun onResults(results: Bundle?) {
                val wasPartial = voicePartialShown
                voicePartialShown = false
                setVoiceActive(false)
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                if (!text.isNullOrEmpty()) {
                    if (wasPartial) {
                        // The composer already shows the partial text; the
                        // final result replaces it instead of appending.
                        b.etInput.setText(text)
                    } else {
                        val existing = b.etInput.text.toString().trim()
                        b.etInput.setText(if (existing.isEmpty()) text else "$existing $text")
                    }
                    b.etInput.setSelection(b.etInput.text.length)
                    if (genSettings.continuousVoice) {
                        onSend()
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (!text.isNullOrEmpty()) {
                    b.etInput.setText(text)
                    voicePartialShown = true
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        setVoiceActive(true)
        runCatching { rec.startListening(intent) }.onFailure {
            setVoiceActive(false)
            toast(getString(R.string.voice_unavailable))
        }
    }

    private fun setVoiceActive(active: Boolean) {
        voiceActive = active
        b.btnMic.contentDescription = getString(
            if (active) R.string.voice_stop else R.string.action_microphone
        )
        updateWakeLock()
        if (active) toast(getString(R.string.voice_listening))
    }

    // ------------------------------------------------------------- TTS

    private fun onListenClick() {
        if (ttsEngine.isSpeaking) {
            ttsEngine.stop()
            return
        }
        val lastReply = history.lastOrNull { it.role == "assistant" }?.content
        if (lastReply.isNullOrBlank()) {
            toast(getString(R.string.tts_no_reply))
            return
        }
        runCatching { ttsEngine.speak(lastReply) }
            .onFailure { err -> showErrorDialog(getString(R.string.tts_permission), "$err") }
    }

    private fun startListenPulse() {
        if (DeviceCapabilityGuard.isPowerSaveActive(this)) return
        if (listenPulseAnimator?.isRunning == true) return
        listenPulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            b.btnListen,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.72f),
        ).apply {
            duration = 650L
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            start()
        }
    }

    private fun stopListenPulse() {
        listenPulseAnimator?.cancel()
        listenPulseAnimator = null
        b.btnListen.scaleX = 1f
        b.btnListen.scaleY = 1f
        b.btnListen.alpha = 1f
    }

    private fun showTtsSettingsDialog() {
        val db = DialogTtsSettingsBinding.inflate(layoutInflater)
        db.tvTtsBackend.text = ttsEngine.usingBackendLabel
        db.switchAutoRead.isChecked = autoReadTts
        val speedSteps = kotlin.math.round((settingsStore.ttsSpeed - 0.75f) / 0.25f)
        db.sliderSpeed.value = (0.75f + speedSteps * 0.25f).coerceIn(0.75f, 1.5f)
        ttsEngine.speed = db.sliderSpeed.value
        db.tvSpeedValue.text = String.format(Locale.US, "%.2fx", db.sliderSpeed.value)
        db.btnLoadManifest.visibility = if (ttsEngine.isNativeAvailable) View.VISIBLE else View.GONE

        db.switchAutoRead.setOnCheckedChangeListener { _, checked ->
            autoReadTts = checked
            settingsStore.ttsAutoRead = checked
        }
        db.sliderSpeed.addOnChangeListener { _, value, _ ->
            ttsEngine.speed = value
            settingsStore.ttsSpeed = value
            db.tvSpeedValue.text = String.format(Locale.US, "%.2fx", value)
        }

        // Populate voices & moods cleanly for native or system fallback TTS.
        val useNative = ttsEngine.isNativeModelLoaded
        val rawVoices = if (useNative) ttsEngine.listVoices(this) else ttsEngine.listSystemVoices()
        val voiceLabels = listOf(getString(R.string.tts_voice_default)) + rawVoices
        db.spinnerVoice.adapter = ArrayAdapter(this, R.layout.item_spinner, voiceLabels)
            .also { it.setDropDownViewResource(R.layout.item_spinner) }
        val savedVoice = settingsStore.ttsVoiceId
        val voiceIdx = if (savedVoice.isNotEmpty()) rawVoices.indexOf(savedVoice) + 1 else 0
        var voiceInitDone = false
        db.spinnerVoice.setSelection(voiceIdx.coerceAtLeast(0))

        val moods = ttsEngine.listMoods()
        var moodInitDone = false
        if (useNative && moods.isNotEmpty()) {
            db.tvMoodLabel.visibility = View.VISIBLE
            db.spinnerMood.visibility = View.VISIBLE
            val moodLabels = moods.map { it.replaceFirstChar { c -> c.uppercase(Locale.US) } }
            db.spinnerMood.adapter = ArrayAdapter(this, R.layout.item_spinner, moodLabels)
                .also { it.setDropDownViewResource(R.layout.item_spinner) }
            val savedMood = settingsStore.ttsMood
            val moodIdx = moods.indexOfFirst { it.equals(savedMood, ignoreCase = true) }.coerceAtLeast(0)
            db.spinnerMood.setSelection(moodIdx)
            db.spinnerMood.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (!moodInitDone) {
                        moodInitDone = true
                        return
                    }
                    val mood = moods.getOrNull(pos).orEmpty()
                    settingsStore.ttsMood = mood
                    val activeVoice = settingsStore.ttsVoiceId
                    if (activeVoice.isNotEmpty() && ttsEngine.isNativeModelLoaded) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            ttsEngine.loadVoice(activeVoice, mood)
                        }
                    }
                }
                override fun onNothingSelected(p: AdapterView<*>?) = Unit
            }
        } else {
            db.tvMoodLabel.visibility = View.GONE
            db.spinnerMood.visibility = View.GONE
        }

        db.spinnerVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (!voiceInitDone) {
                    voiceInitDone = true
                    return
                }
                val voiceId = if (pos <= 0) "" else rawVoices.getOrNull(pos - 1).orEmpty()
                settingsStore.ttsVoiceId = voiceId
                if (useNative) {
                    if (voiceId.isNotEmpty() && ttsEngine.isNativeModelLoaded) {
                        val mood = settingsStore.ttsMood.ifBlank { null }
                        lifecycleScope.launch(Dispatchers.IO) {
                            ttsEngine.loadVoice(voiceId, mood)
                        }
                    }
                } else {
                    ttsEngine.setSystemVoice(voiceId.ifBlank { null })
                }
            }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tts_settings_title)
            .setView(db.root)
            .setPositiveButton(R.string.diagnostics_close, null)
            .create()

        db.btnLoadManifest.setOnClickListener {
            dialog.dismiss()
            skipNextLockOnce = true
            runCatching { ttsManifestPicker.launch(arrayOf("application/json", "*/*")) }
                .onFailure { err -> showErrorDialog(getString(R.string.tts_load_failed), "$err") }
        }
        dialog.show()
    }

    private fun loadTtsManifest(uri: Uri) {
        lifecycleScope.launch {
            val destResult = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(filesDir, "tts_models").apply { mkdirs() }
                    val target = File(dir, "manifest.json")
                    contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Could not read manifest file.")
                    target
                }
            }
            val dest = destResult.getOrElse { err ->
                showErrorDialog(getString(R.string.tts_load_failed), err.message ?: "")
                return@launch
            }
            val result = withContext(Dispatchers.Default) {
                ttsEngine.loadModel(dest.absolutePath)
            }
            if (result.ok) {
                val savedVoice = settingsStore.ttsVoiceId
                if (savedVoice.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        ttsEngine.loadVoice(savedVoice, settingsStore.ttsMood.ifBlank { null })
                    }
                }
                toast(getString(R.string.tts_loaded_toast, result.sampleRateHz))
            } else {
                showErrorDialog(getString(R.string.tts_load_failed), result.error)
            }
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyRegistered) return
        runCatching {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            ContextCompat.registerReceiver(this, noisyReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            noisyRegistered = true
        }
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyRegistered) return
        runCatching { unregisterReceiver(noisyReceiver) }
        noisyRegistered = false
    }

    private fun updateStats(tokens: Int, startedMs: Long, firstTokenMs: Long = 0L) {
        val secs = (SystemClock.elapsedRealtime() - startedMs) / 1000.0
        val tps = if (secs > 0) tokens / secs else 0.0
        b.tvStats.text = if (firstTokenMs > 0L) {
            String.format(
                Locale.US,
                "%d tokens  \u00b7  %.1f/s  \u00b7  TTFT: %.1fs",
                tokens,
                tps,
                firstTokenMs / 1000.0,
            )
        } else {
            String.format(Locale.US, "%d tokens  \u00b7  %.1f per second", tokens, tps)
        }
    }

    private fun addMessage(role: String, md: String) =
        evalJs("addMessage(${JSONObject.quote(role)}, ${JSONObject.quote(md)});")

    private fun streamAssistant(md: String) =
        evalJs("updateLast(${JSONObject.quote(md)});")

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
        append("TTS: ${ttsEngine.usingBackendLabel}\n")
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
                    evalJs("if(window.selfTest)selfTest();")
                }
                .setNegativeButton(R.string.diagnostics_close, null)
                .show()
            return
        }
        showErrorDialog(getString(R.string.diagnostics_title), diagnostics)
    }

    private fun showErrorDialog(title: String, message: String, detail: String? = null) {
        val safeMsg = message.ifBlank { getString(R.string.error_generic) }
        val copyPayload = if (!detail.isNullOrBlank() && detail != safeMsg) {
            "$safeMsg\n\n$detail"
        } else {
            safeMsg
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(safeMsg)
            .setPositiveButton(R.string.diagnostics_copy) { _, _ ->
                runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("localmind_error", copyPayload))
                }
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
        stopListenPulse()
        dismissSlashPopup()
        draftSaveRunnable?.let { b.etInput.removeCallbacks(it) }
        unregisterNoisyReceiver()
        runCatching { recognizer?.destroy() }
        recognizer = null
        engine.stop()
        ttsEngine.release()
        if (genJob?.isActive != true) engine.unload()
        super.onDestroy()
    }
}
