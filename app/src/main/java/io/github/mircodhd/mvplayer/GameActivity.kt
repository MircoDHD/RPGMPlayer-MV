// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer

import android.content.Context
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.input.InputManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.core.graphics.createBitmap
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import io.github.mircodhd.mvplayer.bridge.PlayerBridge
import io.github.mircodhd.mvplayer.debug.ConsoleLines
import io.github.mircodhd.mvplayer.debug.DebugLog
import io.github.mircodhd.mvplayer.game.GameInfo
import io.github.mircodhd.mvplayer.game.GameInfoCache
import io.github.mircodhd.mvplayer.game.Mods
import io.github.mircodhd.mvplayer.game.GameInspector
import io.github.mircodhd.mvplayer.input.GamepadInput
import io.github.mircodhd.mvplayer.input.InputAction
import io.github.mircodhd.mvplayer.input.InputRouter
import io.github.mircodhd.mvplayer.library.GameLibrary
import io.github.mircodhd.mvplayer.overlay.GamepadLayout
import io.github.mircodhd.mvplayer.overlay.LayoutNames
import io.github.mircodhd.mvplayer.overlay.LayoutRepository
import io.github.mircodhd.mvplayer.overlay.LayoutSaver
import io.github.mircodhd.mvplayer.patch.PatchProfiles
import io.github.mircodhd.mvplayer.hud.DeviceSampler
import io.github.mircodhd.mvplayer.hud.HudDataHub
import io.github.mircodhd.mvplayer.settings.AppLanguage
import io.github.mircodhd.mvplayer.settings.GameSettings
import io.github.mircodhd.mvplayer.settings.GlobalSettings
import io.github.mircodhd.mvplayer.fonts.FontLibrary
import io.github.mircodhd.mvplayer.saves.ResumePoints
import io.github.mircodhd.mvplayer.settings.FontSettings
import io.github.mircodhd.mvplayer.settings.HudSettings
import io.github.mircodhd.mvplayer.settings.PictureSettings
import io.github.mircodhd.mvplayer.settings.Renderer
import io.github.mircodhd.mvplayer.settings.SettingsStore
import io.github.mircodhd.mvplayer.storage.DocumentNode
import io.github.mircodhd.mvplayer.ui.game.EditorRequest
import io.github.mircodhd.mvplayer.ui.game.GameAlert
import io.github.mircodhd.mvplayer.ui.game.GameOverlay
import io.github.mircodhd.mvplayer.ui.game.GameOverlayActions
import io.github.mircodhd.mvplayer.ui.game.GameOverlayState
import io.github.mircodhd.mvplayer.ui.game.TextInputRequest
import io.github.mircodhd.mvplayer.ui.theme.MvPlayerTheme
import io.github.mircodhd.mvplayer.web.GameRequestHandler
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Fullscreen WebView that runs one game, with a Compose overlay for controls and menus. */
class GameActivity : ComponentActivity(), GameOverlayActions, PlayerBridge.Host {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    companion object {
        const val EXTRA_GAME_ID = "game_id"
        /** App save to load instead of showing the title screen. */
        const val EXTRA_LOAD_APP_SAVE = "load_app_save"
        private const val TAG = "Game"
        private const val LIFECYCLE = "Lifecycle"
        private const val STATE_APP_SAVE_USED = "app_save_used"
        /** Longest wait for the page's last app save when the player quits. */
        private const val LEAVE_TIMEOUT_MS = 2000L
        /** Country and carrier code in Configuration.toString(), which no log needs. */
        private val CARRIER = Regex("""\S*mcc\S*mnc ?""")
    }

    private lateinit var container: FrameLayout
    private lateinit var overlayView: ComposeView
    private lateinit var loading: TextView
    private var webView: WebView? = null
    private val consoleLines = ConsoleLines()
    private var requestHandler: GameRequestHandler? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val createdAt = SystemClock.elapsedRealtime()
    private var gameId: String? = null
    /** Start of the current foreground stretch, for the library's play time. */
    private var resumedAt = 0L
    /** Foreground time of this session before the current stretch, for the HUD. */
    private var sessionPlayedMs = 0L
    private var appliedFrameRateCap = -1
    /** Renderer the running page was started with; changing it needs a restart. */
    private var runningRenderer: Renderer? = null
    private var promptedRenderer: Renderer? = null
    private var appliedHudInterval = 0
    private var appliedPicture: PictureSettings? = null
    private var appliedContinueAfterErrors = false
    private var appliedFont: FontSettings? = null
    private var appliedAppSaves = false
    /** The app save from [EXTRA_LOAD_APP_SAVE] was loaded; it must not be loaded a second time. */
    private var appSaveUsed = false
    /** Scanned while the activity was in the background; starts when the player returns. */
    private var pendingGame: GameInfo? = null
    private var leaving = false
    private val appSaves by lazy { gameId?.let { ResumePoints(filesDir, it) } }
    private val deviceSamplerDelegate = lazy { DeviceSampler(this, displayHz = { display?.refreshRate }) }
    private val deviceSampler by deviceSamplerDelegate
    private val hudHub by lazy { HudDataHub(deviceSampler, sessionMs = ::sessionPlayTime) }

    /** Android-side half of the periodic performance line (the game logs its own half). */
    private val deviceLog = object : Runnable {
        override fun run() {
            val seconds = DebugLog.settings.statsIntervalSeconds
            if (seconds <= 0 || isDestroyed) return
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                val d = deviceSampler.sample()
                DebugLog.i("Stats", "Device: battery ${d.batteryPercent ?: "?"} %" +
                    (if (d.charging == true) " charging" else "") +
                    ", ${d.batteryTempC ?: "?"} °C, thermal status ${d.thermalStatus ?: "?"}, " +
                    "headroom ${d.thermalHeadroom?.let { "%.2f".format(java.util.Locale.ROOT, it) } ?: "?"}, " +
                    "app memory ${d.appPssMb ?: "?"} MB, display ${d.displayHz?.let { "%.0f".format(java.util.Locale.ROOT, it) } ?: "?"} Hz")
            }
            container.postDelayed(this, seconds * 1000L)
        }
    }

    private val settingsStore by lazy { SettingsStore.get(this) }
    private val layoutRepository by lazy { LayoutRepository(this) }
    private lateinit var overlayState: GameOverlayState

    private val router = InputRouter(
        mapping = io.github.mircodhd.mvplayer.input.ControllerMapping.DEFAULT,
        onBits = ::sendPad,
        onAppAction = ::onAppAction,
    )
    private val gamepad = GamepadInput { controls -> router.setHardware(controls) }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val inputManager by lazy { getSystemService(InputManager::class.java) }

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            DebugLog.i(LIFECYCLE, "Input device added: ${describeDevice(deviceId)}")
            updateControllerConnected()
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            DebugLog.d(LIFECYCLE, "Input device changed: ${describeDevice(deviceId)}")
            updateControllerConnected()
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            DebugLog.i(LIFECYCLE, "Input device removed: $deviceId")
            gamepad.onDeviceRemoved(deviceId)
            updateControllerConnected()
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            addedDevices.filter { it.isSink }.forEach { DebugLog.i("AudioOut", "Output added: ${describeAudioDevice(it)}") }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            removedDevices.filter { it.isSink }.forEach { DebugLog.i("AudioOut", "Output removed: ${describeAudioDevice(it)}") }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        DebugLog.w("Thermal", "Thermal status changed to ${thermalName(status)}")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.i(LIFECYCLE, "onCreate (recreated=${savedInstanceState != null})")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()

        val entry = intent.getStringExtra(EXTRA_GAME_ID)?.let(GameLibrary.get(this)::find)
        gameId = entry?.id
        overlayState = GameOverlayState(entry?.title.orEmpty())
        // After the process ended in the background, Android passes the original intent again.
        appSaveUsed = savedInstanceState?.getBoolean(STATE_APP_SAVE_USED) == true
        if (appSaveUsed) intent.removeExtra(EXTRA_LOAD_APP_SAVE)

        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        loading = TextView(this).apply {
            setText(R.string.game_loading)
            setTextColor(Color.GRAY)
        }
        container.addView(loading, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        overlayView = ComposeView(this).apply {
            setContent { MvPlayerTheme(appFont = overlayState.global.appFont) { GameOverlay(overlayState, this@GameActivity) } }
        }
        container.addView(overlayView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(container)

        onBackPressedDispatcher.addCallback(this) {
            DebugLog.i(TAG, "Back pressed, opening quick menu")
            overlayState.quickMenu = true
        }
        inputManager.registerInputDeviceListener(deviceListener, null)
        inputManager.inputDeviceIds
            .filter { InputDevice.getDevice(it)?.isVirtual == false }
            .forEach { DebugLog.i(LIFECYCLE, "Input device present: ${describeDevice(it)}") }
        updateControllerConnected()
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null) // reports current outputs too
        powerManager.addThermalStatusListener(thermalListener)
        DebugLog.i("Thermal", "Thermal status ${thermalName(powerManager.currentThermalStatus)}")

        loadSettings()
        overlayState.appSaves = appSaves?.list().orEmpty()
        observeModalState()

        if (entry == null) {
            DebugLog.e(TAG, "Started without a known game")
            finish()
            return
        }
        DebugLog.i(TAG, "Opening game in ${entry.location} (library id $gameId)")
        executor.execute {
            val result = runCatching {
                val enabledMods = gameId?.let { settingsStore.game(it).mods }.orEmpty()
                // The library scans without mods; with mods the game is indexed here.
                if (enabledMods.isEmpty()) {
                    GameInfoCache.get(entry.uri)?.let { (info, age) ->
                        if (GameInspector.isCurrent(info)) {
                            DebugLog.i(TAG, "Using the library's scan of the game (${age / 1000} s old)")
                            return@runCatching info
                        }
                        DebugLog.i(TAG, "The game folder changed since the library's scan; scanning again")
                        GameInfoCache.remove(entry.uri)
                    }
                }
                val dir = DocumentNode.root(this, entry.treeUri) ?: error("No access to ${entry.location}")
                val webRoot = GameInspector.detect(dir).webRoot ?: error("No MV game in ${entry.location}")
                val mods = if (enabledMods.isEmpty()) emptyList() else Mods.select(Mods.find(dir, webRoot), enabledMods)
                if (mods.isNotEmpty()) DebugLog.i(TAG, "Mods on, top first: ${mods.joinToString { it.id }}")
                GameInspector.inspectMv(webRoot, dir.name, mods).also { if (mods.isEmpty()) GameInfoCache.put(entry.uri, it) }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    // A game started in the background would play its music there.
                    onSuccess = { if (resumedAt > 0) startGame(it) else pendingGame = it },
                    onFailure = ::showFatalError,
                )
            }
        }
    }

    // --- Settings -----------------------------------------------------------------------

    private fun loadSettings() {
        overlayState.global = settingsStore.global()
        overlayState.game = gameId?.let(settingsStore::game) ?: GameSettings()
        overlayState.layouts = layoutRepository.all()
        applySettings()
    }

    /** Applies the effective settings to input, overlay and frame rate, also mid-game. */
    private fun applySettings() {
        val effective = settingsStore.effective(gameId)
        router.mapping = effective.mapping
        overlayState.overlay = effective.overlay
        val layout = overlayState.layouts.firstOrNull { it.id == effective.overlay.layoutId }
            ?: layoutRepository.find(effective.overlay.layoutId)
        overlayState.layout = if (effective.overlay.mirror) layout.mirrored() else layout
        if (effective.frameRateCap != appliedFrameRateCap) {
            appliedFrameRateCap = effective.frameRateCap
            applyFrameRateCap(effective.frameRateCap)
            webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.setFrameRateCap&&MvPlayer.setFrameRateCap(${effective.frameRateCap})", null)
        }
        applyHud(overlayState.global.hud)
        applyPicture(effective.picture)
        if (effective.continueAfterErrors != appliedContinueAfterErrors) {
            appliedContinueAfterErrors = effective.continueAfterErrors
            webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.errors&&MvPlayer.errors.setContinue(${effective.continueAfterErrors})", null)
        }
        if (effective.appSaves != appliedAppSaves) {
            appliedAppSaves = effective.appSaves
            webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.appSaves&&MvPlayer.appSaves.setEnabled(${effective.appSaves})", null)
        }
        if (effective.font != appliedFont) {
            appliedFont = effective.font
            webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.fonts&&MvPlayer.fonts.configure(${fontConfig(effective.font) ?: "null"})", null)
        }
        val running = runningRenderer
        if (running != null && effective.renderer != running && effective.renderer != promptedRenderer) {
            promptedRenderer = effective.renderer
            DebugLog.i(TAG, "Renderer changed to ${effective.renderer} while running ${running}; offering a restart")
            overlayState.restartPrompt = true
        }
        DebugLog.d(TAG, "Effective settings: $effective")
    }

    /** What mv/fonts.js gets: null keeps the game font at its size. */
    private fun fontConfig(font: FontSettings): JSONObject? {
        val known = !font.isGameFont && FontLibrary.find(this, font.id) != null
        if (!known && font.scale == 1f) return null
        return JSONObject()
            .put("url", if (known) "/${GameRequestHandler.FONT_PREFIX}${Uri.encode(font.id, "/")}" else JSONObject.NULL)
            .put("scale", PictureSettings.rounded(font.scale))
    }

    /** Sends changed scaling and filter settings to the page, which redraws even while paused. */
    private fun applyPicture(picture: PictureSettings) {
        if (picture == appliedPicture) return
        appliedPicture = picture
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.picture&&MvPlayer.picture.configure(${picture.toJson()})", null)
    }

    /** Starts or stops the stats reporting in the page to match the HUD settings. */
    private fun applyHud(hud: HudSettings) {
        val interval = if (hud.enabled) hud.intervalMs else 0
        if (interval == appliedHudInterval) return
        appliedHudInterval = interval
        if (interval == 0) {
            overlayState.hud = null
            hudHub.reset()
        }
        DebugLog.i("Hud", if (interval > 0) "Performance HUD on, every $interval ms" else "Performance HUD off")
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.perf&&MvPlayer.perf.setReporting($interval)", null)
    }

    override fun onStats(json: String) {
        runOnUiThread {
            if (appliedHudInterval > 0 && !isDestroyed) overlayState.hud = hudHub.onJsStats(json)
        }
    }

    override fun onHudDrawn(nanos: Long) = hudHub.reportDrawNanos(nanos)

    private fun sessionPlayTime(): Long =
        sessionPlayedMs + if (resumedAt > 0) SystemClock.elapsedRealtime() - resumedAt else 0

    override fun onGlobalSettingsChange(settings: GlobalSettings) {
        settingsStore.setGlobal(settings)
        overlayState.global = settings
        applySettings()
    }

    override fun onRestartGame() {
        DebugLog.i(TAG, "Restarting the game to switch the renderer")
        overlayState.restartPrompt = false
        leave(::recreate)
    }

    /**
     * Lets the page store its last app save, then runs [then] (finish or recreate). Without
     * waiting, destroying the WebView can overtake the script that writes the save.
     */
    private fun leave(then: () -> Unit) {
        if (leaving) return
        leaving = true
        val view = webView ?: return then()
        var done = false
        val once = {
            if (!done && !isDestroyed) {
                done = true
                then()
            }
        }
        view.evaluateJavascript("window.MvPlayer&&MvPlayer.onPause&&MvPlayer.onPause()") { once() }
        container.postDelayed({ once() }, LEAVE_TIMEOUT_MS)
    }

    override fun onGameSettingsChange(settings: GameSettings) {
        val id = gameId ?: return
        if (settings == overlayState.game) return
        settingsStore.setGame(id, settings)
        overlayState.game = settings
        applySettings()
    }

    // --- Game -----------------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun startGame(info: GameInfo) {
        val selection = PatchProfiles.select(info)
        val patches = selection.patches
        DebugLog.i(TAG, "Patch profiles: ${selection.profileIds}" +
            (if (selection.userPatches.isEmpty()) "" else ", game patches: ${selection.userPatches.joinToString { "${it.file} (${it.position.id})" }}") +
            if (selection.modScripts.isEmpty()) "" else ", mod scripts: ${selection.modScripts.joinToString { "${it.path} (${it.position.id})" }}")
        val debugSettings = DebugLog.settings
        val effective = settingsStore.effective(gameId)
        overlayState.activeMods = info.mods
        runningRenderer = effective.renderer
        promptedRenderer = effective.renderer
        appliedPicture = effective.picture
        appliedContinueAfterErrors = effective.continueAfterErrors
        appliedFont = effective.font
        appliedAppSaves = effective.appSaves
        // Load the chosen app save only once; a restart for a renderer change shows the title.
        val loadOnStart = intent.getStringExtra(EXTRA_LOAD_APP_SAVE)?.also { intent.removeExtra(EXTRA_LOAD_APP_SAVE) }
        if (loadOnStart != null) {
            appSaveUsed = true
            DebugLog.i(TAG, "Loading app save $loadOnStart instead of the title")
        }
        appliedHudInterval = if (effective.hud.enabled) effective.hud.intervalMs else 0
        val config = JSONObject()
            .put("title", info.title)
            .put("engineVersion", info.engineVersion ?: JSONObject.NULL)
            .put("audioExt", info.audioExt)
            .put("videoExt", info.videoExt)
            .put("profiles", JSONArray(selection.profileIds))
            .put("afterPlugins", JSONArray(patches.afterPlugins))
            .put("frameRateCap", appliedFrameRateCap.coerceAtLeast(0))
            .put("renderer", effective.renderer.id)
            .put("picture", effective.picture.toJson())
            .put("continueAfterErrors", effective.continueAfterErrors)
            .put("font", fontConfig(effective.font) ?: JSONObject.NULL)
            .put("appSaves", JSONObject()
                .put("enabled", effective.appSaves && appSaves != null)
                .put("intervalMinutes", ResumePoints.INTERVAL_MINUTES)
                .put("mods", JSONArray(info.mods))
                .put("loadOnStart", loadOnStart ?: JSONObject.NULL))
            .put("hud", JSONObject().put("intervalMs", appliedHudInterval))
            .put("debug", JSONObject()
                .put("verbose", debugSettings.verbose)
                .put("statsIntervalSeconds", debugSettings.statsIntervalSeconds))
        val handler = GameRequestHandler(assets, info, patches, config.toString()) { FontLibrary.open(this, it) }
        requestHandler = handler
        val bridge = PlayerBridge(info.webRoot, this, appSaves)

        WebView.setWebContentsDebuggingEnabled(debugSettings.remoteDebugging)
        val view = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
                safeBrowsingEnabled = false
            }
            addJavascriptInterface(bridge, PlayerBridge.JS_NAME)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    handler.handle(request)

                // Games must not navigate the WebView away from themselves.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val block = request.url.host != GameRequestHandler.HOST
                    if (block) DebugLog.w(TAG, "Blocked navigation to ${request.url}")
                    return block
                }

                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    DebugLog.i(TAG, "Page started: $url")
                }

                override fun onPageFinished(view: WebView, url: String) {
                    DebugLog.i(TAG, "Page finished: $url, ${SystemClock.elapsedRealtime() - createdAt} ms after onCreate")
                    container.removeView(loading)
                    overlayState.gameReady = true
                    // A menu opened while the game was loading found no page to pause.
                    if (overlayState.isModal) view.evaluateJavascript("window.MvPlayer&&MvPlayer.pause&&MvPlayer.pause('menu')", null)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    DebugLog.w(TAG, "WebView error ${error.errorCode} '${error.description}' for ${request.url} " +
                        "(main frame=${request.isForMainFrame})")
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    DebugLog.e(TAG, "WebView renderer gone (crash=${detail.didCrash()}, " +
                        "priority at exit=${detail.rendererPriorityAtExit()})")
                    DebugLog.flush()
                    container.removeView(view)
                    view.destroy()
                    webView = null
                    finish()
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    val level = when (message.messageLevel()) {
                        ConsoleMessage.MessageLevel.ERROR -> DebugLog.Level.ERROR
                        ConsoleMessage.MessageLevel.WARNING -> DebugLog.Level.WARN
                        ConsoleMessage.MessageLevel.DEBUG, ConsoleMessage.MessageLevel.TIP -> DebugLog.Level.DEBUG
                        else -> DebugLog.Level.INFO
                    }
                    val source = message.sourceId().substringAfter(GameRequestHandler.HOST)
                    DebugLog.log(level, "Console", "${consoleLines.shorten(message.message())} ($source:${message.lineNumber()})")
                    return true
                }

                // Shown as the app's own dialog instead of WebView's "The page at … says".
                override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
                    DebugLog.i(TAG, "Game alert: $message")
                    overlayState.alert = GameAlert(message) { result.confirm() }
                    return true
                }
            }
        }
        container.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        view.requestFocus()
        webView = view
        // pauseTimers() is process-wide and may still be in effect from a previous game in
        // this process; onResume ran before this view existed, so resume here.
        if (resumedAt > 0) view.resumeTimers()
        logMediaVolume()
        view.loadUrl(GameRequestHandler.START_URL)
        DebugLog.settings.statsIntervalSeconds.takeIf { it > 0 }?.let { container.postDelayed(deviceLog, it * 1000L) }
    }

    // --- Input ------------------------------------------------------------------------------

    private fun sendPad(bits: Int) {
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.setPad($bits)", null)
    }

    private fun onAppAction(action: InputAction) {
        if (overlayState.isModal) return
        when (action) {
            InputAction.QUICK_MENU -> {
                DebugLog.i(TAG, "Quick menu opened by controller")
                overlayState.quickMenu = true
            }
            InputAction.TOGGLE_HUD -> {
                val global = overlayState.global
                onGlobalSettingsChange(global.copy(hud = global.hud.copy(enabled = !global.hud.enabled)))
            }
            else -> Unit
        }
    }

    override fun onGamepadActions(actions: Set<InputAction>) = router.setOverlay(actions)

    private fun updateControllerConnected() {
        val connected = inputManager.inputDeviceIds.any { GamepadInput.isController(InputDevice.getDevice(it)) }
        if (overlayState.controllerConnected != connected) DebugLog.i(TAG, "Controller connected: $connected")
        overlayState.controllerConnected = connected
    }

    // Lint flags androidx's restricted override of this framework method; overriding it is fine.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // While a menu covers the game, Compose handles the keys (focus navigation, back).
        if (!overlayState.isModal && gamepad.handleKeyEvent(event)) return true
        if (event.repeatCount == 0 && DebugLog.verbose) {
            DebugLog.v("Input", "Key ${KeyEvent.keyCodeToString(event.keyCode)} " +
                "${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"} from ${inputName(event.device)} " +
                "sources=0x${event.source.toString(16)} (passed on)")
        }
        if (event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            container.post { logMediaVolume() }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        (!overlayState.isModal && gamepad.handleMotionEvent(event)) || super.dispatchGenericMotionEvent(event)

    /** Pauses the game while a menu covers it and releases all held input. */
    private fun observeModalState() {
        lifecycleScope.launch {
            // drop(1): the first value is the initial state, not a change.
            snapshotFlow { overlayState.isModal }.drop(1).collect { modal ->
                DebugLog.i(TAG, if (modal) "Menu open, game paused" else "Menu closed, game resumed")
                gamepad.reset()
                router.reset()
                val call = if (modal) "pause" else "resume"
                webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.$call&&MvPlayer.$call('menu')", null)
                if (!modal) {
                    hideSystemBars()
                    webView?.requestFocus()
                }
            }
        }
        lifecycleScope.launch {
            // Menus have a window of their own; the picture panel and the layout editor share
            // the game's, where the WebView would keep the focus and swallow the d-pad.
            snapshotFlow { overlayState.pictureOpen || overlayState.editor != null }.drop(1).collect { open ->
                if (open) overlayView.requestFocus()
            }
        }
    }

    // --- Overlay callbacks ----------------------------------------------------------------

    override fun requestTextInput(current: String, maxLength: Int) {
        runOnUiThread { overlayState.textInput = TextInputRequest(current, maxLength) }
    }

    override fun onGameError(json: String) {
        val error = runCatching { JSONObject(json) }.getOrNull() ?: return
        val message = error.optString("name", "Error") + ": " + error.optString("message")
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (error.optBoolean("stopped")) {
                overlayState.gameError = message
            } else {
                Toast.makeText(this, getString(R.string.error_skipped, message.take(120)), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onAppSaveCreated() {
        // Read here, on the bridge's thread: the game keeps running while the save is made.
        val points = appSaves?.list().orEmpty()
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            overlayState.appSaves = points
            Toast.makeText(this, R.string.app_saves_created, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onOpenAppSaves() {
        overlayState.appSaves = appSaves?.list().orEmpty()
        overlayState.appSavesOpen = true
    }

    override fun appSaveThumbnail(id: String): File = appSaves?.thumbnail(id) ?: File(filesDir, "none")

    override fun onAppSaveLoad(id: String) {
        DebugLog.i(TAG, "Loading app save $id")
        overlayState.appSavesOpen = false
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.appSaves&&MvPlayer.appSaves.load(${JSONObject.quote(id)})", null)
    }

    override fun onAppSaveKeep(id: String, kept: Boolean) {
        appSaves?.setKept(id, kept)
        overlayState.appSaves = appSaves?.list().orEmpty()
    }

    override fun onAppSaveDelete(id: String) {
        appSaves?.delete(id)
        overlayState.appSaves = appSaves?.list().orEmpty()
    }

    override fun onErrorContinue(always: Boolean) {
        DebugLog.i(TAG, "Continuing after a game error" + if (always) ", and from now on for this game" else "")
        overlayState.gameError = null
        if (always) onGameSettingsChange(overlayState.game.copy(continueAfterErrors = true))
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.errors&&MvPlayer.errors.resume()", null)
    }

    override fun onTextResult(text: String?) {
        DebugLog.i("TextInput", if (text == null) "Text input cancelled" else "Text input: ${text.length} characters")
        val argument = text?.let { JSONObject.quote(it) } ?: "null"
        webView?.evaluateJavascript("window.MvPlayer&&MvPlayer.onTextInput&&MvPlayer.onTextInput($argument)", null)
        hideSystemBars()
    }

    override fun exitGame() {
        runOnUiThread { leave(::finish) }
    }

    override fun onQuit() {
        DebugLog.i(TAG, "Quit confirmed")
        leave(::finish)
    }

    override fun onCustomizeLayout(layout: GamepadLayout) {
        // Edit what the player sees: mirrored if left-handed mode is on (saved as shown).
        val mirror = overlayState.overlay.mirror
        val preset = layoutRepository.presets().firstOrNull { it.id == (layout.basedOn ?: layout.id) } ?: layout
        val shown = if (mirror) layout.mirrored() else layout
        val original = if (mirror) preset.mirrored() else preset
        val state = overlayState
        state.quickMenu = false
        state.hideControls = true
        // Two frames later the menu and controls are gone; take the screenshot then.
        container.postOnAnimation {
            container.postOnAnimation {
                captureWindow { bitmap ->
                    state.hideControls = false
                    state.editor = EditorRequest(shown, original, bitmap?.asImageBitmap())
                }
            }
        }
    }

    override fun onEditorSave(layout: GamepadLayout, forGame: Boolean, asCopy: Boolean) {
        val base = layoutRepository.all().firstOrNull { it.id == layout.id } ?: layout
        val id = gameId
        val global = settingsStore.global()
        val ownCopy = asCopy || forGame && id != null &&
            LayoutSaver.sharedWithOthers(layout, global, settingsStore.others(id, GameLibrary.get(this).all().map { it.id }))
        val saved = layoutRepository.saveCustom(layout, LayoutNames.customName(this, base), ownCopy)
        if (forGame && id != null) {
            settingsStore.setGame(id, LayoutSaver.forGame(settingsStore.game(id), global, saved.id))
        } else {
            settingsStore.setGlobal(LayoutSaver.forAll(global, saved.id))
            if (id != null) settingsStore.setGame(id, LayoutSaver.followAll(settingsStore.game(id)))
        }
        loadSettings()
    }

    private fun captureWindow(onResult: (Bitmap?) -> Unit) {
        // Two frames have passed since the request; the game may have been closed meanwhile.
        if (isFinishing || isDestroyed) return onResult(null)
        val decor = window.decorView
        if (decor.width <= 0 || decor.height <= 0) return onResult(null)
        val bitmap = createBitmap(decor.width, decor.height)
        try {
            PixelCopy.request(window, bitmap, { result ->
                if (result != PixelCopy.SUCCESS) DebugLog.w(TAG, "Screenshot for the layout editor failed ($result)")
                onResult(if (result == PixelCopy.SUCCESS) bitmap else null)
            }, Handler(Looper.getMainLooper()))
        } catch (e: IllegalArgumentException) {
            // The window has no surface when the app was left during those two frames.
            DebugLog.w(TAG, "No screenshot for the layout editor", e)
            onResult(null)
        }
    }

    // --- Lifecycle --------------------------------------------------------------------------

    override fun onPause() {
        super.onPause()
        DebugLog.i(LIFECYCLE, "onPause")
        recordPlayTime()
        requestHandler?.let { DebugLog.i("Request", "Totals: ${it.stats()}") }
        gamepad.reset()
        router.reset()
        webView?.run {
            evaluateJavascript("window.MvPlayer&&MvPlayer.onPause()", null)
            onPause()
            pauseTimers()
        }
        DebugLog.flush()
    }

    override fun onResume() {
        super.onResume()
        DebugLog.i(LIFECYCLE, "onResume")
        resumedAt = SystemClock.elapsedRealtime()
        hideSystemBars()
        // Settings may have changed in the library while the game was in the background.
        if (::overlayState.isInitialized) loadSettings()
        webView?.run {
            resumeTimers()
            onResume()
            evaluateJavascript("window.MvPlayer&&MvPlayer.onResume()", null)
        }
        if (webView != null) logMediaVolume()
        pendingGame?.let {
            pendingGame = null
            startGame(it)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_APP_SAVE_USED, appSaveUsed)
    }

    override fun onStart() {
        super.onStart()
        DebugLog.i(LIFECYCLE, "onStart")
    }

    override fun onStop() {
        DebugLog.i(LIFECYCLE, "onStop")
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        DebugLog.i(LIFECYCLE, "onConfigurationChanged: ${newConfig.toString().replace(CARRIER, "")}")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        DebugLog.i(LIFECYCLE, "Window focus $hasFocus")
        if (hasFocus) {
            hideSystemBars()
        } else {
            gamepad.reset()
            router.reset()
        }
    }

    override fun onDestroy() {
        DebugLog.i(LIFECYCLE, "onDestroy (finishing=$isFinishing)")
        inputManager.unregisterInputDeviceListener(deviceListener)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        powerManager.removeThermalStatusListener(thermalListener)
        executor.shutdownNow()
        container.removeCallbacks(deviceLog)
        if (deviceSamplerDelegate.isInitialized()) deviceSampler.close()
        webView?.run {
            // Undo the process-wide pauseTimers() from onPause, or the next game started in
            // this process hangs while loading.
            resumeTimers()
            container.removeView(this)
            destroy()
        }
        webView = null
        DebugLog.flush()
        super.onDestroy()
    }

    private fun showFatalError(error: Throwable) {
        DebugLog.e(TAG, "Could not start game", error)
        AlertDialog.Builder(this)
            .setMessage(error.message ?: error.toString())
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    /**
     * Asks Android to drive the display at the cap (e.g. 60 instead of 120 Hz), or lifts the
     * preference for 0. This saves power in the panel too; framerate.js covers displays
     * that ignore the request.
     */
    private fun applyFrameRateCap(cap: Int) {
        window.attributes = window.attributes.apply { preferredRefreshRate = cap.coerceAtLeast(0).toFloat() }
        container.postDelayed({
            DebugLog.i("Frames", "Requested ${if (cap > 0) "$cap Hz" else "no limit"}, " +
                "display runs at ${"%.1f".format(display?.refreshRate ?: 0f)} Hz")
        }, 1000)
    }

    private fun recordPlayTime() {
        val id = gameId ?: return
        if (resumedAt == 0L) return
        val played = SystemClock.elapsedRealtime() - resumedAt
        resumedAt = 0L
        sessionPlayedMs += played
        GameLibrary.get(this).recordPlay(id, played)
        DebugLog.d(TAG, "Recorded ${played / 1000} s of play time")
    }

    private fun logMediaVolume() {
        val volume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        DebugLog.i("AudioOut", "Media volume $volume/$max, mode ${audioManager.mode}, " +
            "music active=${audioManager.isMusicActive}")
    }

    private fun describeDevice(deviceId: Int): String {
        val device = InputDevice.getDevice(deviceId) ?: return "$deviceId (gone)"
        return "$deviceId ${inputName(device)} vendor=0x${device.vendorId.toString(16)} " +
            "product=0x${device.productId.toString(16)} sources=0x${device.sources.toString(16)} " +
            "external=${device.isExternal}"
    }

    /** Bluetooth headphones are input devices too (media keys), with the name their owner gave them. */
    private fun inputName(device: InputDevice?): String =
        if (device == null || !device.isExternal || GamepadInput.isController(device)) "'${device?.name}'" else "(name not logged)"

    private fun describeAudioDevice(device: AudioDeviceInfo): String {
        val type = when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired headphones"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth A2DP"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth SCO"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE speaker"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB device"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote submix"
            else -> "type ${device.type}"
        }
        // Owners often give Bluetooth devices a personal name, and logs are shared in bug reports.
        val name = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> "(name not logged)"
            else -> "'${device.productName}'"
        }
        return "$type $name (id ${device.id})"
    }

    private fun thermalName(status: Int) = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
        else -> status.toString()
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
