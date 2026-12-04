package app.pi.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Semantic tactile feedback vocabulary backed by native Android `View.performHapticFeedback`.
 *
 * Replaces flat, monotonic `HapticFeedbackType.TextHandleMove` across buttons, switches,
 * destructive actions, and sliders with distinct physical sensations while strictly respecting
 * the user's global Android haptic feedback setting.
 */
object PiTactile {

    /** Crisp micro-detent: slider steps, chip/segment taps, compact icon buttons. */
    fun tick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Crisp neutral click: secondary buttons, text actions, list taps. */
    fun click(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    /** Positive confirmation: primary action, send, save, copy. */
    fun confirm(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        view.performHapticFeedback(code)
    }

    /** Firm cancel/warning: destructive action, stop generation, error. */
    fun reject(view: View) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(code)
    }

    /** Distinct toggle feel: API 34+ TOGGLE_ON / TOGGLE_OFF, fallback CLOCK_TICK. */
    fun toggle(view: View, checked: Boolean) {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (checked) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    /** Context menu / long press anchor. */
    fun longPress(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}
