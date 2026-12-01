/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.services

import android.accessibilityservice.AccessibilityService
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * OpenGarden's accessibility service, which the person turns on in Android's settings after the
 * app has said what it does (ControlDisclosure). It listens to no events. It does what it is
 * asked: another of the person's devices using this phone while they allow it (gestures, Back
 * and Home, typing into the field that has the focus: dev.opengarden.app.live.PhoneControl), the
 * head mouse's taps, and, in the full build, the earbuds pop-up over the status bar.
 */
@SuppressLint("AccessibilityPolicy")
class LibrePodsAccessibilityService: AccessibilityService() {
    companion object {
        val instance = MutableStateFlow(null as LibrePodsAccessibilityService?)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance.value = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    /** Taps the screen at (x, y), for the head mouse. */
    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Two quick taps at (x, y), for the head mouse's double-click. */
    fun doubleTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
            .addStroke(GestureDescription.StrokeDescription(path, 140, 40))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    /** Dispatches a gesture and reports whether it completed (false: cancelled or refused). */
    fun dispatch(gesture: GestureDescription, onDone: (Boolean) -> Unit): Boolean =
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = onDone(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = onDone(false)
        }, null)

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance.value = null
        return super.onUnbind(intent)
    }
}
