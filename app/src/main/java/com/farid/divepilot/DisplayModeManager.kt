package com.farid.divepilot

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.display.DisplayManager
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

/**
 * Pure JVM-testable decision engine for secondary display & Galaxy A07 DeX hijack fallback.
 */
object DisplayModePolicy {
    const val DEX_FALLBACK_MESSAGE_BN =
        "Galaxy A07-এ DeX বা secondary display hijack ধরা পড়েছে — নিরাপদে PiP mode-এ ফিরে আসা হয়েছে। Overlay সরাতে: Developer options → Simulate secondary displays → None করুন।"

    const val DEVELOPER_OPTIONS_GUIDE_EN =
        "Disconnect any TV or cast. In Developer options, choose Simulate secondary displays and select a single 720p screen to try Background mode. To remove a stuck overlay, set Simulate secondary displays → None."

    const val SIMULATE_SECONDARY_DISPLAYS_RESET_BN =
        "অতিরিক্ত overlay সরাতে: Settings → Developer options → Simulate secondary displays → None নির্বাচন করুন।"

    data class ModeResolution(
        val effectiveMode: WorkDisplayMode,
        val fellBackFromBackground: Boolean,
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
                noticeBn = DEX_FALLBACK_MESSAGE_BN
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

    /** True when a display name/flags look like a Samsung DeX or hijacked desktop display. */
    fun looksLikeDexDisplayName(displayName: String): Boolean {
        val low = displayName.lowercase()
        return "dex" in low || "desktop" in low || "smart view" in low || "wireless" in low
    }
}

data class DisplayModeSnapshot(
    val selectedMode: WorkDisplayMode = DisplayModePolicy.defaultMode(),
    val effectiveMode: WorkDisplayMode = DisplayModePolicy.defaultMode(),
    val secondaryDisplayCount: Int = 0,
    val dexDetected: Boolean = false,
    val paused: Boolean = false,
    val noticeBn: String? = null,
    val renderEpoch: Int = 0
)

/**
 * Runtime manager tracking display mode, secondary/simulated display presence,
 * Galaxy A07 DeX hijack checks, PiP pause state, and foreground re-render epochs.
 */
object DisplayModeManager {
    private const val PREFS = "divepilot_display_mode"
    private const val KEY_MODE = "selected_mode"

    private val _state = MutableStateFlow(DisplayModeSnapshot())
    val state: StateFlow<DisplayModeSnapshot> = _state.asStateFlow()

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
        val (secondaryCount, dexActive) = inspectDisplays(context)
        val resolution = DisplayModePolicy.resolve(
            requested = mode,
            isDexActive = dexActive,
            hasSecondaryDisplay = secondaryCount > 0,
            virtualDisplayFailed = virtualDisplayFailed
        )
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.name)
            .apply()

        _state.update {
            it.copy(
                selectedMode = mode,
                effectiveMode = resolution.effectiveMode,
                secondaryDisplayCount = secondaryCount,
                dexDetected = dexActive,
                noticeBn = resolution.noticeBn
            )
        }
        return resolution
    }

    fun refreshHardware(context: Context, mode: WorkDisplayMode = _state.value.selectedMode) {
        val (secondaryCount, dexActive) = inspectDisplays(context)
        val resolution = if (mode == WorkDisplayMode.BACKGROUND && dexActive) {
            DisplayModePolicy.resolve(mode, isDexActive = true, hasSecondaryDisplay = secondaryCount > 0)
        } else {
            DisplayModePolicy.ModeResolution(
                effectiveMode = if (mode == WorkDisplayMode.BACKGROUND && secondaryCount == 0) WorkDisplayMode.PIP else mode,
                fellBackFromBackground = false,
                noticeBn = _state.value.noticeBn
            )
        }
        _state.update {
            it.copy(
                selectedMode = mode,
                effectiveMode = resolution.effectiveMode,
                secondaryDisplayCount = secondaryCount,
                dexDetected = dexActive,
                noticeBn = resolution.noticeBn
            )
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

    private fun inspectDisplays(context: Context): Pair<Int, Boolean> {
        var secondaryCount = 0
        var dexActive = false
        try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val displays = dm?.displays.orEmpty()
            for (d in displays) {
                if (d.displayId != Display.DEFAULT_DISPLAY) {
                    secondaryCount++
                    if (DisplayModePolicy.looksLikeDexDisplayName(d.name.orEmpty())) {
                        dexActive = true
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

        return secondaryCount to dexActive
    }
}
