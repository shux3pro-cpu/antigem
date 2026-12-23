package ai.antigem

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import ai.antigem.ui.navigation.*
import ai.antigem.ui.onboarding.AlphaPreviewScreen
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.data.local.TermuxSystemUpdate
import ai.antigem.ui.settings.terminal.LocalUpdateView
import ai.antigem.ui.settings.terminal.UpdateView
import ai.antigem.ui.settings.terminal.TermuxUpdatePrompt
import ai.antigem.ui.settings.terminal.dueTermuxUpdatePeriod
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.animation.togetherWith
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import ai.antigem.theme.AppColors
import ai.antigem.theme.LocalBaseScheme
import ai.antigem.theme.LocalChatScheme
import ai.antigem.theme.ThemeTerminal
import ai.antigem.data.teams.TeamCore
import ai.antigem.ui.teams.usesChatSurface
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.chat.ChatScreen
import ai.antigem.ui.browser.BrowserScreen
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.data.service.BackgroundRecovery
import ai.antigem.ui.ide.IdeScreen
import ai.antigem.ui.components.pageSnapshotSource
import ai.antigem.ui.components.LocalBottomBar
import ai.antigem.ui.components.LocalChatPinActions
import ai.antigem.ui.components.rememberChatPinActions
import ai.antigem.ui.components.EmbeddedNavigation
import ai.antigem.ui.components.LocalEmbeddedNavigation
import ai.antigem.ui.components.LocalBottomSpace
import ai.antigem.ui.components.BottomNavigationBar
import ai.antigem.ui.components.rememberBottomBar
import ai.antigem.ui.components.overviewPage
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import ai.antigem.ui.components.hiddenWhileOffscreen
import ai.antigem.i18n.L

class MainActivity : ComponentActivity() {

    companion object {
        private var instanceRef: java.lang.ref.WeakReference<MainActivity>? = null

        val currentInstance: MainActivity?
            get() = instanceRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun showToast(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message)
        }
    }

    private val chatViewModel: ChatViewModel by lazy { ChatViewModelHolder.get(application) }

    /** A two-finger tap anywhere opens/closes the page overview (only while the overview is in use, see setContent). */
    private val twoFingerTaps = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    @Volatile private var twoFingerTapEnabled = false
    private val twoFingerTapDetector by lazy {
        ai.antigem.ui.components.TwoFingerTapDetector(android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat())
    }

    // The first finger of a two-finger tap was lifted: the page got a cancel, the rest of this touch is kept from it
    private var twoFingerTapSwallowing = false

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) twoFingerTapSwallowing = false
        val tap = twoFingerTapDetector.onTouch(ev)
        if (twoFingerTapSwallowing) {
            if (tap) twoFingerTaps.tryEmit(Unit)
            val action = ev.actionMasked
            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                twoFingerTapSwallowing = false
            }
            return true
        }
        // The first lift of a two-finger tap: the page gets a cancel instead, before any lift reaches it. Each finger
        // can be on a different button or card, and the one under the first lifted finger would take it as its tap.
        // Off in Settings; TalkBack owns multi-finger gestures (both checked only here, not on every touch).
        if (ev.actionMasked == android.view.MotionEvent.ACTION_POINTER_UP && twoFingerTapDetector.isTapCandidate(ev) &&
            twoFingerTapEnabled && chatViewModel.authPreferences.getPageOverviewTwoFingerTapSync() &&
            (getSystemService(ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager)
                ?.isTouchExplorationEnabled != true
        ) {
            val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            twoFingerTapSwallowing = true
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** The app text size this activity started with (Settings → Appearance → App text size), and the saved one then. */
    private var appFontScale = 1f
    private var appFontScaleSaved = 1f

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        appFontScaleSaved = ai.antigem.theme.AppFontScale.read(newBase)
        appFontScale = ai.antigem.theme.AppFontScale.applyTo(this, newBase)
    }

    private var mainReady by mutableStateOf(false)

    /** Avoid creating the chat model, services and intent handlers until the preview is accepted. */
    private fun prepareMain(savedInstanceState: Bundle?) {
        BackgroundRecovery.onUserOpened(this)
        instanceRef = java.lang.ref.WeakReference(this)
        ai.antigem.data.jarvis.JarvisPreferences.init(this)
        // new user (the first-launch setup shows) or not: read before the first frame
        ai.antigem.ui.onboarding.FirstSetup.init(this)
        ai.antigem.data.context.GlobalContext.init(this)
        ai.antigem.data.memory.AgentMemory.init(this)
        ai.antigem.data.egm.EgmManager.init(this)
        ai.antigem.data.remote.inspector.NetworkInspectorManager.isEnabled =
            chatViewModel.authPreferences.getNetworkInspectorEnabledSync()
        ai.antigem.data.remote.inspector.NetworkInspectorManager.isFloatingBubbleEnabled =
            chatViewModel.authPreferences.getFloatingNetworkInspectorEnabledSync()

        try {
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        } catch (_: Exception) {
        }
        // web data in a spare folder because an old AntiGem process is stuck closing: says so once
        ai.antigem.ui.browser.WebViewDataDir.noticeIfSpare(this)

        ai.antigem.data.service.AntiGemService.startForChatScreen(this)
        ai.antigem.data.daemon.IdeDaemonManager.init(this)
        ai.antigem.ui.browser.BrowserSessionManager.instance.init(this)
        ai.antigem.data.local.LocalTerminalBridge.instance.init(this)
        ai.antigem.data.notes.NotesRepository.init(this)
        ai.antigem.data.files.ExplorerPrefs.init(this)
        // temporary video / attachment / share copies left from earlier runs
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { ai.antigem.data.files.CacheJanitor.trimAll(applicationContext, force = true) }
        resetTerminalLauncherOnce()
        ai.antigem.data.preferences.TerminalLauncherManager.restoreTerminalActivity(this)
        // the Network Interceptor's on/off switch (its page, MCP presets and switcher item follow it)
        ai.antigem.data.netcap.NetcapFeature.init(this)
        ai.antigem.data.remote.AndroidLocalBridgeServer.instance.start(this)
        ai.antigem.data.jarvis.JarvisController.attach(application, chatViewModel)
        ai.antigem.data.teams.TeamCore.attach(application, chatViewModel)
        // Jarvis over other apps (Settings → Jarvis → Screen & look → Float over other apps)
        ai.antigem.ui.jarvis.JarvisFloating.attach(this)
        // the pet over other apps (Settings → Pets → Outside AntiGem)
        ai.antigem.ui.components.pet.PetFloating.attach(this, chatViewModel)
        ai.antigem.data.agent.ChatCompletionMonitor.start(application, chatViewModel)
        // notifications and the in-app banner when a chat needs you or finishes (Settings → Agents)
        ai.antigem.data.attention.AgentNotifier.start(application, chatViewModel)
        ai.antigem.data.memory.MemorySync.start(chatViewModel)
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        // the capture notification's tap: the Network page (also on a cold start, through the first page shown)
        if (ai.antigem.ui.netcap.NetFloating.handleIntent(intent)) chatViewModel.requestViewMode("NETWORK")
        if (ai.antigem.data.media.YouTubeMediaSessionManager.handleNotificationIntent(intent)) chatViewModel.requestViewMode("BROWSER")
        // Home-screen shortcuts and widgets: the chat / page / script they asked for (not again when recreated); the
        // chat list they show is kept up to date from here on
        if (savedInstanceState == null) ai.antigem.data.homescreen.HomeRouter.handle(this, chatViewModel, intent)
        ai.antigem.data.homescreen.HomeSnapshot.start(application, chatViewModel)
        // links are signed one by one now: shortcuts and widgets made before get their signature once
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) { ai.antigem.data.homescreen.HomeLinks.resignOnce(applicationContext) }
        ai.antigem.ui.homescreen.HomeWidgets.publishPreviews(this)
        ai.antigem.ui.homescreen.HomeWidgets.redrawOncePerVersion(this)
        // Voice call tile / shortcut: the floating call window stays away while this screen is up; the long-press menu
        // of the app icon gets "Voice call"
        lifecycle.addObserver(androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> {
                    ai.antigem.data.voice.VoiceCallLauncher.setAppVisible(true)
                    ai.antigem.data.attention.AttentionHub.setAppVisible(true)
                }
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    ai.antigem.data.voice.VoiceCallLauncher.setAppVisible(false)
                    ai.antigem.data.attention.AttentionHub.setAppVisible(false)
                }
                else -> Unit
            }
        })
        ai.antigem.data.voice.AgyVoicePreferences.init(this)
        ai.antigem.data.voice.VoiceCallLauncher.publishShortcut(this)
        ai.antigem.ui.voice.AgyVoiceBubble.attach(this)

        // Back that no screen handles (the chat root) puts the app in the background instead of closing it, on every
        // Android version. Registered before the main screens compose so their own BackHandlers run first.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        // Android 7-8 focus the first focusable view on their own (when the window opens and every time focus is
        // cleared). Inside Compose that is the first text field on screen, e.g. the Browser's address bar, whose search
        // panel and keyboard then open by themselves and come back after every Back. The plain content frame takes that
        // focus instead, so nothing is focused until the user taps, as on Android 9+.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) {
            findViewById<android.view.View>(android.R.id.content).isFocusableInTouchMode = true
        }

        mainReady = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as AntiGemApplication
        if (!app.waitingForAlpha) prepareMain(savedInstanceState)

        setContent {
            if (!mainReady) {
                GeminiTheme {
                    AlphaPreviewScreen(onConfirmed = {
                        if (!mainReady) {
                            app.acceptAlpha()
                            prepareMain(null)
                        }
                    })
                }
                return@setContent
            }
            val initialThemeMode = remember { chatViewModel.authPreferences.getThemeModeSync() }
            val themeMode by chatViewModel.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = ai.antigem.theme.isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }
            // the startup splash follows the app's own light / dark mode
            LaunchedEffect(themeMode) { ai.antigem.theme.ThemeManager.syncSystemNightMode(themeMode) }

            val requestedMode by chatViewModel.requestedViewMode.collectAsState()
            val initialViewMode = remember {
                when (chatViewModel.requestedViewMode.value) {
                    "IDE" -> AppViewMode.IDE
                    "TERMINAL" -> AppViewMode.TERMINAL
                    "BROWSER" -> AppViewMode.BROWSER
                    "NOTES" -> AppViewMode.NOTES
                    "FILES" -> AppViewMode.FILES
                    "RUN" -> AppViewMode.RUN
                    "TEAMS" -> AppViewMode.TEAMS
                    "NETWORK" -> if (ai.antigem.data.netcap.NetcapFeature.isActive(this@MainActivity)) AppViewMode.NETWORK else AppViewMode.CHAT
                    else -> AppViewMode.CHAT
                }
            }
            // The page overview: a card per page, opened from the switcher's pill or the overview pill
            var showPageOverview by remember { mutableStateOf(false) }
            var allPages by remember { mutableStateOf(false) }
            val history = rememberWindowHistory(initialViewMode)
            val nav = rememberWindowNavigation(history, chatViewModel, onRoot = { moveTaskToBack(true) }) { left ->
                if (!showPageOverview && chatViewModel.authPreferences.isPageOverviewInUseSync()) {
                    ai.antigem.ui.components.PageSnapshots.capture(this@MainActivity, left)
                }
            }
            val currentViewMode = history.pane
            val visitId = nav.visitId
            val visibleMode = history.activeMode.takeUnless { showPageOverview }
            LaunchedEffect(visitId) {
                showPageOverview = false
                ai.antigem.crash.CrashBreadcrumbs.add("page " + (history.activeMode?.name ?: "SETTINGS"))
            }
            val chatLink by chatViewModel.requestedMainChat.collectAsState()
            LaunchedEffect(chatLink) {
                val target = chatLink ?: return@LaunchedEffect
                if (chatViewModel.requestedMainChat.compareAndSet(target, null)) nav.openChatLink(target)
            }
            LaunchedEffect(requestedMode) {
                val requested = requestedMode ?: return@LaunchedEffect
                val mode = AppViewMode.entries.find { it.name == requested }
                if (mode != null && (mode != AppViewMode.NETWORK || ai.antigem.data.netcap.NetcapFeature.isActive(this@MainActivity))) {
                    nav.open(mode)
                }
                chatViewModel.requestedViewMode.compareAndSet(requested, null)
            }

            val floatingSwitcherOrientation by chatViewModel.floatingSwitcherOrientation.collectAsState()
            val savedSwitcherItems by chatViewModel.floatingSwitcherItems.collectAsState()
            // the Network page shows in the switcher and the page overview only while the Network Interceptor is on
            // (Settings → Network Interceptor) and its engine is on the phone
            val networkActive by ai.antigem.data.netcap.NetcapFeature.active.collectAsState()
            val floatingSwitcherItems = remember(savedSwitcherItems, networkActive) {
                if (networkActive) savedSwitcherItems else savedSwitcherItems.filter { it != "network" }
            }
            LaunchedEffect(networkActive) {
                // just turned on (and downloaded): the page joins the switcher once (the user can take it out again)
                if (networkActive && ai.antigem.data.netcap.NetcapFeature.takeAddToSwitcher(this@MainActivity)) {
                    val cur = chatViewModel.authPreferences.getFloatingSwitcherItemsSync()
                    if ("network" !in cur) chatViewModel.setFloatingSwitcherItems(cur + "network")
                }
            }
            val floatingSwitcherAutoCollapseSec by chatViewModel.floatingSwitcherAutoCollapseSec.collectAsState()
            val floatingSwitcherPosX by chatViewModel.floatingSwitcherPosX.collectAsState()
            val floatingSwitcherPosY by chatViewModel.floatingSwitcherPosY.collectAsState()
            val floatingSwitcherHandleIcon by chatViewModel.floatingSwitcherHandleIcon.collectAsState()
            val switcherPrefs = chatViewModel.authPreferences
            // The page overview opens from a tap on the switcher's pill ("SWITCHER"), from its own pill ("OWN_PILL"), or is off
            val pageOverviewMode by switcherPrefs.pageOverviewMode
                .collectAsState(initial = switcherPrefs.getPageOverviewModeSync())
            val pageOverviewKeepScroll by switcherPrefs.pageOverviewKeepScroll
                .collectAsState(initial = switcherPrefs.getPageOverviewKeepScrollSync())
            // off: the pills only keep above the keyboard, not above the chat's input box (Settings → Appearance)
            val switcherKeepAboveInput by switcherPrefs.floatingSwitcherKeepAboveInput
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherKeepAboveInputSync())
            // locked: dragging either pill moves nothing (the open switcher's lock button, long-press or Settings)
            val switcherLocked by switcherPrefs.floatingSwitcherLocked
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherLockedSync())
            val switcherStyle by switcherPrefs.floatingSwitcherStyle
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherStyleSync())
            val switcherEdgeHandle = switcherStyle.equals("RIGHT_EDGE", ignoreCase = true)
            val switcherAppearance by switcherPrefs.switcherAppearance
                .collectAsState(initial = remember(switcherPrefs) { switcherPrefs.getSwitcherAppearanceSync() })
            val switcherShowLockButton by switcherPrefs.floatingSwitcherShowLockButton
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherShowLockButtonSync())
            val switcherLongPressLock by switcherPrefs.floatingSwitcherLongPressLock
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherLongPressLockSync())
            val switcherLongPressLockMs by switcherPrefs.floatingSwitcherLongPressLockMs
                .collectAsState(initial = switcherPrefs.getFloatingSwitcherLongPressLockMsSync())
            val pillMode = ai.antigem.data.preferences.PillMode.from(pageOverviewMode)
            val switcherTapOpensOverview = !pillMode.hasPanel
            val overviewPillEnabled = pillMode.separateOverview
            val overviewPillScale by switcherPrefs.overviewPillScale
                .collectAsState(initial = switcherPrefs.getOverviewPillScaleSync())
            val overviewPillPosX by switcherPrefs.overviewPillPosX
                .collectAsState(initial = switcherPrefs.getOverviewPillPositionSync().first)
            val overviewPillPosY by switcherPrefs.overviewPillPosY
                .collectAsState(initial = switcherPrefs.getOverviewPillPositionSync().second)
            val pageOverviewLayout by switcherPrefs.pageOverviewLayout
                .collectAsState(initial = switcherPrefs.getPageOverviewLayoutSync())
            // the page overview can be opened (from the switcher's tap or the overview pill): record the pages for it
            val bottomNavigation by switcherPrefs.bottomNavigation.collectAsState(
                initial = remember(switcherPrefs) { switcherPrefs.bottomNavigationSync() }
            )
            SideEffect { nav.chatTabs.config = bottomNavigation.takeIf { it.enabled } }
            val pageOverviewInUse = pillMode.hasOverview || bottomNavigation.enabled
            // Where the chat's bottom input area starts (root px); read only inside the switcher, so updates don't
            // recompose this whole screen.
            val chatBottomAreaTop = remember { mutableStateOf<Float?>(null) }
            val isFloatingDiagnosticsEnabled by chatViewModel.isFloatingDiagnosticsEnabled.collectAsState()
            val isNetworkInspectorEnabled by chatViewModel.isNetworkInspectorEnabled.collectAsState()
            val isFloatingNetworkInspectorEnabled by chatViewModel.isFloatingNetworkInspectorEnabled.collectAsState()
            var showNetworkInspectorDialog by remember { mutableStateOf(false) }

            var pendingUpdateInfo by remember { mutableStateOf<ai.antigem.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { ai.antigem.data.updater.AppUpdateManager(this@MainActivity) }

            var appUpdateCheckDone by remember { mutableStateOf(false) }
            // beta updates turned off by themselves with this stable version: told once, after the app's update dialog
            var showBetaOffNotice by remember { mutableStateOf(false) }
            // the settings file was found damaged and rebuilt (AuthPreferences.rebuildSettings): told once, after the update notices
            val settingsResetNotice by ai.antigem.data.preferences.AuthPreferences.settingsResetNotice.collectAsState()

            LaunchedEffect(Unit) {
                showBetaOffNotice = ai.antigem.data.updater.BetaUpdates.offNoticeDue(this@MainActivity)
                updateManager.checkForUpdates().onSuccess { info ->
                    pendingUpdateInfo = info
                }
                appUpdateCheckDone = true
            }

            // The app in a community language: its update is looked for in the background each time the app comes to the
            // foreground (at most every 30 minutes), and offered through the start-up queue below (one dialog at a time)
            androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_START) {
                ai.antigem.i18n.LanguageUpdateCheck.start(this@MainActivity)
            }
            val languageUpdateOffer = ai.antigem.i18n.LanguageUpdateCheck.offer
            // the first-launch setup is done (or was never needed): until then it is the only thing on screen
            val setupDone by ai.antigem.ui.onboarding.FirstSetup.done.collectAsState()

            LaunchedEffect(isFloatingDiagnosticsEnabled) {
                if (isFloatingDiagnosticsEnabled) {
                    ai.antigem.data.remote.core.AntiGemLiveDiagnostics.start()
                } else {
                    ai.antigem.data.remote.core.AntiGemLiveDiagnostics.stop()
                }
            }

            // Jarvis (voice mode) needs to know which screen the user is on
            LaunchedEffect(currentViewMode) {
                ai.antigem.data.jarvis.JarvisController.screen.value = currentViewMode.name.lowercase()
            }

            // A two-finger tap opens the overview only while it is in use (Settings: the switcher pill or its own pill)
            SideEffect { twoFingerTapEnabled = pageOverviewInUse }
            // Overview turned off in Settings: free its page pictures
            LaunchedEffect(pageOverviewInUse) {
                if (!pageOverviewInUse) {
                    ai.antigem.ui.components.PageSnapshots.shots.clear()
                    showPageOverview = false
                }
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val view = androidx.compose.ui.platform.LocalView.current
            var showPermissionsDialog by remember {
                mutableStateOf(!ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(context))
            }

            var isInstalledState by remember {
                mutableStateOf(
                    ai.antigem.data.local.LocalEnvironmentManager.isInstalled(
                        context
                    )
                )
            }
            var hasSkippedInstaller by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

            // After the first setup, the install screen again only for someone who has nothing installed and didn't pick
            // something else in the setup (skip, a server, a PC). Remote mode runs everything on the server: nothing to
            // install on the phone.
            val showFullScreenInstaller = setupDone && !isInstalledState && !hasSkippedInstaller &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode && ai.antigem.ui.onboarding.FirstSetup.linux == null
            // the welcome page's "newer version" card opened the update dialog
            var setupUpdateOpen by remember { mutableStateOf(false) }

            // TalkBack on: small buttons get a 48dp touch target (LocalTalkBackOn; nothing changes while it's off)
            val talkBackOnRoot = ai.antigem.ui.components.rememberTalkBackOn()
            // chat messages divide the app text size out again (Settings → Appearance; see AppFontScale)
            androidx.compose.runtime.CompositionLocalProvider(
                ai.antigem.theme.LocalAppFontScale provides appFontScale,
                ai.antigem.ui.components.LocalTalkBackOn provides talkBackOnRoot
            ) {
            GeminiTheme(darkTheme = useDarkTheme) {
                var licenseStatus by remember {
                    mutableStateOf(ai.antigem.license.LicenseManager.getStatus(this@MainActivity))
                }
                var showActivationScreen by remember { mutableStateOf(false) }
                var showArcodeWebUi by remember { mutableStateOf(false) }
                LaunchedEffect(licenseStatus) {
                    if (licenseStatus is ai.antigem.license.LicenseManager.LicenseStatus.Trial) {
                        while (true) {
                            kotlinx.coroutines.delay(60_000L)
                            val updated = ai.antigem.license.LicenseManager.getStatus(this@MainActivity)
                            licenseStatus = updated
                            if (updated !is ai.antigem.license.LicenseManager.LicenseStatus.Trial) break
                        }
                    }
                }
                val expiredStatus = licenseStatus as? ai.antigem.license.LicenseManager.LicenseStatus.Expired
                if (expiredStatus != null) {
                    ai.antigem.license.LicenseGateScreen(
                        deviceId = expiredStatus.deviceId,
                        subtitle = expiredStatus.reason,
                        allowDismiss = false,
                        onTrialReset = {
                            licenseStatus = it
                            showActivationScreen = false
                        },
                        onActivated = {
                            licenseStatus = it
                            showActivationScreen = false
                        }
                    )
                    return@GeminiTheme
                }
                if (showActivationScreen) {
                    ai.antigem.license.LicenseGateScreen(
                        deviceId = licenseStatus.deviceId,
                        subtitle = "Enter your Arcode license key or reset token.",
                        allowDismiss = true,
                        isActivated = licenseStatus is ai.antigem.license.LicenseManager.LicenseStatus.Activated,
                        onDismiss = { showActivationScreen = false },
                        onDeactivated = { licenseStatus = it },
                        onTrialReset = {
                            licenseStatus = it
                            showActivationScreen = false
                        },
                        onActivated = {
                            licenseStatus = it
                            showActivationScreen = false
                        }
                    )
                    return@GeminiTheme
                }
                if (showArcodeWebUi) {
                    ai.antigem.ui.ArcodeWebScreen(onClose = { showArcodeWebUi = false })
                    return@GeminiTheme
                }
                val mode = history.activeMode
                val terminalPanes = remember { mutableStateMapOf<AppViewMode, Unit>() }
                val teamsChat = if (mode == AppViewMode.TEAMS && history.top.teamsHistory?.top?.route?.usesChatSurface == true) {
                    TeamCore.startupState.collectAsState().value == TeamCore.StartupState.READY
                } else false
                val scheme = if (mode == AppViewMode.CHAT || teamsChat) LocalChatScheme.current else LocalBaseScheme.current
                val ideSurface = if (AppViewMode.IDE in terminalPanes) ThemeTerminal.bg else AppColors.editorBg
                val runSurface = if (AppViewMode.RUN in terminalPanes) ThemeTerminal.bg else AppColors.editorBg
                // Match the actual canvas at the bottom edge, including the area
                // below the capsule where Android draws its navigation controls.
                val pageSurface = when (mode) {
                    AppViewMode.IDE -> ideSurface
                    AppViewMode.RUN -> runSurface
                    AppViewMode.TERMINAL -> ThemeTerminal.bg
                    AppViewMode.NETWORK -> AppColors.background
                    AppViewMode.TEAMS -> if (teamsChat) scheme.material.surface else scheme.material.background
                    AppViewMode.CHAT, AppViewMode.BROWSER, AppViewMode.FILES, AppViewMode.NOTES,
                    AppViewMode.PRIVATE_SPACE, null -> scheme.material.surface
                }
                val barBackground = if (bottomNavigation.enabled) pageSurface else AppColors.background
                val terminal = mode == AppViewMode.TERMINAL
                val lightStatus = if (terminal) ThemeTerminal.isLight else !useDarkTheme
                // Apply after GeminiTheme so a theme refresh cannot repaint the system
                // gesture strip with the chat color while an editor palette is active.
                SideEffect {
                    val window = (context as? android.app.Activity)?.window
                    if (window != null && !view.isInEditMode) {
                        val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = if (terminal) android.graphics.Color.TRANSPARENT else barBackground.toArgb()
                        controller.isAppearanceLightStatusBars = lightStatus
                        controller.isAppearanceLightNavigationBars = if (terminal) lightStatus else barBackground.luminance() > .18f
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // The first setup, then the app: when the setup's last button is pressed it shrinks away as the app
                    // grows in (a single screen, nothing on top of it)
                    androidx.compose.animation.AnimatedContent(
                        targetState = setupDone,
                        transitionSpec = {
                            (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(420, delayMillis = 140)) +
                                androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(520, delayMillis = 100, easing = ai.antigem.ui.onboarding.EnterEasing), initialScale = 1.06f)) togetherWith
                                (androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(260)) +
                                    androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(300, easing = ai.antigem.ui.onboarding.ExitEasing), targetScale = 0.92f))
                        },
                        label = "setupToApp"
                    ) { appReady ->
                    if (!appReady) {
                        ai.antigem.ui.onboarding.OnboardingHost(
                            viewModel = chatViewModel,
                            updateInfo = pendingUpdateInfo,
                            onOpenUpdate = { setupUpdateOpen = true },
                            onFinished = { linux ->
                                // what the setup did: notifications allowed, Linux installed (or another choice made)
                                showPermissionsDialog = !ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(context)
                                isInstalledState = ai.antigem.data.local.LocalEnvironmentManager.isInstalled(context)
                                hasSkippedInstaller = true
                                when (linux) {
                                    ai.antigem.ui.onboarding.FirstSetup.Linux.SERVER -> chatViewModel.requestSettingsSection("SERVERS")
                                    ai.antigem.ui.onboarding.FirstSetup.Linux.PC -> chatViewModel.requestSettingsSection("CONNECT_PC")
                                    else -> Unit
                                }
                            }
                        )
                        // a newer app version during the setup: from the welcome page's card, or at once when it is critical
                        pendingUpdateInfo?.takeIf { setupUpdateOpen || it.isCritical }?.let { updateInfo ->
                            ai.antigem.ui.updater.AppUpdateDialog(
                                updateInfo = updateInfo,
                                onDismiss = {
                                    setupUpdateOpen = false
                                    pendingUpdateInfo = null
                                }
                            )
                        }
                    } else if (showPermissionsDialog) {
                        ai.antigem.ui.components.AppPermissionsDialog(
                            onDismissOrCompleted = {
                                showPermissionsDialog = false
                                ai.antigem.data.service.AntiGemService.start(context, fromForeground = true)
                                ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(context)
                            }
                        )
                    } else if (showFullScreenInstaller) {
                        ai.antigem.ui.onboarding.LinuxInstallScreen(
                            authPreferences = chatViewModel.authPreferences,
                            onFinished = { linux ->
                                isInstalledState = ai.antigem.data.local.LocalEnvironmentManager.isInstalled(context)
                                hasSkippedInstaller = true
                                ai.antigem.ui.onboarding.FirstSetup.setLinux(linux)
                                when (linux) {
                                    ai.antigem.ui.onboarding.FirstSetup.Linux.SERVER -> chatViewModel.requestSettingsSection("SERVERS")
                                    ai.antigem.ui.onboarding.FirstSetup.Linux.PC -> chatViewModel.requestSettingsSection("CONNECT_PC")
                                    else -> Unit
                                }
                                // installed now: the server starts (the agents were chosen before)
                                if (isInstalledState && ai.antigem.data.local.LocalServerManager.hasServerScript(context) &&
                                    ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)
                                ) {
                                    ai.antigem.data.local.LocalServerManager.startServer(context, forceRestart = false)
                                }
                            },
                            // Back: not now (asked again at the next start)
                            onLater = { hasSkippedInstaller = true }
                        )
                    } else {
                        val terminalSessions by ai.antigem.data.local.LocalTerminalManager.sessions.collectAsState()
                        var hasEverOpenedTerminal by remember { mutableStateOf(false) }
                        if (currentViewMode == AppViewMode.TERMINAL) {
                            hasEverOpenedTerminal = true
                        }

                        val focusCoordinator = remember { ai.antigem.ui.components.AppFocusCoordinator() }
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val imeInsets = androidx.compose.foundation.layout.WindowInsets.ime

                        var previousModeForFocus by remember { mutableStateOf(visibleMode) }
                        LaunchedEffect(visibleMode) {
                            val previous = previousModeForFocus
                            if (previous != visibleMode) {
                                val keyboardOpen = imeInsets.getBottom(density) > 0
                                previous?.let { focusCoordinator.onScreenLeaving(it, visibleMode != null && keyboardOpen) }
                                visibleMode?.let { focusCoordinator.onScreenEntering(it, keyboardOpen) }
                                previousModeForFocus = visibleMode
                            }
                        }

                        // Both navigation styles share activation, terminal prerequisites and history.
                        // Its Terminal needs a shell: SSH, server mode, or the local Linux tools (turned on here when
                        // installed but off); without any, it offers to install the Linux tools instead.
                        val switcherUseSsh by chatViewModel.useSshTerminal.collectAsState(initial = false)
                        val switcherToolsInstalled by chatViewModel.isLocalToolsInstalled.collectAsState(initial = false)
                        val switcherToolsEnabled by chatViewModel.isLocalToolsEnabled.collectAsState(initial = false)
                        var showSwitcherToolsInstall by remember { mutableStateOf(false) }
                        val openTerminalFromSwitcher: () -> Unit = {
                            val ready = switcherUseSsh ||
                                ai.antigem.data.preferences.AuthPreferences.currentRemoteMode ||
                                (switcherToolsInstalled && switcherToolsEnabled)
                            when {
                                ready -> {
                                    nav.open(AppViewMode.TERMINAL)
                                }
                                switcherToolsInstalled -> {
                                    chatViewModel.setLocalToolsEnabled(true)
                                    nav.open(AppViewMode.TERMINAL)
                                }
                                else -> showSwitcherToolsInstall = true
                            }
                        }
                        // A switcher Back follows the same caller without creating a new visit.
                        val switcherNavigateBack: () -> Unit = {
                            if (showPageOverview) showPageOverview = false
                            else if (history.hasCaller || history.top.isSettings) onBackPressedDispatcher.onBackPressed()
                        }
                        // A pill tap (overview mode): open the overview, picturing the shown page first; again closes it
                        fun toggleOverview(showAll: Boolean) {
                            if (showPageOverview) {
                                showPageOverview = false
                            } else {
                                allPages = showAll
                                ai.antigem.ui.components.PageSnapshots.capture(this@MainActivity, currentViewMode)
                                showPageOverview = true
                            }
                        }
                        val togglePageOverview: () -> Unit = { toggleOverview(false) }
                        // The two-finger shortcut follows the primary navigation style.
                        val currentTogglePageOverview by rememberUpdatedState<() -> Unit>({ toggleOverview(bottomNavigation.enabled) })
                        LaunchedEffect(Unit) { twoFingerTaps.collect { currentTogglePageOverview() } }
                        val openPageFromOverview: (String) -> Unit = { id ->
                            val mode = overviewPage(id)?.mode
                            if (mode != null && mode != history.activeMode) {
                                if (mode == AppViewMode.TERMINAL) openTerminalFromSwitcher()
                                else nav.open(mode)
                            }
                            showPageOverview = false
                        }
                        val bottomBar = rememberBottomBar(bottomNavigation, terminalPanes)
                        val pins = bottomNavigation.visiblePins(networkActive)
                        val chatPins = if (bottomNavigation.enabled) {
                            rememberChatPinActions(switcherPrefs, bottomNavigation.chats)
                        } else null
                        val openTab: (String) -> Unit = { id ->
                            val chat = bottomNavigation.chats[id]
                            when {
                                chat != null -> nav.selectHistoryChat(chat.id, chat.agent)
                                id == "chat" -> nav.openMainChatTab()
                                else -> openPageFromOverview(id)
                            }
                        }
                        val embeddedNavigation = if (bottomBar == null) null else EmbeddedNavigation(
                            bottomBar.height, pins, bottomNavigation, chatViewModel.currentConversation,
                            onOpen = openTab, onOverview = { toggleOverview(true) }
                        )
                        // The native views only need to leave TalkBack while covered.
                        val talkBackOn = ai.antigem.ui.components.LocalTalkBackOn.current
                        CompositionLocalProvider(
                            LocalChatPinActions provides chatPins,
                            LocalBottomBar provides bottomBar,
                            LocalBottomSpace provides (bottomBar?.space ?: 0.dp),
                            ai.antigem.ui.components.LocalAppFocusCoordinator provides focusCoordinator,
                            ai.antigem.ui.components.LocalNavigationGlass provides
                                ai.antigem.ui.components.rememberNavigationGlass(
                                    mode, showPageOverview || mode == null || (!bottomNavigation.showPills && (mode == AppViewMode.CHAT || bottomBar?.space == 0.dp)),
                                    surface = pageSurface
                                ),
                            // the page overview covers the pages: their native views (terminal, editor, WebView) leave TalkBack too
                            ai.antigem.ui.components.LocalCoveredForTalkBack provides ((showPageOverview || history.top.isSettings) && talkBackOn)
                        ) {
                            WindowContent(nav, chatViewModel, covered = showPageOverview) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                // Persistent Chat Screen (Never destroyed on toggle)
                                PaneBox(visibleMode == AppViewMode.CHAT,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.CHAT)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.CHAT, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.CHAT)
                                ) {
                                    // History search owns the keyboard. Keep the covered composer
                                    // at its resting height, including the tabs, until the drawer closes.
                                    val tabs = if (LocalBottomSpace.current > 0.dp || nav.drawer.open) embeddedNavigation else null
                                    CompositionLocalProvider(LocalEmbeddedNavigation provides tabs) {
                                        ChatScreen(
                                            viewModel = chatViewModel,
                                            windowVisible = visibleMode == AppViewMode.CHAT,
                                            onNavigateToIde = {
                                                nav.open(AppViewMode.IDE)
                                            },
                                            onNavigateToTerminal = {
                                                nav.open(AppViewMode.TERMINAL)
                                            },
                                            onNavigateToBrowser = {
                                                nav.open(AppViewMode.BROWSER)
                                            },
                                            onNavigateToNotes = {
                                                nav.open(AppViewMode.NOTES)
                                            },
                                            onNavigateToFiles = {
                                                nav.open(AppViewMode.FILES)
                                            },
                                            onBottomAreaTopChanged = { chatBottomAreaTop.value = it }
                                        )
                                    }
                                }

                                // Persistent IDE Screen (Retains open tabs, daemon connection & state)
                                PaneBox(visibleMode == AppViewMode.IDE,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.IDE)
                                        .then(if (bottomBar != null) Modifier.background(ideSurface)
                                            .windowInsetsPadding(bottomBar.ime) else Modifier)
                                        .padding(bottom = LocalBottomSpace.current)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.IDE, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.IDE)
                                ) {
                                    IdeScreen(
                                        viewModel = chatViewModel,
                                        isVisible = visibleMode == AppViewMode.IDE,
                                        onExecuteRunCommand = { cmd ->
                                            // Connect with terminal / chat execution
                                        },
                                        onNavigateToTerminal = {
                                            nav.open(AppViewMode.TERMINAL)
                                        },
                                        onNavigateToBrowser = {
                                            nav.open(AppViewMode.BROWSER)
                                        }
                                    )
                                }

                                // Persistent Terminal Screen (Retains terminal tmux sessions & state)
                                PaneBox(visibleMode == AppViewMode.TERMINAL,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.TERMINAL)
                                        .then(if (bottomBar != null) Modifier.background(ThemeTerminal.bg) else Modifier)
                                        .padding(bottom = LocalBottomSpace.current)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.TERMINAL, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.TERMINAL)
                                ) {
                                    if (currentViewMode == AppViewMode.TERMINAL || (hasEverOpenedTerminal && terminalSessions.isNotEmpty())) {
                                        ai.antigem.ui.components.LocalTerminalContent(
                                            onClose = { if (history.activeMode == AppViewMode.TERMINAL) nav.back(visitId) },
                                            isVisible = visibleMode == AppViewMode.TERMINAL
                                        )
                                    }
                                }

                                // Persistent Web Preview Browser Screen (Retains open tabs, WebViews, state & navigation)
                                PaneBox(visibleMode == AppViewMode.BROWSER,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.BROWSER)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.BROWSER, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.BROWSER)
                                ) {
                                    val tabs = if (LocalBottomSpace.current > 0.dp) embeddedNavigation else null
                                    CompositionLocalProvider(LocalEmbeddedNavigation provides tabs) {
                                        BrowserScreen(
                                            isVisible = visibleMode == AppViewMode.BROWSER,
                                            onClose = { if (history.activeMode == AppViewMode.BROWSER) nav.back(visitId) }
                                        )
                                    }
                                }

                                // Persistent Notes Screen (Notes & to-do lists; open note and scroll survive switching away)
                                PaneBox(visibleMode == AppViewMode.NOTES,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.NOTES)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.NOTES, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.NOTES)
                                ) {
                                    ai.antigem.ui.notes.NotesScreen(
                                        isVisible = visibleMode == AppViewMode.NOTES,
                                        onClose = { if (history.activeMode == AppViewMode.NOTES) nav.back(visitId) }
                                    )
                                }

                                // Persistent Files Screen (file explorer: folder, history and clipboard survive switching away)
                                var hasEverOpenedFiles by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.FILES) hasEverOpenedFiles = true
                                PaneBox(visibleMode == AppViewMode.FILES,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.FILES)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.FILES, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.FILES)
                                ) {
                                    if (hasEverOpenedFiles) {
                                        ai.antigem.ui.files.FileExplorer(
                                            stateKey = "screen",
                                            // server / PC: a "This phone" tab too, to copy and move files between them
                                            allowPhoneTab = true,
                                            isVisible = visibleMode == AppViewMode.FILES,
                                            onClose = { if (history.activeMode == AppViewMode.FILES) nav.back(visitId) },
                                            onOpenedInIde = {
                                                nav.open(AppViewMode.IDE)
                                            },
                                            onOpenFolderInIde = { folder ->
                                                ai.antigem.data.files.IdeFileLauncher.openFolderAsProject(folder)
                                                chatViewModel.onProjectChanged(folder)
                                                nav.open(AppViewMode.IDE)
                                            },
                                            onProjectCreated = { proj ->
                                                ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(proj)
                                                chatViewModel.onProjectChanged(proj.path)
                                                nav.open(AppViewMode.IDE)
                                            }
                                        )
                                    }
                                }

                                // Persistent Run Screen (a folder's commands and their live output; runs keep going on other screens)
                                var hasEverOpenedRun by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.RUN) hasEverOpenedRun = true
                                LaunchedEffect(visibleMode) {
                                    ai.antigem.data.run.RunPanel.setVisible(visibleMode == AppViewMode.RUN)
                                }
                                // the chat header's Run icon, the IDE's "Open Run panel" and the bubble ask for it
                                LaunchedEffect(Unit) {
                                    ai.antigem.data.run.RunPanel.openRequests.collect {
                                        if (history.activeMode != AppViewMode.RUN) {
                                            nav.open(AppViewMode.RUN)
                                        }
                                    }
                                }
                                PaneBox(visibleMode == AppViewMode.RUN,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.RUN)
                                        .then(if (bottomBar != null) Modifier.background(runSurface) else Modifier)
                                        .padding(bottom = LocalBottomSpace.current)
                                        // its drawing, for its picture in the page overview (without the floating pills over it)
                                        .pageSnapshotSource(AppViewMode.RUN, pageOverviewInUse)
                                        // hidden or under the page overview: out of TalkBack's and the keyboard's reach (draws the same)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.RUN)
                                ) {
                                    if (hasEverOpenedRun) {
                                        ai.antigem.ui.run.RunScreen(
                                            isVisible = visibleMode == AppViewMode.RUN,
                                            onClose = { if (history.activeMode == AppViewMode.RUN) nav.back(visitId) },
                                            onSendToChat = {
                                                nav.open(AppViewMode.CHAT)
                                            }
                                        )
                                    }
                                }

                                // Network Interceptor page: composed once opened, then kept (the list, filters and scroll stay); the
                                // capture bubble and the capture notification open it
                                var hasEverOpenedNetwork by remember { mutableStateOf(false) }
                                LaunchedEffect(networkActive) {
                                    if (!networkActive) {
                                        history.removeNetwork()
                                        hasEverOpenedNetwork = false
                                    }
                                }
                                if (currentViewMode == AppViewMode.NETWORK && networkActive) hasEverOpenedNetwork = true
                                val networkPageWanted by ai.antigem.ui.netcap.NetFloating.pageWanted.collectAsState()
                                LaunchedEffect(networkPageWanted) {
                                    if (networkPageWanted) {
                                        if (history.activeMode != AppViewMode.NETWORK && networkActive) {
                                            nav.open(AppViewMode.NETWORK)
                                        }
                                        ai.antigem.ui.netcap.NetFloating.pageShown()
                                    }
                                }
                                val networkScope = rememberCoroutineScope()
                                val openNetworkFileInIde: (String) -> Unit = { path ->
                                    networkScope.launch {
                                        val f = java.io.File(path)
                                        val textual = f.extension.lowercase() in setOf("json", "txt", "html", "xml", "js", "css", "http", "md", "csv", "svg")
                                        when (val r = ai.antigem.data.files.IdeFileLauncher.openLocal(path, f.name, f.length(), textual)) {
                                            is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                nav.open(AppViewMode.IDE)
                                            }
                                            is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed -> showToast(r.message)
                                            is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> showToast(ai.antigem.i18n.L.netcap.ui.notTextFile)
                                        }
                                    }
                                }
                                val askAiFromNetwork: (String) -> Unit = { text ->
                                    ai.antigem.data.run.RunPanel.chatHandoff.value = text
                                    nav.open(AppViewMode.CHAT)
                                }
                                val openNetworkSettings: (Boolean) -> Unit = { cert ->
                                    if (cert) ai.antigem.ui.netcap.NetSettingsJump.toCert()
                                    nav.settings(SettingsSection.NETWORK_INTERCEPTOR)
                                }
                                // the separate Interceptor window asks for the IDE, the chat or Settings here
                                val handoff by ai.antigem.ui.netcap.NetHandoff.req.collectAsState()
                                LaunchedEffect(handoff) {
                                    when (val h = handoff ?: return@LaunchedEffect) {
                                        is ai.antigem.ui.netcap.NetHandoff.Req.Ide -> openNetworkFileInIde(h.path)
                                        is ai.antigem.ui.netcap.NetHandoff.Req.AskAi -> askAiFromNetwork(h.text)
                                        is ai.antigem.ui.netcap.NetHandoff.Req.Settings -> openNetworkSettings(h.cert)
                                    }
                                    ai.antigem.ui.netcap.NetHandoff.consume()
                                }
                                PaneBox(visibleMode == AppViewMode.NETWORK,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.NETWORK)
                                        .then(if (bottomBar != null) Modifier.background(AppColors.background) else Modifier)
                                        .padding(bottom = LocalBottomSpace.current)
                                        .pageSnapshotSource(AppViewMode.NETWORK, pageOverviewInUse)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.NETWORK)
                                ) {
                                    if (hasEverOpenedNetwork) {
                                        ai.antigem.ui.netcap.NetworkScreen(
                                            isVisible = visibleMode == AppViewMode.NETWORK,
                                            onClose = { if (history.activeMode == AppViewMode.NETWORK) nav.back(visitId) },
                                            onOpenInIde = openNetworkFileInIde,
                                            onAskAi = askAiFromNetwork,
                                            onOpenSettings = openNetworkSettings,
                                            onMinimize = { explicit ->
                                                ai.antigem.ui.netcap.NetFloating.minimize(this@MainActivity, ai.antigem.ui.netcap.NetHostKind.MAIN, explicit)
                                            }
                                        )
                                    }
                                }

                                val teamsWanted by ai.antigem.ui.teams.TeamsNav.request.collectAsState()
                                LaunchedEffect(teamsWanted) {
                                    val target = teamsWanted ?: return@LaunchedEffect
                                    if (ai.antigem.ui.teams.TeamsNav.consume(target)) nav.open(AppViewMode.TEAMS, teams = target)
                                }
                                val teamsVisit = history.teamsVisit
                                val teamStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                                PaneBox(visibleMode == AppViewMode.TEAMS,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .paneLayer(nav, AppViewMode.TEAMS)
                                        .pageSnapshotSource(AppViewMode.TEAMS, pageOverviewInUse)
                                        .hiddenWhileOffscreen(visibleMode == AppViewMode.TEAMS)
                                ) {
                                    if (teamsVisit != null) teamStates.SaveableStateProvider(teamsVisit.id) {
                                        DisposableEffect(teamsVisit.id) {
                                            onDispose {
                                                if (history.stack.none { it.id == teamsVisit.id }) teamStates.removeState(teamsVisit.id)
                                            }
                                        }
                                        ai.antigem.ui.teams.TeamsScreen(
                                            vm = chatViewModel,
                                            visit = teamsVisit,
                                            isVisible = visibleMode == AppViewMode.TEAMS,
                                            onClose = { nav.back(teamsVisit.id) },
                                            onShowChat = { target ->
                                                if (nav.visitId == teamsVisit.id) nav.open(AppViewMode.CHAT, chat = target)
                                            }
                                        )
                                    }
                                }

                                // Private Space (passwords, keys, private notes): composed only while it is the page shown, so nothing of
                                // it exists off screen, and never pictured for the page overview (PageSnapshots skips it)
                                if (history.activeMode == AppViewMode.PRIVATE_SPACE) {
                                    // under the page overview: out of TalkBack's and the keyboard's reach
                                    PaneBox(!showPageOverview, Modifier.fillMaxSize()
                                        .background(pageSurface)
                                        .padding(bottom = LocalBottomSpace.current)
                                        .hiddenWhileOffscreen(!showPageOverview)) {
                                        ai.antigem.ui.privatespace.PrivateSpaceScreen(
                                            onClose = { if (history.activeMode == AppViewMode.PRIVATE_SPACE) nav.back(visitId) }
                                        )
                                    }
                                }

                                // Settings owns the whole viewport, including search, forms and previews.
                                CompositionLocalProvider(LocalBottomBar provides null, LocalBottomSpace provides 0.dp) {
                                    WindowSettingsLayer(chatViewModel, covered = showPageOverview)
                                }

                                // Chat and Browser measure the tabs inside their own footers.
                                if (bottomBar != null && mode != null && mode != AppViewMode.CHAT && mode != AppViewMode.BROWSER) {
                                    ai.antigem.theme.EtaSurface(scheme) {
                                        BottomNavigationBar(
                                            config = bottomNavigation,
                                            pins = pins,
                                            active = history.activeMode,
                                            covered = showPageOverview,
                                            surface = pageSurface,
                                            onOpen = openTab,
                                            onOverview = { toggleOverview(true) }
                                        )
                                    }
                                }
                                val pageOverviewScope = rememberCoroutineScope()
                                ai.antigem.ui.components.PageOverview(
                                    visible = showPageOverview,
                                    currentViewMode = history.activeMode,
                                    items = if (allPages) bottomNavigation.overview.filter { networkActive || it != "network" }
                                        else floatingSwitcherItems,
                                    layout = pageOverviewLayout,
                                    chatWorking = chatViewModel.isStreaming,
                                    chatConversation = chatViewModel.currentConversation,
                                    onOpenPage = openPageFromOverview,
                                    onLayoutChange = { layout ->
                                        pageOverviewScope.launch { switcherPrefs.savePageOverviewLayout(layout) }
                                    },
                                    // Reordering all pages must never unhide a user's hidden pill destinations.
                                    onReorder = { order ->
                                        if (allPages) lifecycleScope.launch {
                                            switcherPrefs.editBottomNavigation { it.withOverviewOrder(order) }
                                        } else chatViewModel.setFloatingSwitcherItems(order)
                                    },
                                    onDismiss = { showPageOverview = false },
                                    keepScroll = pageOverviewKeepScroll
                                )
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .statusBarsPadding()
                                        .padding(top = 56.dp, end = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Surface(
                                        onClick = { showArcodeWebUi = true },
                                        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                        tonalElevation = 4.dp,
                                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
                                    ) {
                                        Text(
                                            text = "Arcode UI",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                    Surface(
                                        onClick = { showActivationScreen = true },
                                        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                        tonalElevation = 4.dp,
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f)
                                    ) {
                                        val badge = when (val st = licenseStatus) {
                                            is ai.antigem.license.LicenseManager.LicenseStatus.Trial -> {
                                                val h = (st.remainingMs / 3_600_000L).coerceAtLeast(0L)
                                                "Trial ${h}h"
                                            }
                                            is ai.antigem.license.LicenseManager.LicenseStatus.Activated -> "Pro"
                                            is ai.antigem.license.LicenseManager.LicenseStatus.Expired -> "Locked"
                                        }
                                        Text(
                                            text = badge,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                                if (bottomNavigation.showPills && mode != null) ai.antigem.ui.components.FloatingSwitcherWidget(
                                    currentViewMode = history.activeMode,
                                    orientation = floatingSwitcherOrientation,
                                    items = floatingSwitcherItems,
                                    autoCollapseTimeoutSec = floatingSwitcherAutoCollapseSec,
                                    savedPosXRatio = floatingSwitcherPosX,
                                    savedPosYRatio = floatingSwitcherPosY,
                                    handleIcon = floatingSwitcherHandleIcon,
                                    appearance = switcherAppearance,
                                    tapOpensOverview = switcherTapOpensOverview,
                                    onOpenOverview = togglePageOverview,
                                    positionLocked = switcherLocked,
                                    onPositionLockedChange = { locked ->
                                        lifecycleScope.launch { switcherPrefs.saveFloatingSwitcherLocked(locked) }
                                    },
                                    edgeHandleStyle = switcherEdgeHandle,
                                    showLockButtonInPanel = switcherShowLockButton,
                                    longPressLockEnabled = switcherLongPressLock,
                                    longPressLockMs = switcherLongPressLockMs,
                                    // the chat stays composed (moved off-screen) under other screens: use it only when shown
                                    bottomAreaTopPx = {
                                        if (visibleMode == AppViewMode.CHAT && switcherKeepAboveInput) chatBottomAreaTop.value else null
                                    },
                                    onNavigateToChat = {
                                        nav.open(AppViewMode.CHAT)
                                    },
                                    onNavigateToIde = {
                                        nav.open(AppViewMode.IDE)
                                    },
                                    onNavigateToBrowser = {
                                        nav.open(AppViewMode.BROWSER)
                                    },
                                    onNavigateToTerminal = openTerminalFromSwitcher,
                                    onNavigateToNotes = {
                                        nav.open(AppViewMode.NOTES)
                                    },
                                    onNavigateToFiles = {
                                        nav.open(AppViewMode.FILES)
                                    },
                                    onNavigateToRun = {
                                        nav.open(AppViewMode.RUN)
                                    },
                                    onNavigateToPrivateSpace = {
                                        nav.open(AppViewMode.PRIVATE_SPACE)
                                    },
                                    onNavigateToNetwork = {
                                        nav.open(AppViewMode.NETWORK)
                                    },
                                    onNavigateToTeams = {
                                        nav.open(AppViewMode.TEAMS)
                                    },
                                    onNavigateBack = switcherNavigateBack,
                                    onPositionSaved = { x, y ->
                                        chatViewModel.saveFloatingSwitcherPosition(x, y)
                                    },
                                    onOrientationChange = { chatViewModel.setFloatingSwitcherOrientation(it) }
                                )
                                // The overview pill: a second pill that only opens the page overview (Settings → Appearance)
                                if (bottomNavigation.showPills && mode != null && overviewPillEnabled) {
                                    val overviewPillScope = rememberCoroutineScope()
                                    ai.antigem.ui.components.FloatingSwitcherWidget(
                                        currentViewMode = history.activeMode,
                                        orientation = floatingSwitcherOrientation,
                                        items = floatingSwitcherItems,
                                        autoCollapseTimeoutSec = 0,
                                        savedPosXRatio = overviewPillPosX,
                                        savedPosYRatio = overviewPillPosY,
                                        handleIconOverride = ai.antigem.ui.components.PageOverviewPillIcon,
                                        appearance = ai.antigem.data.preferences.SwitcherAppearance(pillScale = overviewPillScale),
                                        tapOpensOverview = true,
                                        onOpenOverview = togglePageOverview,
                                        positionLocked = switcherLocked,
                                        onPositionLockedChange = { locked ->
                                            lifecycleScope.launch { switcherPrefs.saveFloatingSwitcherLocked(locked) }
                                        },
                                        longPressLockEnabled = switcherLongPressLock,
                                        longPressLockMs = switcherLongPressLockMs,
                                        bottomAreaTopPx = {
                                            if (visibleMode == AppViewMode.CHAT && switcherKeepAboveInput) chatBottomAreaTop.value else null
                                        },
                                        // it never opens the icon panel
                                        onNavigateToChat = {},
                                        onNavigateToIde = {},
                                        onNavigateToBrowser = {},
                                        onNavigateToTerminal = {},
                                        onNavigateBack = switcherNavigateBack,
                                        onPositionSaved = { x, y ->
                                            overviewPillScope.launch { switcherPrefs.saveOverviewPillPosition(x, y) }
                                        }
                                    )
                                }
                                if (showSwitcherToolsInstall) {
                                    ai.antigem.ui.settings.LocalToolsInstallDialog(
                                        authPreferences = chatViewModel.authPreferences,
                                        onOpenTerminal = {
                                            showSwitcherToolsInstall = false
                                            nav.open(AppViewMode.TERMINAL)
                                        },
                                        onDismiss = { showSwitcherToolsInstall = false }
                                    )
                                }

                                // Commands running: the screen stays on, and on other screens a bubble shows them (tap → Run)
                                ai.antigem.ui.run.RunBubbleHost(isRunScreen = visibleMode == AppViewMode.RUN)

                                // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                ai.antigem.ui.components.FullscreenVideoHost()

                                // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                val incomingFiles by ai.antigem.data.files.IncomingShare.pending.collectAsState()
                                val shareScope = rememberCoroutineScope()
                                incomingFiles?.let { items ->
                                    ai.antigem.ui.files.IncomingShareDialog(
                                        items = items,
                                        onOpenInEditor = { item -> openIncomingInEditor(item) },
                                        onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
                                        onOpenSavedInIde = { path, name, size ->
                                            shareScope.launch {
                                                when (val r = ai.antigem.data.files.IdeFileLauncher.open(path, name, size)) {
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                        nav.open(AppViewMode.IDE)
                                                    }
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed ->
                                                        ai.antigem.ui.components.AppToastHelper.showToast(r.message, ai.antigem.ui.components.ChatToastType.ERROR)
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                                                        ai.antigem.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                                                        nav.open(AppViewMode.FILES)
                                                    }
                                                }
                                            }
                                        },
                                        onShowInFiles = { folder ->
                                            ai.antigem.data.files.ExplorerNav.open("screen", folder)
                                            nav.open(AppViewMode.FILES)
                                        },
                                        onDismiss = { ai.antigem.data.files.IncomingShare.clear() }
                                    )
                                }

                                // Floating Video Player Overlay for active background/in-app playback controls
                                ai.antigem.ui.components.FloatingVideoPlayerOverlay()

                                // Jarvis: voice orb (only when Jarvis is turned on in Settings)
                                ai.antigem.ui.jarvis.JarvisOverlay()

                                // questions only the user may answer (Jarvis' looser approval modes, the AI reply language…)
                                ai.antigem.ui.components.UserConfirmHost()
                                // "Add to home screen" anywhere: the icon dialog first (Settings, chats, browser, mini apps)
                                ai.antigem.ui.homescreen.ShortcutIconHost(fallback = true)

                                // Real-time floating live diagnostics overlay (JVM Threads, OkHttp queues, connections, lag)
                                if (isFloatingDiagnosticsEnabled) {
                                    ai.antigem.ui.components.FloatingDiagnosticsOverlay(
                                        onDismiss = {
                                            chatViewModel.setFloatingDiagnosticsEnabled(false)
                                        }
                                    )
                                }

                                // Developer options → CPU & processes (nothing at all while it is off)
                                if (ai.antigem.data.debug.PerfMeter.enabled) {
                                    ai.antigem.ui.components.PerfMeterOverlay()
                                }

                                // Floating Network Inspector Bubble (In-app draggable bubble across all screens)
                                if (isNetworkInspectorEnabled && isFloatingNetworkInspectorEnabled) {
                                    ai.antigem.ui.components.FloatingNetworkInspectorBubble(
                                        onClick = { showNetworkInspectorDialog = true }
                                    )
                                }

                                // The floating pet (Gemmy and friends: drag/fling, tap, double-tap, long-press menu; reacts to the
                                // agent working). Shown after its one-time intro was answered and while on in Settings → Pets.
                                ai.antigem.ui.components.PetOverlay(
                                    prefs = chatViewModel.authPreferences,
                                    agentWorking = chatViewModel.isCurrentChatActivelyRunning,
                                    onOpenSettings = {
                                        nav.settings(SettingsSection.PETS)
                                    }
                                )

                                // another chat needs you or has finished: a small banner at the top
                                ai.antigem.ui.attention.AttentionBanner()

                                // the "Is AntiGem being good to you?" ask (Settings → Donate): after a reply finishes, days
                                // into using the app, at most twice in all; nothing at start-up
                                ai.antigem.ui.donate.DonateAskHost(
                                    prefs = chatViewModel.authPreferences,
                                    working = chatViewModel.isCurrentChatActivelyRunning
                                )

                                // Global Network Inspector Dialog
                                if (showNetworkInspectorDialog) {
                                    ai.antigem.ui.components.NetworkInspectorDialog(
                                        onDismiss = { showNetworkInspectorDialog = false }
                                    )
                                }

                                // The start-up notices, one at a time, a moment apart, never over another dialog (and never during
                                // the first setup, which is on screen instead): the app's update, beta updates turned off, the
                                // settings file rebuilt, the community language's update, then the ones for people who used the
                                // app before the setup existed: the security review and the Terminal icon. Termux updates come last.
                                // StartupGate holds the agy update question and menu tip until the queue is quiet.
                                val noticeScope = rememberCoroutineScope()
                                val prefsForNotices = chatViewModel.authPreferences
                                val linuxPeriod = dueTermuxUpdatePeriod(prefsForNotices)
                                var answeredPeriod by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Long?>(null) }
                                val linuxDue = linuxPeriod != null && linuxPeriod != answeredPeriod
                                val linuxUpdate by TermuxSystemUpdate.state.collectAsState()
                                var updateView by LocalUpdateView.current
                                val securityReviewDone by prefsForNotices.hasCompletedSecurityReview.collectAsState(initial = true)
                                val launcherQuestionDone by prefsForNotices.hasSeenTerminalLauncherOnboarding.collectAsState(initial = true)
                                val savedLauncherStyle by prefsForNotices.terminalLauncherStyle.collectAsState(
                                    initial = ai.antigem.data.preferences.TerminalLauncherManager.STYLE_ANTITERM
                                )
                                val gemmyIntroDone by prefsForNotices.hasSeenGemmyIntro.collectAsState(initial = true)
                                // "Meet Gemmy" isn't asked after the setup any more (new users pick it on the setup's "Make it
                                // yours" page). Someone from before who never answered it never saw Gemmy: it is marked as
                                // answered with Gemmy off, so Settings → Pets' switch works for them (the pet needs both).
                                LaunchedEffect(setupDone, gemmyIntroDone) {
                                    if (setupDone && !gemmyIntroDone) {
                                        prefsForNotices.setGemmyEnabled(false)
                                        prefsForNotices.setHasSeenGemmyIntro(true)
                                    }
                                }
                                // answered now (their saved flag follows a moment later)
                                var answeredNotices by remember { mutableStateOf(emptySet<String>()) }
                                val otherDialogOpen = showNetworkInspectorDialog || showSwitcherToolsInstall ||
                                    incomingFiles != null || updateView == UpdateView.EXPANDED
                                val dueNotice: String? = when {
                                    !appUpdateCheckDone -> null
                                    pendingUpdateInfo != null -> "update"
                                    showBetaOffNotice -> "beta_off"
                                    settingsResetNotice -> "settings_reset"
                                    languageUpdateOffer != null -> "language"
                                    !securityReviewDone && "security" !in answeredNotices -> "security"
                                    !launcherQuestionDone && "terminal_icon" !in answeredNotices -> "terminal_icon"
                                    linuxDue && !linuxUpdate.running -> "termux_update"
                                    else -> null
                                }
                                var shownNotice by remember { mutableStateOf<String?>(null) }
                                LaunchedEffect(dueNotice, otherDialogOpen) {
                                    if (dueNotice == null || otherDialogOpen) {
                                        shownNotice = null
                                        return@LaunchedEffect
                                    }
                                    if (shownNotice != dueNotice) {
                                        // a calm moment first (and after the one before closed: not the same dialog coming back)
                                        shownNotice = null
                                        kotlinx.coroutines.delay(if (dueNotice == "update") 300 else 700)
                                        shownNotice = dueNotice
                                    }
                                }
                                SideEffect {
                                    ai.antigem.ui.onboarding.StartupGate.set(appUpdateCheckDone && dueNotice == null && shownNotice == null && !otherDialogOpen)
                                }
                                when (shownNotice) {
                                    "termux_update" -> if (linuxDue && !linuxUpdate.running && !otherDialogOpen) {
                                        TermuxUpdatePrompt(
                                            prefsForNotices, reminder = true,
                                            onStart = {
                                                answeredPeriod = linuxPeriod
                                                TermuxSystemUpdate.start(applicationContext, prefsForNotices)
                                                updateView = UpdateView.EXPANDED
                                            },
                                            onDismiss = { answeredPeriod = linuxPeriod }
                                        )
                                    }
                                    "update" -> pendingUpdateInfo?.let { updateInfo ->
                                        ai.antigem.ui.updater.AppUpdateDialog(
                                            updateInfo = updateInfo,
                                            onDismiss = { pendingUpdateInfo = null }
                                        )
                                    }
                                    // beta updates turned off by this stable version (once)
                                    "beta_off" -> ai.antigem.ui.updater.BetaOffNoticeDialog(onDismiss = {
                                        ai.antigem.data.updater.BetaUpdates.offNoticeShown(this@MainActivity)
                                        showBetaOffNotice = false
                                    })
                                    // the settings file was damaged and rebuilt (once)
                                    "settings_reset" -> ai.antigem.ui.components.SettingsResetNoticeDialog(onDismiss = {
                                        prefsForNotices.dismissSettingsResetNotice()
                                    })
                                    // a newer version of the community language on screen
                                    "language" -> languageUpdateOffer?.let { offer ->
                                        ai.antigem.ui.updater.LanguageUpdateDialog(
                                            offer = offer,
                                            onNotNow = { ai.antigem.i18n.LanguageUpdateCheck.notNow(this@MainActivity) },
                                            onDone = { ai.antigem.i18n.LanguageUpdateCheck.clear() }
                                        )
                                    }
                                    "security" -> ai.antigem.ui.onboarding.SecurityReviewDialog(
                                        onComplete = {
                                            answeredNotices = answeredNotices + "security"
                                            noticeScope.launch { prefsForNotices.setHasCompletedSecurityReview(true) }
                                        }
                                    )
                                    // the separate Terminal icon became opt-in: asked again once, "hidden" preselected
                                    "terminal_icon" -> ai.antigem.ui.onboarding.TerminalLauncherOnboardingDialog(
                                        initialEnabled = remember { ai.antigem.data.preferences.TerminalLauncherManager.isLauncherEnabled(this@MainActivity) },
                                        initialStyle = remember(savedLauncherStyle) {
                                            ai.antigem.data.preferences.TerminalLauncherManager.getLauncherStyle(this@MainActivity, savedLauncherStyle)
                                        },
                                        onConfirm = { enabled, style ->
                                            answeredNotices = answeredNotices + "terminal_icon"
                                            noticeScope.launch {
                                                prefsForNotices.setTerminalLauncherEnabled(enabled)
                                                prefsForNotices.setTerminalLauncherStyle(style)
                                                prefsForNotices.setHasSeenTerminalLauncherOnboarding(true)
                                                ai.antigem.data.preferences.TerminalLauncherManager.applyLauncherSetting(this@MainActivity, enabled, style)
                                            }
                                        },
                                        onDismiss = {
                                            answeredNotices = answeredNotices + "terminal_icon"
                                            noticeScope.launch { prefsForNotices.setHasSeenTerminalLauncherOnboarding(true) }
                                        }
                                    )
                                    else -> Unit
                                }
                            }
                            }
                        }
                    }
                    }
                    ai.antigem.ui.vscreen.VScreenOverlay()
                }
            }
            }
        }
        // Guards Android's copy/paste bar bug (crash in LocalFloatingToolbarPopup), see SafeActionModeLayout
        ai.antigem.ui.components.SafeActionModeLayout.wrapContent(this)
    }


    // A view the app does not own (e.g. one the system puts in the window) can leave state that
    // cannot be read back on recreate; drop the old view state instead of crashing. Compose
    // rememberSaveable state is restored separately (SavedStateRegistry), so it is not lost.
    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        try {
            super.onRestoreInstanceState(savedInstanceState)
        } catch (e: RuntimeException) {
            android.util.Log.w("MainActivity", "Skipped restoring view state", e)
        }
    }

    override fun onStart() {
        super.onStart()
        if (mainReady) ai.antigem.data.local.LocalServerManager.onChatVisible(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        if (!mainReady) return
        instanceRef = java.lang.ref.WeakReference(this)
        // the app text size was changed in the floating chat's Settings: start again with it
        if (ai.antigem.theme.AppFontScale.read(this) != appFontScaleSaved) {
            recreate()
            return
        }
        ai.antigem.data.service.AntiGemService.startForChatScreen(this)
        // the chroot's DNS: a network switch the callback missed while AntiGem was in the background (no root call when unchanged)
        val chroot = ai.antigem.data.local.chroot.ChrootManager
        if (chroot.isActiveNow()) chroot.scope.launch { chroot.refreshDns(applicationContext) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!mainReady) {
            // A launcher tap must not discard a pending file or share request.
            if (intent.action != Intent.ACTION_MAIN) setIntent(intent)
            return
        }
        handleIncomingFileIntent(intent)
        handleJarvisIntent(intent)
        handleVoiceCallIntent(intent)
        // the capture notification's tap: the Network page (also on a cold start, through the first page shown)
        if (ai.antigem.ui.netcap.NetFloating.handleIntent(intent)) chatViewModel.requestViewMode("NETWORK")
        if (ai.antigem.data.media.YouTubeMediaSessionManager.handleNotificationIntent(intent)) chatViewModel.requestViewMode("BROWSER")
        ai.antigem.data.homescreen.HomeRouter.handle(this, chatViewModel, intent)
    }

    /**
     * One time after the update that made the separate terminal icon opt-in: if the icon is on (most users only got it by
     * confirming the old first-launch dialog, which had it preselected), switch it off and show that dialog again with
     * "hidden" preselected, so people who really use it can turn it back on with one tap.
     */
    private fun resetTerminalLauncherOnce() {
        val prefs = chatViewModel.authPreferences
        if (!prefs.takeTerminalLauncherResetSync()) return
        val launcher = ai.antigem.data.preferences.TerminalLauncherManager
        if (!launcher.isLauncherEnabled(this)) return
        val previousStyle = launcher.getLauncherStyle(this)
        launcher.applyLauncherSetting(this, enabled = false, style = previousStyle)
        lifecycleScope.launch {
            prefs.setTerminalLauncherStyle(previousStyle)
            prefs.setTerminalLauncherEnabled(false)
            prefs.setHasSeenTerminalLauncherOnboarding(false)
        }
    }

    /**
     * The Jarvis Quick Settings tile opened the app: start listening once the window is in front. Only for an intent
     * the app signed: this screen is exported, and another app must not switch the microphone on.
     */
    private fun handleJarvisIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(ai.antigem.data.jarvis.JarvisTileService.EXTRA_TALK, false) != true) return
        intent.removeExtra(ai.antigem.data.jarvis.JarvisTileService.EXTRA_TALK)
        if (!ai.antigem.data.security.AppIntentKey.isTrusted(this, intent, ai.antigem.data.security.AppIntentKey.JARVIS_TALK)) return
        window.decorView.postDelayed({
            if (ai.antigem.data.jarvis.JarvisController.isAttached) ai.antigem.data.jarvis.JarvisController.startListening()
        }, 700)
    }

    /** The Voice call tile or shortcut opened the app: the chat screen starts the call once the server is up (signed only). */
    private fun handleVoiceCallIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(ai.antigem.data.voice.VoiceCallLauncher.EXTRA_START_CALL, false) != true) return
        intent.removeExtra(ai.antigem.data.voice.VoiceCallLauncher.EXTRA_START_CALL)
        if (!ai.antigem.data.security.AppIntentKey.isTrusted(this, intent, ai.antigem.data.security.AppIntentKey.VOICE_CALL)) return
        ai.antigem.data.voice.VoiceCallLauncher.requestStart()
    }

    private var incomingFileJob: kotlinx.coroutines.Job? = null

    /**
     * Files opened with or shared to AntiGem. Shared conversations (.antigem) import directly; everything else (one file,
     * many files, or plain text / code) asks first: open in the code editor, preview, or save to a folder.
     */
    private fun handleIncomingFileIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val share = ai.antigem.data.files.IncomingShare
        // links (OAuth callbacks, web pages) are not files
        val fileUris = share.urisOf(intent).filter { it.scheme == "content" || it.scheme == "file" }
        // another app can't make AntiGem open AntiGem's own private files (logins, keys, settings) for it
        val uris = fileUris.filter { ai.antigem.data.files.IncomingUriGuard.allowed(this, intent, it) }
        if (uris.size < fileUris.size) ai.antigem.data.files.IncomingUriGuard.toastRefused(this)
        if (fileUris.isNotEmpty() && uris.isEmpty()) return
        if (uris.isEmpty()) {
            if (action == Intent.ACTION_SEND) {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (!text.isNullOrBlank()) share.offer(listOf(share.textItem(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))))
            }
            return
        }
        incomingFileJob?.cancel()
        incomingFileJob = lifecycleScope.launch {
            val items = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                uris.map { share.describe(this@MainActivity, it, intent.type) }
            }
            if (items.size == 1) {
                val item = items.first()
                val lower = item.name.lowercase()
                if (lower.endsWith(".antigem")) {
                    chatViewModel.loadSharedConversationFromUri(this@MainActivity, item.uri!!, item.name)
                    return@launch
                }
                // a mini app package opened with / shared to "AntiGem" instead of "Mini app installer": install it
                if (lower.endsWith(".agapp") || intent.type == ai.antigem.data.miniapps.MiniAppSigning.MIME) {
                    val install = Intent(this@MainActivity, ai.antigem.ui.miniapps.MiniAppInstallActivity::class.java).setAction(Intent.ACTION_VIEW)
                        .setDataAndType(item.uri, ai.antigem.data.miniapps.MiniAppSigning.MIME).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    // a private uri got here only from AntiGem itself (checked above): the installer may open it too
                    if (ai.antigem.data.files.IncomingUriGuard.isAntiGemPrivate(this@MainActivity, item.uri!!)) ai.antigem.data.files.IncomingUriGuard.signOwn(this@MainActivity, install)
                    startActivity(install)
                    return@launch
                }
                // exported trajectories can arrive without the .antigem name: peek at the header
                val kind = item.kind
                if (kind == ai.antigem.data.files.FileKind.DATA || kind == ai.antigem.data.files.FileKind.TEXT ||
                    kind == ai.antigem.data.files.FileKind.BINARY
                ) {
                    val header = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            contentResolver.openInputStream(item.uri!!)?.bufferedReader(Charsets.UTF_8)?.use {
                                val chars = CharArray(150)
                                val read = it.read(chars, 0, chars.size)
                                if (read > 0) String(chars, 0, read) else ""
                            }.orEmpty()
                        }.getOrDefault("")
                    }
                    if (header.contains("\"antigem_trajectory\"")) {
                        chatViewModel.loadSharedConversationFromUri(this@MainActivity, item.uri!!, item.name)
                        return@launch
                    }
                }
            }
            share.offer(items)
        }
    }

    /** "Open in code editor" from the share dialog. */
    private fun openIncomingInEditor(item: ai.antigem.data.files.IncomingItem) {
        val uri = item.uri
        when {
            item.text != null -> {
                ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(
                    path = "shared-text:${System.currentTimeMillis()}/${item.name}",
                    name = item.name,
                    content = item.text,
                    isExternal = true
                )
                chatViewModel.requestViewMode("IDE")
            }
            // the IDE's image viewer reads a file path: keep a private copy for it
            item.kind == ai.antigem.data.files.FileKind.IMAGE && uri != null -> lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
                    val dest = java.io.File(dir, item.name)
                    contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(dest.absolutePath, item.name, "")
                        chatViewModel.requestViewMode("IDE")
                    }
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.ui.components.AppToastHelper.showToast(L.app.mainActivity.couldNotOpenName(item.name), ai.antigem.ui.components.ChatToastType.ERROR)
                    }
                }
            }
            uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
        }
    }
}
