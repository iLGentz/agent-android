package com.aiandroid.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.aiandroid.agent.perception.RawUiNode
import com.aiandroid.agent.perception.SnapshotNodeEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Action Layer su AccessibilityService:
 * - Click via ACTION_CLICK risalendo al primo nodo padre isClickable==true; fallback dispatchGesture solo se false.
 * - Input testo via ACTION_SET_TEXT (Unicode/accenti IT); fallback ClipboardManager + ACTION_PASTE (mai `input text`).
 * - Scroll via ACTION_SCROLL_FORWARD/BACKWARD; fallback swipe gesture.
 */
class ActionExecutor(private val service: AgentAccessibilityService) {

    data class ActionResult(val ok: Boolean, val method: String, val detail: String = "")

    suspend fun tapEntry(entry: SnapshotNodeEntry): ActionResult =
        tapHandleOrBounds(entry.handle, entry.bounds)

    suspend fun tapRawNode(node: RawUiNode): ActionResult =
        tapHandleOrBounds(node.handle, node.bounds)

    suspend fun tapCoordinates(x: Int, y: Int): ActionResult {
        val ok = dispatchTapGesture(x.toFloat(), y.toFloat())
        return ActionResult(ok, "dispatchGesture_coords", "($x,$y)")
    }

    private suspend fun tapHandleOrBounds(handle: AccessibilityNodeInfo?, bounds: Rect): ActionResult {
        if (handle != null) {
            val clickable = findClickableAncestor(handle)
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return ActionResult(true, "ACTION_CLICK")
            }
        }
        val cx = bounds.centerX().toFloat()
        val cy = bounds.centerY().toFloat()
        if (cx <= 0f && cy <= 0f) {
            return ActionResult(false, "invalid_bounds", bounds.toShortString())
        }
        val gestureOk = dispatchTapGesture(cx, cy)
        return ActionResult(gestureOk, "dispatchGesture_fallback", "(${cx.toInt()},${cy.toInt()})")
    }

    suspend fun typeText(
        handle: AccessibilityNodeInfo?,
        bounds: Rect,
        text: String,
        submitEnter: Boolean,
    ): ActionResult {
        var target = handle?.let { findEditableNode(it) } ?: handle
        if (target == null) {
            return ActionResult(false, "no_handle_for_type")
        }

        // Assicura focus prima di impostare il testo
        if (!target.isFocused) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            service.awaitUiChange(350L)
        }

        // Primaria: ACTION_SET_TEXT (supporta UTF-8 / accenti italiani)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        var method = "ACTION_SET_TEXT"

        // Fallback: ClipboardManager + ACTION_PASTE (evita `input text` shell)
        if (!ok) {
            val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText("agent_input", text))
                // Seleziona eventuale testo precedente prima di incollare
                val curLen = target.text?.length ?: 0
                if (curLen > 0) {
                    val sel = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, curLen)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
                }
                ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                method = "CLIPBOARD_PASTE_fallback"
            }
        }

        if (ok && submitEnter) {
            // API 30+: ACTION_IME_ENTER
            val imeOk = target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (!imeOk) {
                method += "+ime_failed"
            } else {
                method += "+IME_ENTER"
            }
        }
        return ActionResult(ok, method, "len=${text.length}")
    }

    suspend fun scroll(handle: AccessibilityNodeInfo?, direction: String, screenW: Int, screenH: Int): ActionResult {
        val dir = direction.lowercase()
        if (handle != null) {
            val scrollable = findScrollableAncestor(handle)
            if (scrollable != null) {
                val actionId = when (dir) {
                    "down", "right" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (scrollable.performAction(actionId)) {
                    return ActionResult(true, "ACTION_SCROLL_$dir")
                }
            }
        }

        val cx = screenW / 2f
        val cy = screenH / 2f
        val (x1, y1, x2, y2) = when (dir) {
            "up" -> arrayOf(cx, screenH * 0.30f, cx, screenH * 0.75f)
            "left" -> arrayOf(screenW * 0.20f, cy, screenW * 0.80f, cy)
            "right" -> arrayOf(screenW * 0.80f, cy, screenW * 0.20f, cy)
            else -> arrayOf(cx, screenH * 0.75f, cx, screenH * 0.28f) // down
        }
        val ok = dispatchSwipeGesture(x1, y1, x2, y2, 300L)
        return ActionResult(ok, "dispatchGesture_scroll_$dir")
    }

    fun pressBack(): ActionResult {
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        return ActionResult(ok, "GLOBAL_ACTION_BACK")
    }

    fun pressHome(): ActionResult {
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        return ActionResult(ok, "GLOBAL_ACTION_HOME")
    }

    private fun findClickableAncestor(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = start
        var hops = 0
        while (cur != null && hops <= 5) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun findEditableNode(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (start.isEditable) return start
        for (i in 0 until start.childCount) {
            val child = start.getChild(i) ?: continue
            if (child.isEditable) return child
        }
        return null
    }

    private fun findScrollableAncestor(start: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = start
        var hops = 0
        while (cur != null && hops <= 5) {
            if (cur.isScrollable) return cur
            cur = cur.parent
            hops++
        }
        return null
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchSwipeGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        val done = CompletableDeferred<Boolean>()
        val dispatched = service.dispatchGesture(
            gesture,
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    done.complete(true)
                }
                override fun onCancelled(gestureDescription: GestureDescription?) {
                    done.complete(false)
                }
            },
            null,
        )
        if (!dispatched) return false
        return withTimeoutOrNull(2000L) { done.await() } ?: false
    }
}
