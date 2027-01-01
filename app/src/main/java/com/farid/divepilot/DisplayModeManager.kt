package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Three Freedive-style execution display modes.
 * Default is ON_SCREEN (safest on Galaxy A07 4GB; avoids accidental DeX/overlay hijack).
 */
enum class WorkDisplayMode(val label: String, val subtitle: String) {
    ON_SCREEN("On my screen", "Watch DivePilot work on this screen"),
    PIP("PiP", "Small floating window with live status, Pause & STOP"),
    BACKGROUND("Background", "Separate secondary/virtual display (with A07 DeX fallback)")
}

enum class SecondaryDisplayKind {
    DEX_OR_DESKTOP,
    SIMULATED_OVERLAY,
    PHYSICAL_SECONDARY
}

data class DisplayInfoSpec(
    val displayId: Int,
    val name: String,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val flags: Int = 0
)

enum class PipActionKind {
    VOICE, CHAT, PAUSE, STOP
}

/** Pure JVM-testable PiP RemoteAction ordering helper. */
object PipActionPolicy {
    /**
     * Target order: Voice, Chat, Pause, STOP.
     * On compact Android devices capped at 3 PiP actions, keep Voice, Pause, and STOP
     * so the system never silently drops Pause or STOP.
     */
    fun buildActionOrder(maxActions: Int = 4): List<PipActionKind> = when {
        maxActions >= 4 -> listOf(
            PipActionKind.VOICE,
            PipActionKind.CHAT,
            PipActionKind.PAUSE,
            PipActionKind.STOP
        )
        maxActions == 3 -> listOf(
            PipActionKind.VOICE,
            PipActionKind.PAUSE,
            PipActionKind.STOP
        )
        maxActions == 2 -> listOf(PipActionKind.PAUSE, PipActionKind.STOP)
        else -> listOf(PipActionKind.STOP)
    }

    fun pauseLabel(paused: Boolean): String = if (paused) "Resume" else "Pause"
    fun pauseDescription(paused: Boolean): String = if (paused) "Resume DivePilot" else "Pause DivePilot"
}

/** Pure JVM-testable rule for the always-visible red STOP overlay on the main display. */
object BackgroundStopOverlayPolicy {
    fun shouldShowMainScreenStopOverlay(
        taskRunning: Boolean,
        targetDisplayId: Int,
        stealthExecution: Boolean
    ): Boolean {
        // In Background mode on a secondary display, the main screen STOP overlay
        // must ALWAYS stay visible — even if stealth mode is enabled.
        val _ignored = stealthExecution
        return taskRunning && targetDisplayId != Display.DEFAULT_DISPLAY
    }
}

/**
 * Pure JVM-testable decision engine for secondary display & Galaxy A07 DeX hijack fallback.
 */
object DisplayModePolicy {
    const val DEX_FALLBACK_MESSAGE_BN =
        "Galaxy A07-এ DeX বা secondary display hijack ধরা পড়েছে — নিরাপদে PiP mode-এ ফিরে আসা হয়েছে। Overlay সরাতে: Developer options → Simulate secondary displays → None করুন।"

    const val SIMULATE_SECONDARY_DISPLAYS_RESET_BN =
        "অতিরিক্ত overlay সরাতে: Settings → Developer options → Simulate secondary displays → None নির্বাচন করুন।"

    const val DISPLAY_REMOVED_FALLBACK_BN =
        "Secondary display বন্ধ বা সরিয়ে ফেলা হয়েছে — কাজ থামিয়ে নিরাপদে PiP mode-এ ফিরে আসা হয়েছে। $SIMULATE_SECONDARY_DISPLAYS_RESET_BN"

    const val SECONDARY_LAUNCH_FAILED_BN =
        "Secondary display-তে অ্যাপ খোলা যায়নি — নিরাপদে PiP mode-এ ফিরে আসা হয়েছে। $SIMULATE_SECONDARY_DISPLAYS_RESET_BN"

    const val API_UNSUPPORTED_FALLBACK_BN =
        "এই Android সংস্করণে আলাদা display-তে কাজ চালানো যায় না (Android 11+ প্রয়োজন) — PiP mode চালু করা হয়েছে।"

    const val DEVELOPER_OPTIONS_GUIDE_EN =
        "Disconnect any TV or cast. In Developer options, choose Simulate secondary displays and select a single 720p screen to try Background mode. To remove a stuck overlay, set Simulate secondary displays → None."

    data class ModeResolution(
        val effectiveMode: WorkDisplayMode,
        val fellBackFromBackground: Boolean,
        val noticeBn: String? = null
    )

    data class RuntimeDisplayDecision(
        val effectiveMode: WorkDisplayMode,
        val activeSecondaryDisplayId: Int,
        val fellBackFromBackground: Boolean,
        val shouldStopTask: Boolean,
        val shouldEnterPip: Boolean,
        val noticeBn: String? = null
    )

    fun defaultMode(): WorkDisplayMode = WorkDisplayMode.ON_SCREEN

    /**
     * Resolve requested mode safely.
     * On Galaxy A07 / Samsung devices where DeX desktop mode hijacks a secondary display,
     * or when no secondary display is available/fails to bind, automatically fall back to PIP
     * and inform the user in Bengali.
     */
    fun resolve(
        requested: WorkDisplayMode,
        isDexActive: Boolean,
        hasSecondaryDisplay: Boolean,
        virtualDisplayFailed: Boolean = false
    ): ModeResolution {
        if (requested != WorkDisplayMode.BACKGROUND) {
            return ModeResolution(effectiveMode = requested, fellBackFromBackground = false)
        }
        if (isDexActive || virtualDisplayFailed) {
            return ModeResolution(
                effectiveMode = WorkDisplayMode.PIP,
                fellBackFromBackground = true,
                noticeBn = if (virtualDisplayFailed && !isDexActive) SECONDARY_LAUNCH_FAILED_BN else DEX_FALLBACK_MESSAGE_BN
            )
        }
        if (!hasSecondaryDisplay) {
            return ModeResolution(
                effectiveMode = WorkDisplayMode.PIP,
                fellBackFromBackground = true,
                noticeBn = "কোনো secondary display পাওয়া যায়নি — PiP mode চালু করা হয়েছে। $SIMULATE_SECONDARY_DISPLAYS_RESET_BN"
            )
        }
        return ModeResolution(effectiveMode = WorkDisplayMode.BACKGROUND, fellBackFromBackground = false)
    }

    /** True when a display name looks like a Samsung DeX, desktop, smart view, or wireless cast display. */
    fun looksLikeDexDisplayName(displayName: String): Boolean {
        val low = displayName.lowercase()
        return "dex" in low || "desktop" in low || "smart view" in low || "wireless" in low
    }

    /**
     * True when a display name looks like Android Developer Options' simulated overlay display
     * (e.g. "Overlay #1: 1280x720" or "Simulated Display 720p"), and NOT DeX/desktop/smart view/wireless.
     */
    fun isSimulatedOverlayDisplayName(displayName: String): Boolean {
        if (looksLikeDexDisplayName(displayName)) return false
        val low = displayName.lowercase()
        return "overlay" in low || "simulated" in low
    }

    fun classifySecondaryDisplay(displayName: String): SecondaryDisplayKind = when {
        looksLikeDexDisplayName(displayName) -> SecondaryDisplayKind.DEX_OR_DESKTOP
        isSimulatedOverlayDisplayName(displayName) -> SecondaryDisplayKind.SIMULATED_OVERLAY
        else -> SecondaryDisplayKind.PHYSICAL_SECONDARY
    }

    /** True when ActivityOptions.setLaunchDisplayId(displayId) should be attached (API 26+). */
    fun shouldAttachLaunchDisplayId(displayId: Int, sdkInt: Int): Boolean =
        displayId != Display.DEFAULT_DISPLAY && displayId > 0 && sdkInt >= Build.VERSION_CODES.O

    /** True when full display-isolated Accessibility capture/gesture/window reading is supported (API 30+). */
    fun supportsIsolatedSecondaryExecution(sdkInt: Int): Boolean =
        sdkInt >= Build.VERSION_CODES.R

    /**
     * Pick the target secondary displayId for Background mode.
     * Rejects DeX/desktop/smart view/wireless displays and returns null if none is usable.
     */
    fun selectLaunchDisplayId(
        displays: List<DisplayInfoSpec>,
        isDexActive: Boolean,
        requested: WorkDisplayMode,
        sdkInt: Int = Build.VERSION_CODES.R
    ): Int? {
        if (requested != WorkDisplayMode.BACKGROUND || isDexActive) return null
        if (!supportsIsolatedSecondaryExecution(sdkInt)) return null
        val usable = displays.filter {
            it.displayId != Display.DEFAULT_DISPLAY &&
                it.displayId > 0 &&
                classifySecondaryDisplay(it.name) != SecondaryDisplayKind.DEX_OR_DESKTOP
        }
        if (usable.isEmpty()) return null
        // Prefer simulated overlay if explicitly configured in Developer options, else first physical secondary.
        val overlay = usable.firstOrNull { classifySecondaryDisplay(it.name) == SecondaryDisplayKind.SIMULATED_OVERLAY }
        return (overlay ?: usable.first()).displayId
    }

    /**
     * Decide how to react when DisplayManager reports a display added/changed/removed at runtime.
     */
    fun evaluateRuntimeChange(
        previousMode: WorkDisplayMode,
        activeDisplayId: Int,
        displays: List<DisplayInfoSpec>,
        isDexActive: Boolean,
        taskRunning: Boolean,
        sdkInt: Int = Build.VERSION_CODES.R
    ): RuntimeDisplayDecision {
        val trackingBackground = previousMode == WorkDisplayMode.BACKGROUND ||
            activeDisplayId != Display.DEFAULT_DISPLAY
        if (!trackingBackground) {
            return RuntimeDisplayDecision(
                effectiveMode = previousMode,
                activeSecondaryDisplayId = Display.DEFAULT_DISPLAY,
                fellBackFromBackground = false,
                shouldStopTask = false,
                shouldEnterPip = false
            )
        }
        if (isDexActive) {
            return RuntimeDisplayDecision(
                effectiveMode = WorkDisplayMode.PIP,
                activeSecondaryDisplayId = Display.DEFAULT_DISPLAY,
                fellBackFromBackground = true,
                shouldStopTask = taskRunning,
                shouldEnterPip = true,
                noticeBn = DEX_FALLBACK_MESSAGE_BN
            )
        }
        if (!supportsIsolatedSecondaryExecution(sdkInt)) {
            return RuntimeDisplayDecision(
                effectiveMode = WorkDisplayMode.PIP,
                activeSecondaryDisplayId = Display.DEFAULT_DISPLAY,
                fellBackFromBackground = true,
                shouldStopTask = taskRunning,
                shouldEnterPip = true,
                noticeBn = API_UNSUPPORTED_FALLBACK_BN
            )
        }
        val activeStillPresent = activeDisplayId != Display.DEFAULT_DISPLAY &&
            displays.any {
                it.displayId == activeDisplayId &&
                    classifySecondaryDisplay(it.name) != SecondaryDisplayKind.DEX_OR_DESKTOP
            }
        if (activeStillPresent) {
            return RuntimeDisplayDecision(
                effectiveMode = WorkDisplayMode.BACKGROUND,
                activeSecondaryDisplayId = activeDisplayId,
                fellBackFromBackground = false,
                shouldStopTask = false,
                shouldEnterPip = false
            )
        }
        val fallbackCandidate = selectLaunchDisplayId(displays, isDexActive = false, requested = WorkDisplayMode.BACKGROUND, sdkInt = sdkInt)
        if (activeDisplayId == Display.DEFAULT_DISPLAY && fallbackCandidate != null && !taskRunning) {
            return RuntimeDisplayDecision(
                effectiveMode = WorkDisplayMode.BACKGROUND,
                activeSecondaryDisplayId = fallbackCandidate,
                fellBackFromBackground = false,
                shouldStopTask = false,
                shouldEnterPip = false
            )
        }
        return RuntimeDisplayDecision(
            effectiveMode = WorkDisplayMode.PIP,
            activeSecondaryDisplayId = Display.DEFAULT_DISPLAY,
            fellBackFromBackground = true,
            shouldStopTask = taskRunning,
            shouldEnterPip = true,
            noticeBn = DISPLAY_REMOVED_FALLBACK_BN
        )
    }
}

data class DisplayModeSnapshot(
    val selectedMode: WorkDisplayMode = DisplayModePolicy.defaultMode(),
    val effectiveMode: WorkDisplayMode = DisplayModePolicy.defaultMode(),
    val secondaryDisplayCount: Int = 0,
    val activeSecondaryDisplayId: Int = Display.DEFAULT_DISPLAY,
    val simulatedOverlayDetected: Boolean = false,
    val dexDetected: Boolean = false,
    val paused: Boolean = false,
    val noticeBn: String? = null,
    val renderEpoch: Int = 0
)

/**
 * Runtime manager tracking display mode, secondary/simulated display presence,
 * Galaxy A07 DeX hijack checks, real-time DisplayListener callbacks, PiP pause state,
 * and foreground re-render epochs.
 */
object DisplayModeManager {
    private const val PREFS = "divepilot_display_mode"
    private const val KEY_MODE = "selected_mode"

    private val _state = MutableStateFlow(DisplayModeSnapshot())
    val state: StateFlow<DisplayModeSnapshot> = _state.asStateFlow()

    @Volatile private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var listenerAppCtx: Context? = null
    @Volatile private var onBackgroundInvalidated: ((String) -> Unit)? = null
    @Volatile private var isTaskRunningProvider: () -> Boolean = { false }

    private data class DisplayInspection(
        val specs: List<DisplayInfoSpec>,
        val secondaryCount: Int,
        val simulatedOverlayDetected: Boolean,
        val dexActive: Boolean
    )

    fun activeSecondaryDisplayId(): Int = _state.value.activeSecondaryDisplayId

    fun load(context: Context): WorkDisplayMode {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, WorkDisplayMode.ON_SCREEN.name)
        val parsed = WorkDisplayMode.entries.firstOrNull { it.name == raw }
            ?: DisplayModePolicy.defaultMode()
        refreshHardware(context, parsed)
        return _state.value.effectiveMode
    }

    fun selectMode(context: Context, mode: WorkDisplayMode, virtualDisplayFailed: Boolean = false): DisplayModePolicy.ModeResolution {
        val info = inspectDisplays(context)
        val sdkInt = Build.VERSION.SDK_INT
        val launchId = DisplayModePolicy.selectLaunchDisplayId(
            displays = info.specs,
            isDexActive = info.dexActive,
            requested = mode,
            sdkInt = sdkInt
        )
        val resolution = if (mode == WorkDisplayMode.BACKGROUND &&
            !info.dexActive &&
            !virtualDisplayFailed &&
            info.secondaryCount > 0 &&
            !DisplayModePolicy.supportsIsolatedSecondaryExecution(sdkInt)
        ) {
            DisplayModePolicy.ModeResolution(
                effectiveMode = WorkDisplayMode.PIP,
                fellBackFromBackground = true,
                noticeBn = DisplayModePolicy.API_UNSUPPORTED_FALLBACK_BN
            )
        } else {
            DisplayModePolicy.resolve(
                requested = mode,
                isDexActive = info.dexActive,
                hasSecondaryDisplay = launchId != null,
                virtualDisplayFailed = virtualDisplayFailed
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.name)
            .apply()

        _state.update {
            it.copy(
                selectedMode = mode,
                effectiveMode = resolution.effectiveMode,
                secondaryDisplayCount = info.secondaryCount,
                activeSecondaryDisplayId = if (resolution.effectiveMode == WorkDisplayMode.BACKGROUND) {
                    launchId ?: Display.DEFAULT_DISPLAY
                } else {
                    Display.DEFAULT_DISPLAY
                },
                simulatedOverlayDetected = info.simulatedOverlayDetected,
                dexDetected = info.dexActive,
                noticeBn = resolution.noticeBn
            )
        }
        return resolution
    }

    fun fallbackToPip(noticeBn: String) {
        _state.update {
            it.copy(
                effectiveMode = WorkDisplayMode.PIP,
                activeSecondaryDisplayId = Display.DEFAULT_DISPLAY,
                noticeBn = noticeBn
            )
        }
    }

    fun refreshHardware(context: Context, mode: WorkDisplayMode = _state.value.selectedMode) {
        val info = inspectDisplays(context)
        val sdkInt = Build.VERSION.SDK_INT
        val prevActiveId = _state.value.activeSecondaryDisplayId
        val launchId = DisplayModePolicy.selectLaunchDisplayId(
            displays = info.specs,
            isDexActive = info.dexActive,
            requested = mode,
            sdkInt = sdkInt
        )
        val keepExisting = prevActiveId != Display.DEFAULT_DISPLAY &&
            info.specs.any {
                it.displayId == prevActiveId &&
                    DisplayModePolicy.classifySecondaryDisplay(it.name) != SecondaryDisplayKind.DEX_OR_DESKTOP
            } &&
            !info.dexActive &&
            mode == WorkDisplayMode.BACKGROUND &&
            DisplayModePolicy.supportsIsolatedSecondaryExecution(sdkInt)

        val resolvedActiveId = when {
            keepExisting -> prevActiveId
            launchId != null -> launchId
            else -> Display.DEFAULT_DISPLAY
        }
        val resolution = if (mode == WorkDisplayMode.BACKGROUND &&
            !info.dexActive &&
            info.secondaryCount > 0 &&
            !DisplayModePolicy.supportsIsolatedSecondaryExecution(sdkInt)
        ) {
            DisplayModePolicy.ModeResolution(
                effectiveMode = WorkDisplayMode.PIP,
                fellBackFromBackground = true,
                noticeBn = DisplayModePolicy.API_UNSUPPORTED_FALLBACK_BN
            )
        } else {
            DisplayModePolicy.resolve(
                requested = mode,
                isDexActive = info.dexActive,
                hasSecondaryDisplay = resolvedActiveId != Display.DEFAULT_DISPLAY
            )
        }
        _state.update {
            it.copy(
                selectedMode = mode,
                effectiveMode = resolution.effectiveMode,
                secondaryDisplayCount = info.secondaryCount,
                activeSecondaryDisplayId = if (resolution.effectiveMode == WorkDisplayMode.BACKGROUND) {
                    resolvedActiveId
                } else {
                    Display.DEFAULT_DISPLAY
                },
                simulatedOverlayDetected = info.simulatedOverlayDetected,
                dexDetected = info.dexActive,
                noticeBn = resolution.noticeBn ?: it.noticeBn
            )
        }
    }

    /**
     * Register a real-time DisplayManager.DisplayListener using applicationContext (no Activity leak).
     * Immediately falls back to PiP and invokes [onInvalidated] if the active secondary display
     * is removed or DeX/desktop/smart view/wireless appears during a Background session.
     */
    fun registerDisplayListener(
        context: Context,
        isTaskRunning: () -> Boolean,
        onInvalidated: (noticeBn: String) -> Unit
    ) {
        val appCtx = context.applicationContext
        isTaskRunningProvider = isTaskRunning
        onBackgroundInvalidated = onInvalidated
        listenerAppCtx = appCtx
        if (displayListener != null) return
        val dm = appCtx.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = handleDisplayEvent(appCtx)
            override fun onDisplayRemoved(displayId: Int) = handleDisplayEvent(appCtx)
            override fun onDisplayChanged(displayId: Int) = handleDisplayEvent(appCtx)
        }
        try {
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            displayListener = listener
        } catch (_: Exception) {
            displayListener = null
        }
    }

    /** Clear Activity-capturing callbacks safely; optionally unregister the underlying listener. */
    fun detachCallbacks(unregister: Boolean = false) {
        onBackgroundInvalidated = null
        isTaskRunningProvider = { false }
        if (unregister) unregisterDisplayListener()
    }

    fun unregisterDisplayListener(context: Context? = null) {
        val listener = displayListener ?: return
        val appCtx = context?.applicationContext ?: listenerAppCtx
        try {
            appCtx?.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener)
        } catch (_: Exception) {}
        displayListener = null
    }

    private fun handleDisplayEvent(appCtx: Context) {
        val info = inspectDisplays(appCtx)
        val snap = _state.value
        val decision = DisplayModePolicy.evaluateRuntimeChange(
            previousMode = snap.effectiveMode,
            activeDisplayId = snap.activeSecondaryDisplayId,
            displays = info.specs,
            isDexActive = info.dexActive,
            taskRunning = isTaskRunningProvider(),
            sdkInt = Build.VERSION.SDK_INT
        )
        _state.update {
            it.copy(
                effectiveMode = decision.effectiveMode,
                secondaryDisplayCount = info.secondaryCount,
                activeSecondaryDisplayId = decision.activeSecondaryDisplayId,
                simulatedOverlayDetected = info.simulatedOverlayDetected,
                dexDetected = info.dexActive,
                noticeBn = decision.noticeBn ?: it.noticeBn
            )
        }
        if (decision.fellBackFromBackground) {
            val notice = decision.noticeBn ?: DisplayModePolicy.DISPLAY_REMOVED_FALLBACK_BN
            onBackgroundInvalidated?.invoke(notice)
        }
    }

    fun clearNotice() {
        _state.update { it.copy(noticeBn = null) }
    }

    fun setPaused(paused: Boolean) {
        _state.update { it.copy(paused = paused) }
    }

    fun togglePaused(): Boolean {
        var next = false
        _state.update {
            next = !it.paused
            it.copy(paused = next)
        }
        return next
    }

    /** Bump renderEpoch after exiting PiP so Compose cleanly re-renders without a black frame. */
    fun notifyReturnedFromPip() {
        _state.update { it.copy(renderEpoch = it.renderEpoch + 1) }
    }

    fun openDeveloperOptions(context: Context): Boolean {
        return try {
            context.startActivity(
                Intent(AndroidSettings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun inspectDisplays(context: Context): DisplayInspection {
        val specs = ArrayList<DisplayInfoSpec>()
        var secondaryCount = 0
        var simulatedOverlayDetected = false
        var dexActive = false
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val displays = dm?.displays.orEmpty()
            for (d in displays) {
                val id = d.displayId
                val name = d.name.orEmpty()
                val metrics = android.util.DisplayMetrics()
                try { @Suppress("DEPRECATION") d.getRealMetrics(metrics) } catch (_: Exception) {}
                specs.add(
                    DisplayInfoSpec(
                        displayId = id,
                        name = name,
                        widthPx = metrics.widthPixels,
                        heightPx = metrics.heightPixels,
                        flags = d.flags
                    )
                )
                if (id != Display.DEFAULT_DISPLAY) {
                    secondaryCount++
                    when (DisplayModePolicy.classifySecondaryDisplay(name)) {
                        SecondaryDisplayKind.DEX_OR_DESKTOP -> dexActive = true
                        SecondaryDisplayKind.SIMULATED_OVERLAY -> simulatedOverlayDetected = true
                        SecondaryDisplayKind.PHYSICAL_SECONDARY -> Unit
                    }
                }
            }
        } catch (_: Exception) {}

        // Detect Samsung DeX desktop UI mode without hard dependency on hidden SDKs.
        try {
            val config = context.resources.configuration
            if ((config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK) {
                dexActive = true
            }
            val field = config.javaClass.getField("semDesktopModeEnabled")
            if (field.getInt(config) == 1) {
                dexActive = true
            }
        } catch (_: Exception) {}

        return DisplayInspection(
            specs = specs,
            secondaryCount = secondaryCount,
            simulatedOverlayDetected = simulatedOverlayDetected,
            dexActive = dexActive
        )
    }
}
