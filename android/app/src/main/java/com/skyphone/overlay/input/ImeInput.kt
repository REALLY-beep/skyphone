package com.skyphone.overlay.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

/** Android 13+ accessibility InputMethod bridge, kept out of the API 30 execution path. */
@RequiresApi(33)
internal object ImeInput {
    data class EnterState(val hasConnection: Boolean, val action: Int, val noEnterAction: Boolean)

    private fun connection(service: AccessibilityService): InputMethod.AccessibilityInputConnection? =
        runCatching { service.inputMethod?.currentInputConnection }.getOrNull()

    fun hasConnection(service: AccessibilityService): Boolean = connection(service) != null

    fun enterState(service: AccessibilityService): EnterState {
        val im = runCatching { service.inputMethod }.getOrNull()
        val ic = runCatching { im?.currentInputConnection }.getOrNull()
        val options = runCatching { im?.currentInputEditorInfo?.imeOptions ?: 0 }.getOrDefault(0)
        return EnterState(
            hasConnection = ic != null,
            action = options and EditorInfo.IME_MASK_ACTION,
            noEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0,
        )
    }

    fun commitText(service: AccessibilityService, text: String): Boolean = runCatching {
        val ic = connection(service) ?: return false
        ic.commitText(text, 1, null)
        true
    }.getOrDefault(false)

    fun performEditorAction(service: AccessibilityService, action: Int): Boolean = runCatching {
        val ic = connection(service) ?: return false
        ic.performEditorAction(action)
        true
    }.getOrDefault(false)

    fun deleteSurroundingText(service: AccessibilityService, before: Int, after: Int): Boolean = runCatching {
        val ic = connection(service) ?: return false
        ic.deleteSurroundingText(before, after)
        true
    }.getOrDefault(false)

    fun performContextMenuAction(service: AccessibilityService, actionId: Int): Boolean = runCatching {
        val ic = connection(service) ?: return false
        ic.performContextMenuAction(actionId)
        true
    }.getOrDefault(false)

    fun sendKeyEvent(service: AccessibilityService, keyCode: Int, meta: Int): Boolean = runCatching {
        val ic = connection(service) ?: return false
        val now = SystemClock.uptimeMillis()
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
        true
    }.getOrDefault(false)
}
