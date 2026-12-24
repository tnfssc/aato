package page.sharath.aato.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Bone-style commit-threshold haptics.
 *
 * Uses `View.performHapticFeedback` WITHOUT `FLAG_IGNORE_GLOBAL_SETTING` so the user's
 * system touch-feedback setting is always respected, with zero vibration permission required.
 */
object AatoHaptics {
    fun thresholdActivate(view: View?) {
        val v = view?.takeIf { it.isAttachedToWindow } ?: return
        val code = if (Build.VERSION.SDK_INT >= 34) {
            HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        v.performHapticFeedback(code)
    }

    fun thresholdDeactivate(view: View?) {
        val v = view?.takeIf { it.isAttachedToWindow } ?: return
        val code = if (Build.VERSION.SDK_INT >= 34) {
            HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        v.performHapticFeedback(code)
    }

    fun tick(view: View?) {
        view?.takeIf { it.isAttachedToWindow }?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun softTick(view: View?) {
        val v = view?.takeIf { it.isAttachedToWindow } ?: return
        val code = if (Build.VERSION.SDK_INT >= 34) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        v.performHapticFeedback(code)
    }

    fun confirm(view: View?) {
        val v = view?.takeIf { it.isAttachedToWindow } ?: return
        val code = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        v.performHapticFeedback(code)
    }

    fun reject(view: View?) {
        val v = view?.takeIf { it.isAttachedToWindow } ?: return
        val code = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        v.performHapticFeedback(code)
    }
}
