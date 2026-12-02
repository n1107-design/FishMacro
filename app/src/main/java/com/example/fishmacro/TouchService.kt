package com.example.fishmacro

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

/**
 * 접근성 서비스로 "화면의 한 점을 누르고 있기 / 떼기"를 수행한다.
 * 누르고 있는 동안은 짧은 stroke를 이어 붙여(continueStroke) 손가락이 계속 눌린 상태를 유지한다.
 */
class TouchService : AccessibilityService() {

    companion object {
        @Volatile var inst: TouchService? = null
        @Volatile var sent = 0
        @Volatile var rejected = 0
        @Volatile var cancelled = 0
        private const val SEG_MS = 50L
    }

    private val main = Handler(Looper.getMainLooper())
    private var wantHold = false
    private var busy = false
    private var stroke: GestureDescription.StrokeDescription? = null
    private var hx = 0f
    private var hy = 0f

    override fun onServiceConnected() {
        inst = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        inst = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    /** on=true: (x,y)를 누르기 시작/유지, on=false: 떼기 */
    fun setHold(on: Boolean, x: Float, y: Float) {
        main.post {
            wantHold = on
            if (on) {
                hx = x
                hy = y
            }
            pump()
        }
    }

    private fun pump() {
        if (busy) return
        val path = Path().apply { moveTo(hx, hy) }
        val prev = stroke
        val next: GestureDescription.StrokeDescription = when {
            wantHold && prev == null -> GestureDescription.StrokeDescription(path, 0, SEG_MS, true)
            wantHold -> prev!!.continueStroke(path, 0, SEG_MS, true)
            prev != null -> prev.continueStroke(path, 0, 10, false)
            else -> return
        }
        stroke = if (wantHold) next else null
        busy = true

        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(next).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    busy = false
                    sent++
                    pump()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    busy = false
                    cancelled++
                    stroke = null
                    pump()
                }
            },
            main,
        )
        if (!ok) {
            busy = false
            rejected++
            stroke = null
        }
    }
}
