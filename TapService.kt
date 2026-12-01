package com.fisch.macro

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/** Mantiene un toque (hold) encadenando trazos continuos. */
class TapService : AccessibilityService() {
    companion object {
        @Volatile var instance: TapService? = null
        private const val CHUNK = 60L
    }

    private val main = Handler(Looper.getMainLooper())
    private var want = false
    private var active = false
    private var inFlight = false
    private var stroke: StrokeDescription? = null
    private var px = 0f
    private var py = 0f
    private var sx = 0f
    private var sy = 0f

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { instance = null; super.onDestroy() }

    fun setHold(hold: Boolean, x: Float, y: Float) {
        main.post { want = hold; px = x; py = y; pump() }
    }

    private fun path(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    private fun pump() {
        if (inFlight) return
        val s: StrokeDescription
        if (want && !active) {
            sx = px; sy = py
            s = StrokeDescription(path(sx, sy), 0, CHUNK, true)
            active = true
        } else if (want && active) {
            s = stroke!!.continueStroke(path(sx, sy), 0, CHUNK, true)
        } else if (!want && active) {
            s = stroke!!.continueStroke(path(sx, sy), 0, 1, false)
            active = false
        } else return
        stroke = s
        inFlight = true
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(s).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { inFlight = false; pump() }
                override fun onCancelled(g: GestureDescription?) {
                    inFlight = false; active = false; stroke = null
                    if (want) pump()
                }
            }, main
        )
        if (!ok) { inFlight = false; active = false; stroke = null }
    }
}
