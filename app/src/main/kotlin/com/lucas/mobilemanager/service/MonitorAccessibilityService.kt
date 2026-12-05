package com.lucas.mobilemanager.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.lucas.mobilemanager.BuildConfig
import com.lucas.mobilemanager.MainActivity
import com.lucas.mobilemanager.R
import com.lucas.mobilemanager.block.BlockActivity
import com.lucas.mobilemanager.block.BlockScreenArgs
import com.lucas.mobilemanager.diagnostic.DiagnosticOverlay
import com.lucas.mobilemanager.diagnostic.DiagnosticStore
import com.lucas.mobilemanager.domain.foreground.ForegroundTracker
import com.lucas.mobilemanager.domain.foreground.HomePanels
import com.lucas.mobilemanager.domain.model.StrictSession
import com.lucas.mobilemanager.domain.rules.Decision
import com.lucas.mobilemanager.domain.rules.EnforcementPolicy
import com.lucas.mobilemanager.domain.session.ProtectedScreenDetector
import com.lucas.mobilemanager.domain.time.TimeProvider
import com.lucas.mobilemanager.enforcement.EnforcementCoordinator
import com.lucas.mobilemanager.lock.AppLock
import com.lucas.mobilemanager.maintenance.AppMaintenance
import com.lucas.mobilemanager.ui.format.Formats
import com.lucas.mobilemanager.zones.ZoneDetectorStore
import com.lucas.mobilemanager.zones.ZoneEnforcer
import com.lucas.mobilemanager.zones.ZoneUsageRecorder
import dagger.hilt.android.AndroidEntryPoint
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Source de vérité de l'app au premier plan. Ne lit que le nom du package de la fenêtre,
 * jamais son contenu. Délègue la décision à [EnforcementCoordinator] et applique le blocage.
 */
@AndroidEntryPoint
class MonitorAccessibilityService : AccessibilityService() {

    @Inject lateinit var coordinator: EnforcementCoordinator
    @Inject lateinit var zoneDetectorStore: ZoneDetectorStore
    @Inject lateinit var diagnosticStore: DiagnosticStore
    @Inject lateinit var timeProvider: TimeProvider
    @Inject lateinit var zoneUsageRecorder: ZoneUsageRecorder
    @Inject lateinit var appLock: AppLock
    @Inject lateinit var appMaintenance: AppMaintenance
    @Inject lateinit var limitWarnings: com.lucas.mobilemanager.enforcement.LimitWarningNotifier
    @Inject lateinit var monitorHealth: com.lucas.mobilemanager.diagnostic.MonitorHealth
    @Inject lateinit var protectionTest: com.lucas.mobilemanager.diagnostic.ProtectionTestStore
    private lateinit var openingPause: com.lucas.mobilemanager.enforcement.OpeningPauseOverlay

    private lateinit var zoneEnforcer: ZoneEnforcer

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var receiverRegistered = false
    private lateinit var tracker: ForegroundTracker
    private var watchJob: Job? = null
    private var recoveryJob: Job? = null
    private var foregroundCheckJob: Job? = null
    private var lastBlockedPackage: String? = null
    private var lastBlockedAtMs = 0L
    private var protectedCheckJob: Job? = null
    private var lastProtectedToastAtMs = 0L

    /** Fenêtres qui se superposent à l'app sans la remplacer (volet de notifications, clavier). */
    private var overlayPackages: Set<String> = emptySet()

    /** Cache : une classe de fenêtre est-elle une activité de son package ? */
    private val activityCache = HashMap<ComponentName, Boolean>()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (BuildConfig.DEBUG) Log.d(TAG, "screen ${intent.action}")
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    foregroundCheckJob?.cancel()
                    recoveryJob?.cancel()
                    watchJob?.cancel()
                    protectedCheckJob?.cancel()
                    tracker.reset()
                    openingPause.reset()
                    zoneEnforcer.onForegroundChanged()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> resumeForegroundMonitoring()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        stopMonitoring()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        tracker = ForegroundTracker(selfPackage = packageName)
        openingPause = com.lucas.mobilemanager.enforcement.OpeningPauseOverlay(this, scope)
        com.lucas.mobilemanager.diagnostic.ProtectionTestRunner.configure(this)
        val testRunner = com.lucas.mobilemanager.diagnostic.ProtectionTestRunner(this, protectionTest, zoneDetectorStore, coordinator)
        zoneEnforcer = ZoneEnforcer(this, scope, coordinator, zoneDetectorStore, timeProvider, zoneUsageRecorder,
            ::block, limitWarnings, protectionTest, testRunner::raiseOverlay)
        testRunner.start(scope)
        scope.launch {
            diagnosticStore.overlayEnabled.collect { enabled -> setDiagnosticOverlay(enabled) }
        }
        scope.launch {
            // Le chargement initial des détecteurs peut finir après le premier événement d'app.
            zoneDetectorStore.detectors.collect {
                if (canMonitor() && !openingPause.isShowing) tracker.current?.takeIf { it != packageName }?.let(zoneEnforcer::recheck)
            }
        }
        scope.launch {
            coordinator.modeChanges.collect {
                openingPause.reset()
                watchJob?.cancel()
                protectedCheckJob?.cancel()
                zoneEnforcer.onForegroundChanged()
                if (canMonitor()) recoverForeground()
            }
        }
        scope.launch {
            coordinator.preferenceChanges.collect {
                openingPause.reset()
                watchJob?.cancel()
                zoneEnforcer.onForegroundChanged()
                if (canMonitor()) recoverForeground()
            }
        }
        scope.launch {
            coordinator.goalChanges.collect {
                openingPause.reset()
                watchJob?.cancel()
                zoneEnforcer.onForegroundChanged()
                if (canMonitor()) recoverForeground()
            }
        }
        overlayPackages = buildSet {
            add(SYSTEM_UI)
            getSystemService(InputMethodManager::class.java)?.inputMethodList?.forEach { add(it.packageName) }
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            // USER_PRESENT peut venir de SystemUI (UID distinct du système). Les trois
            // actions du filtre sont des broadcasts protégés, non émissibles par une app tierce.
            ContextCompat.RECEIVER_EXPORTED,
        )
        receiverRegistered = true
        monitorHealth.connected.value = true
        resumeForegroundMonitoring()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !receiverRegistered || !canMonitor()) return
        val eventPackage = event.packageName?.toString()
        protectionTest.event(eventPackage)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            appMaintenance.onWindowStateChanged(eventPackage, event.className?.toString(), event.windowId)
        }
        if (eventPackage != null && eventPackage in ProtectedScreenDetector.PROTECTED_PACKAGES) {
            scheduleProtectedScreenCheck(eventPackage)
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (event.windowChanges and FOREGROUND_WINDOW_CHANGES != 0) {
                recoverForeground(recheckCurrent = false)
                if (!openingPause.isShowing) zoneEnforcer.onEvent(eventPackage ?: SYSTEM_UI, windowChanged = true)
            }
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (eventPackage != null) {
                if (!openingPause.isShowing) zoneEnforcer.onEvent(eventPackage, windowChanged = false)
                if (tracker.current != eventPackage && eventPackage in zoneDetectorStore.detectors.value.packages) {
                    recoverForeground(recheckCurrent = false)
                }
            }
            return
        }
        val pkg = eventPackage
        val className = event.className?.toString()
        // Un écran d'app = une activité, hors panneaux intégrés au bureau (flux Google…).
        val isAppScreen = pkg != null && isActivity(pkg, className) && !HomePanels.isHomePanel(pkg, className)
        if (BuildConfig.DEBUG) Log.d(TAG, "window $pkg/$className appScreen=$isAppScreen")
        val change = tracker.onWindowStateChanged(
            packageName = pkg,
            isActivity = isAppScreen,
            overlayPackages = overlayPackages,
            recheckCurrent = true,
        )
        if (change != ForegroundTracker.Change.None) recoveryJob?.cancel()
        follow(change)
        if (change == ForegroundTracker.Change.None && eventPackage != null) {
            if (!openingPause.isShowing) zoneEnforcer.onEvent(eventPackage, windowChanged = true)
            // Certaines variantes d'app n'exposent pas une classe d'activité résoluble.
            // La fenêtre active est alors vérifiée avec les tentatives bornées habituelles.
            if (eventPackage in zoneDetectorStore.detectors.value.packages && tracker.current != eventPackage) {
                recoverForeground(recheckCurrent = false)
            }
        }
    }

    private fun canMonitor(): Boolean =
        getSystemService(PowerManager::class.java).isInteractive &&
            !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun resumeForegroundMonitoring() {
        recoverForeground()
        if (foregroundCheckJob?.isActive == true) return
        foregroundCheckJob = scope.launch {
            while (isActive) {
                delay(FOREGROUND_CHECK_INTERVAL_MS)
                if (canMonitor() && coordinator.blocksEnabledNow()) recoverForeground(recheckCurrent = false)
            }
        }
    }

    /** Reprend sur la fenêtre réelle, même si Android ne renvoie pas d'événement d'activité. */
    private fun recoverForeground(recheckCurrent: Boolean = true) {
        if (recheckCurrent) recoveryJob?.cancel()
        else if (recoveryJob?.isActive == true) return
        recoveryJob = scope.launch {
            // La fenêtre peut encore être celle du verrouillage, ou être absente pendant l'animation.
            repeat(RECOVERY_ATTEMPTS) {
                if (!canMonitor()) {
                    delay(RECOVERY_DELAY_MS)
                    return@repeat
                }
                try {
                    val root = activeApplicationRoot()
                    val pkg = root?.packageName?.toString()
                    if (pkg != null && pkg !in overlayPackages && !HomePanels.isHomePanel(pkg, root.className?.toString())) {
                        val change = tracker.onWindowStateChanged(pkg, isActivity = true, overlayPackages, recheckCurrent)
                        if (BuildConfig.DEBUG && change != ForegroundTracker.Change.None) {
                            Log.d(TAG, "recover foreground=$pkg attempt=${it + 1}")
                        }
                        follow(change)
                        if (pkg in ProtectedScreenDetector.PROTECTED_PACKAGES) scheduleProtectedScreenCheck(pkg)
                        return@launch
                    }
                } catch (error: RuntimeException) {
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Foreground window temporarily unavailable", error)
                }
                delay(RECOVERY_DELAY_MS)
            }
        }
    }

    private fun activeApplicationRoot(): AccessibilityNodeInfo? = rootInActiveWindow?.takeIf {
        // Une pause d'ouverture a sa propre fenêtre focalisable, distincte de l'activité suivie.
        val window = it.window
        window == null || window.type == AccessibilityWindowInfo.TYPE_APPLICATION
    }

    private fun follow(change: ForegroundTracker.Change) {
        when (change) {
            ForegroundTracker.Change.None -> Unit
            ForegroundTracker.Change.Self -> {
                openingPause.onForeground(packageName)
                watchJob?.cancel()
                zoneEnforcer.onForegroundChanged()
            }
            is ForegroundTracker.Change.App -> {
                openingPause.onForeground(change.packageName)
                if (!openingPause.isShowing) zoneEnforcer.recheck(change.packageName)
                watch(change.packageName)
            }
        }
    }

    /**
     * Vrai si la fenêtre est une activité de [pkg]. Le flux Google du bureau, les widgets et les
     * popups ouvrent des fenêtres qui n'en sont pas : ils ne doivent pas compter comme une app ouverte.
     */
    private fun isActivity(pkg: String, className: String?): Boolean {
        val component = ComponentName(pkg, className ?: return false)
        return activityCache.getOrPut(component) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getActivityInfo(component, 0)
                }
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }
    }

    /**
     * Pendant une session, ou tant que le code du proche verrouille l'app, referme les écrans des
     * Paramètres / de désinstallation qui affichent Mobile Manager (sinon couper le service
     * suffirait à tout contourner). Regroupe les rafales d'événements en une seule vérification.
     */
    private fun scheduleProtectedScreenCheck(pkg: String) {
        if (!coordinator.blocksEnabledNow()) return
        if (coordinator.runningSession() == null && !appLock.protectsSettingsNow()) return
        if (protectedCheckJob?.isActive == true) return
        protectedCheckJob = scope.launch {
            delay(PROTECTED_CHECK_DEBOUNCE_MS)
            if (!canMonitor() || !coordinator.blocksEnabledNow()) return@launch
            try {
                val root = rootInActiveWindow ?: return@launch
                if (root.packageName?.toString() != pkg) return@launch
                if (coordinator.runningSession() == null && appMaintenance.allowsWindow(pkg, root.windowId)) return@launch
                val labels = setOf(getString(R.string.app_name), getString(R.string.accessibility_service_label))
                val isProtected = withContext(Dispatchers.Default) {
                    ProtectedScreenDetector.shouldClose(pkg, visibleTexts(root), labels, protectionActive = true)
                }
                if (!isProtected || !canMonitor() || !coordinator.blocksEnabledNow()) return@launch
                val session = coordinator.runningSession()
                if (session == null && !appLock.protectsSettingsNow()) return@launch
                val current = rootInActiveWindow ?: return@launch
                if (session == null && appMaintenance.allowsWindow(pkg, current.windowId)) return@launch
                if (current.windowId == root.windowId && current.packageName?.toString() == pkg &&
                    performGlobalAction(GLOBAL_ACTION_BACK)) {
                    showProtectedToast(session)
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                Log.w(TAG, "Protected window temporarily unavailable", error)
            }
        }
    }

    /** Textes et descriptions visibles de l'écran (parcours borné de l'arbre d'accessibilité). */
    private fun visibleTexts(root: AccessibilityNodeInfo): Sequence<String> = sequence {
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_NODES_SCANNED) {
            val node = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            node.text?.let { yield(it.toString()) }
            node.contentDescription?.let { yield(it.toString()) }
            val remaining = MAX_NODES_SCANNED - visited - queue.size
            for (i in 0 until minOf(node.childCount, remaining)) node.getChild(i)?.let(queue::add)
        }
    }

    private fun showProtectedToast(session: StrictSession?) {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastProtectedToastAtMs < PROTECTED_TOAST_INTERVAL_MS) return
        lastProtectedToastAtMs = nowMs
        val text = if (session != null) {
            getString(R.string.protected_screen_closed, Formats.TIME.format(session.endsAt.atZone(ZoneId.systemDefault())))
        } else {
            getString(R.string.protected_screen_locked)
        }
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /** Évalue [pkg] maintenant, puis régulièrement tant qu'il reste au premier plan. */
    private fun watch(pkg: String) {
        watchJob?.cancel()
        watchJob = scope.launch {
            while (isActive) {
                val decision = try {
                    withContext(Dispatchers.Default) { coordinator.evaluate(pkg) }
                } catch (error: RuntimeException) {
                    if (error is CancellationException) throw error
                    Log.w(TAG, "App check interrupted; retrying", error)
                    delay(FOREGROUND_CHECK_INTERVAL_MS)
                    continue
                }
                if (tracker.current != pkg || !canMonitor()) return@launch
                when (decision) {
                    is Decision.Blocked -> {
                        if (block(pkg, decision)) return@launch
                        delay(FOREGROUND_CHECK_INTERVAL_MS)
                    }
                    is Decision.Allowed -> {
                        if (coordinator.isWhitelisted(pkg)) return@launch
                        limitWarnings.showIfNeeded(pkg, decision)
                        val preferences = coordinator.preferences.value
                        if (coordinator.blocksEnabledNow() && coordinator.temporaryRemainingNow(pkg) == null && preferences?.openingPauseEnabled == true && pkg in preferences.openingPausePackages) {
                            openingPause.show(pkg, preferences.openingPauseSeconds) {
                                if (canMonitor() && tracker.current == pkg) zoneEnforcer.recheck(pkg)
                            }
                            if (openingPause.isShowing) zoneEnforcer.onForegroundChanged()
                        }
                        val delay = EnforcementPolicy.nextCheckDelay(decision) ?: return@launch
                        delay(delay.toMillis())
                    }
                }
            }
        }
    }

    /**
     * Affiche l'écran de blocage par-dessus l'app. Pas de GLOBAL_ACTION_HOME ici : l'action est
     * asynchrone et l'accueil recouvrirait l'écran de blocage. C'est l'écran qui renvoie à l'accueil.
     */
    private fun block(pkg: String, decision: Decision.Blocked): Boolean {
        if (!canMonitor() || !coordinator.blocksEnabledNow() || tracker.current != pkg) return false
        try {
            if (activeApplicationRoot()?.packageName?.toString() != pkg) return false
            // Une app qui enchaîne deux écrans au démarrage peut repasser devant le blocage.
            startActivity(
                BlockScreenArgs(pkg, decision.reason, decision.until)
                    .toIntent(this, BlockActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (error: RuntimeException) {
            Log.w(TAG, "Block screen temporarily unavailable", error)
            return false
        }
        tracker.reset()
        openingPause.reset()
        zoneEnforcer.onForegroundChanged()
        // Mais un seul blocage compte dans le journal pour cette ouverture.
        val nowMs = SystemClock.elapsedRealtime()
        if (pkg == lastBlockedPackage && nowMs - lastBlockedAtMs < DUPLICATE_BLOCK_WINDOW_MS) return true
        lastBlockedPackage = pkg
        lastBlockedAtMs = nowMs
        scope.launch(Dispatchers.Default) { coordinator.recordBlock(pkg, decision) }
        return true
    }

    /** Bandeau du mode diagnostic : zone détectée en direct + bouton « Capturer ». */
    private fun setDiagnosticOverlay(enabled: Boolean) {
        if (enabled) {
            val overlay = zoneEnforcer.overlay ?: DiagnosticOverlay(this, ::captureForDiagnostic).also {
                zoneEnforcer.overlay = it
            }
            overlay.show()
        } else {
            zoneEnforcer.overlay?.hide()
            zoneEnforcer.overlay = null
        }
    }

    private fun captureForDiagnostic() {
        val capture = zoneEnforcer.capture() ?: return
        diagnosticStore.store(capture)
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_DIAGNOSTIC, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        stopMonitoring()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopMonitoring()
        super.onDestroy()
    }

    private fun stopMonitoring() {
        monitorHealth.connected.value = false
        if (receiverRegistered) {
            receiverRegistered = false
            unregisterReceiver(screenReceiver)
            openingPause.reset()
            zoneEnforcer.onForegroundChanged()
            zoneEnforcer.overlay?.hide()
        }
        scope.cancel()
    }

    private companion object {
        const val TAG = "MobileManager"
        const val SYSTEM_UI = "com.android.systemui"
        const val DUPLICATE_BLOCK_WINDOW_MS = 2_000L
        const val PROTECTED_CHECK_DEBOUNCE_MS = 150L
        const val PROTECTED_TOAST_INTERVAL_MS = 3_000L
        const val MAX_NODES_SCANNED = 500
        const val RECOVERY_ATTEMPTS = 8
        const val RECOVERY_DELAY_MS = 250L
        const val FOREGROUND_CHECK_INTERVAL_MS = 2_000L
        const val FOREGROUND_WINDOW_CHANGES = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
    }
}
