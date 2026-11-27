package com.remotex.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/** Runs only after the device owner explicitly enables REMOTE X in Android Accessibility settings. */
class RemoteAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private val mainHandler = Handler(Looper.getMainLooper())

    fun tapNormalized(nx: Float, ny: Float): Boolean {
        mainHandler.post {
            val dm = resources.displayMetrics
            val x = nx.coerceIn(0f, 1f) * dm.widthPixels
            val y = ny.coerceIn(0f, 1f) * dm.heightPixels
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 90)).build()
            dispatchGesture(gesture, null, null)
        }
        return true
    }

    fun swipeNormalized(nx1: Float, ny1: Float, nx2: Float, ny2: Float, duration: Long): Boolean {
        mainHandler.post {
            val dm = resources.displayMetrics
            val x1 = nx1.coerceIn(0f, 1f) * dm.widthPixels
            val y1 = ny1.coerceIn(0f, 1f) * dm.heightPixels
            val x2 = nx2.coerceIn(0f, 1f) * dm.widthPixels
            val y2 = ny2.coerceIn(0f, 1f) * dm.heightPixels
            val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration.coerceIn(150, 1500))).build()
            dispatchGesture(gesture, null, null)
        }
        return true
    }

    companion object { @Volatile var instance: RemoteAccessibilityService? = null }
}
