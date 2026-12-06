package com.nshub.mobile.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.random.Random

/**
 * Root-free Auto-Tap service using Android AccessibilityService.dispatchGesture().
 */
class NshubAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Pure gesture injector — no screen tree scraping overhead.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    fun tap(x: Float, y: Float, durationMs: Long = 28L, jitterPx: Float = 1.5f): Boolean {
        val jx = if (jitterPx > 0f) (Random.nextFloat() * 2f - 1f) * jitterPx else 0f
        val jy = if (jitterPx > 0f) (Random.nextFloat() * 2f - 1f) * jitterPx else 0f
        val tx = (x + jx).coerceAtLeast(1f)
        val ty = (y + jy).coerceAtLeast(1f)
        val path = Path().apply { moveTo(tx, ty) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(20L, 100L))
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile
        var instance: NshubAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
