// SPDX-FileCopyrightText: 2026 MircoDHD
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.mircodhd.mvplayer.input

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Waits for the next controller button (or axis direction) for the remapping screen.
 * Controls that were already held when capturing started are ignored until released.
 */
class InputCapture {
    private val input = GamepadInput(::onControls)
    private var baseline: Set<String> = emptySet()
    private var callback: ((String) -> Unit)? = null

    /** Observable for Compose: true while waiting for a button. */
    var isActive by mutableStateOf(false)
        private set

    fun start(onCaptured: (String) -> Unit) {
        baseline = input.activeControls
        callback = onCaptured
        isActive = true
    }

    fun cancel() {
        callback = null
        isActive = false
    }

    /**
     * Swallows every key while capturing so nothing else reacts to the press; only the
     * volume keys keep working. Between captures the events are only watched, so the release
     * of a captured button is seen and the same button can be captured again.
     */
    fun dispatchKey(event: KeyEvent): Boolean {
        val capturing = isActive // the press that is captured ends the capture; it is swallowed too
        // Auto-repeat of a button that is still held is no new press.
        if (event.repeatCount == 0) input.handleKeyEvent(event)
        return capturing && event.keyCode !in VOLUME_KEYS
    }

    fun dispatchMotion(event: MotionEvent): Boolean {
        val capturing = isActive
        input.handleMotionEvent(event)
        return capturing
    }

    private fun onControls(controls: Set<String>) {
        if (!isActive) return
        baseline = baseline intersect controls
        val pressed = (controls - baseline).firstOrNull() ?: return
        baseline = controls
        val target = callback ?: return
        cancel()
        // A dialog may open now and receive the release instead of this window.
        input.reset()
        target(pressed)
    }

    private companion object {
        val VOLUME_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)
    }
}

/**
 * While composed, routes key and generic motion events of [window] through [capture].
 * Works for activity windows and Compose dialog windows alike, so axes (d-pad hats) can
 * be captured inside dialogs too.
 */
@Composable
fun InterceptWindowInput(window: Window, capture: InputCapture) {
    DisposableEffect(window, capture) {
        val original = window.callback
        window.callback = object : Window.Callback by original {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                capture.dispatchKey(event) || original.dispatchKeyEvent(event)

            override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
                capture.dispatchMotion(event) || original.dispatchGenericMotionEvent(event)
        }
        onDispose { window.callback = original }
    }
}
