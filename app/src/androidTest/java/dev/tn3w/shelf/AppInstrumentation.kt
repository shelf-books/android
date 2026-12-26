// Copyright the Shelf contributors
// SPDX-License-Identifier: MIT

package dev.tn3w.shelf

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE
import android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
import android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT

// A slow emulator can take over 20 seconds to start its speech engine.
private const val WAIT_MILLIS = 90_000L
private const val POLL_MILLIS = 40L

abstract class AppInstrumentation : Instrumentation() {
    protected lateinit var arguments: Bundle
    protected val app get() = targetContext.applicationContext as ShelfApp

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    protected fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun collect(node: AccessibilityNodeInfo) {
            found += node
            for (index in 0 until node.childCount) node.getChild(index)?.let(::collect)
        }
        uiAutomation.clearCache()
        uiAutomation.rootInActiveWindow?.let(::collect)
        return found
    }

    protected fun texts() = nodes().mapNotNull { it.text ?: it.contentDescription }

    protected fun <T> await(what: String, find: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + WAIT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            find()?.let { return it }
            SystemClock.sleep(POLL_MILLIS)
        }
        error("no $what")
    }

    protected fun awaitNode(label: String) = await(label) {
        nodes().firstOrNull {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }
    }

    protected fun click(label: String) {
        val target = generateSequence(awaitNode(label)) { it.parent }
            .firstOrNull { it.isClickable }
        checkNotNull(target) { "$label is not clickable" }.performAction(ACTION_CLICK)
    }

    protected fun type(text: String) {
        val value = Bundle()
        value.putCharSequence(ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        await("text field") { nodes().firstOrNull { it.isEditable } }
            .performAction(ACTION_SET_TEXT, value)
    }
}
