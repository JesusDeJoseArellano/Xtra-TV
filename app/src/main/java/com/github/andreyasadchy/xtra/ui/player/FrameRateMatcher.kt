package com.github.andreyasadchy.xtra.ui.player

import android.app.Activity
import android.os.Build
import kotlin.math.abs
import kotlin.math.round

/**
 * Switches the TV's refresh rate to one the stream's frame rate divides evenly (e.g. 50 Hz for
 * a 50 fps stream, 60 Hz for 30 or 60 fps), at the same resolution, so frames aren't shown for
 * uneven times (judder). Nothing changes if the current rate already fits or none fits.
 */
class FrameRateMatcher {

    /** Whether the display mode was changed, so it is given back when the player closes. */
    private var changed = false

    fun match(activity: Activity, frameRate: Float) {
        if (frameRate < MIN_FRAME_RATE) return
        val display = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay) ?: return
        val current = display.mode
        val sameSize = display.supportedModes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
        val rate = pickRefreshRate(current.refreshRate, sameSize.map { it.refreshRate }, frameRate) ?: return
        val mode = sameSize.first { it.refreshRate == rate }
        activity.window.attributes = activity.window.attributes.apply { preferredDisplayModeId = mode.modeId }
        changed = true
    }

    /** Gives the display mode back to the system. */
    fun reset(activity: Activity?) {
        if (!changed) return
        changed = false
        activity?.window?.let { window ->
            window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
        }
    }

    companion object {
        /** Below this, the reported frame rate isn't a real one (e.g. not known yet). */
        private const val MIN_FRAME_RATE = 10f

        /** Whether every frame is shown for the same whole number of refreshes. */
        fun fits(refreshRate: Float, frameRate: Float): Boolean {
            val multiple = refreshRate / frameRate
            return multiple >= 0.99f && abs(multiple - round(multiple)) < 0.01f
        }

        /**
         * The refresh rate to switch to, or null to stay on [current]: among [supported], the
         * ones [frameRate] fits, preferring 48-61 Hz (smooth menus, every TV handles it), then the lowest.
         */
        fun pickRefreshRate(current: Float, supported: List<Float>, frameRate: Float): Float? {
            if (frameRate < MIN_FRAME_RATE || fits(current, frameRate)) return null
            return supported.filter { fits(it, frameRate) }
                .minByOrNull { if (it in 47.9f..61f) it - 1000f else it }
        }
    }
}
