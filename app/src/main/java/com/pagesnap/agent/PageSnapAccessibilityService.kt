package com.pagesnap.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

class PageSnapAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PageSnapAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val st = SessionController.state.value
        if (!st.active || st.paused || st.autoScrolling || !st.settings.autoPageChangeEnabled) {
            return
        }
        // Ignore our own app UI events
        if (event.packageName?.toString() == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                SessionController.notifyPageChanged("New Page")
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val txt = (event.text?.joinToString(" ") ?: "") + " " + (event.contentDescription ?: "")
                val nextCue = Regex("\\b(next|continue|forward|proceed|submit|page)\\b|›|»|→", RegexOption.IGNORE_CASE)
                if (nextCue.containsMatchIn(txt)) {
                    SessionController.notifyPageChanged("Next Click")
                } else {
                    SessionController.notifyPageChanged("Click Change")
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                SessionController.notifyPageChanged("Content Change")
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val st = SessionController.state.value
        if (
            st.active &&
            !st.paused &&
            st.settings.volumeDownEnabled &&
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                SessionController.triggerCapture("Volume Down", force = true)
            }
            // Consume Volume Down while actively capturing so media volume doesn't jump
            return true
        }
        return super.onKeyEvent(event)
    }

    /**
     * Performs a smooth upward swipe gesture (~75% of screen height) for Auto-Scroll.
     */
    fun performAutoScrollSwipe(onComplete: () -> Unit) {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.78f
        val endY = dm.heightPixels * 0.16f

        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 340L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onComplete()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onComplete()
                }
            },
            null
        )
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
