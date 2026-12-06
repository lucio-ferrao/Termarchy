package com.mrndtvndv.term.data.prefs

import com.mrndtvndv.term.ui.workspace.CursorTrailEffect
import com.mrndtvndv.term.ui.workspace.VisualEffectFrameRate
import com.termux.terminal.compose.WallpaperScaling

/** How the arrow joystick in the key bar turns a press into arrow keys. */
enum class ArrowJoystickMode { Swipe, Hold }

@Suppress("LongParameterList")
data class AppSettings(
    val theme: String,
    val amoledBlack: Boolean,
    /** Terminal font size in dp, so it keeps its size on a display with another density (an external monitor). */
    val fontSize: Float,
    val keyboardResizeDebounceMs: Int,
    val unconditionalSoftKeyboardOnTap: Boolean,
    val autoShowKeyboardOnTap: Boolean,
    val cursorTrail: CursorTrailEffect,
    val visualEffectFrameRate: VisualEffectFrameRate,
    val customFontName: String?,
    val useCustomFontForWholeUi: Boolean,
    val nativeLogcatLoggingEnabled: Boolean,
    val debugHudEnabled: Boolean,
    val animationsEnabled: Boolean,
    val arrowJoystickMode: ArrowJoystickMode,
    val overlayKeyBar: Boolean,
    val agentsSidebar: Boolean,
    /** Offer a shell on this device (the local terminal) next to the servers. */
    val localTerminal: Boolean,
    /** Serve the tablet display on the Wi-Fi: a browser there shows the sessions worked in before (TabletDisplay). */
    val tabletDisplay: Boolean = false,
    val overlayAgentsFab: Boolean,
    val keyBarLayout: KeyBarLayout,
    val wallpaperUri: String?,
    val wallpaperName: String?,
    val wallpaperEnabled: Boolean,
    val wallpaperOpacity: Float,
    val wallpaperScaling: WallpaperScaling,
    val wallpaperId: Long,
    /** The font size of the terminal floating over the one on screen, zoomed apart from it; null: the same. */
    val floatingFontSize: Float? = null,
)
