package com.eightbp.automation.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class BotAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Không cần xử lý liên tục, chỉ truy vấn rootInActiveWindow khi cần
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    suspend fun tap(x: Int, y: Int): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 100L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)

        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 500L): Boolean =
        suspendCancellableCoroutine { cont ->
            val fx1 = x1.toFloat()
            val fy1 = y1.toFloat()
            val fx2 = x2.toFloat()
            val fy2 = y2.toFloat()
            val moveDuration = durationMs.coerceAtLeast(50L)

            // Chặng 1: Chạm giữ 60ms tại điểm đầu để game nhận đúng vị trí bắt đầu
            val startPath = Path().apply { moveTo(fx1, fy1) }
            val holdStartStroke = GestureDescription.StrokeDescription(startPath, 0L, 60L, true)

            // Chặng 2: Vuốt từ (x1, y1) đến (x2, y2) và giữ tiếp ngón tay
            val movePath = Path().apply {
                moveTo(fx1, fy1)
                lineTo(fx2, fy2)
            }
            val moveStroke = holdStartStroke.continueStroke(movePath, 0L, moveDuration, true)

            // Chặng 3: Giữ đứng yên 60ms tại điểm cuối trước khi nhấc tay để tránh quán tính (flick)
            val endPath = Path().apply { moveTo(fx2, fy2) }
            val holdEndStroke = moveStroke.continueStroke(endPath, 0L, 60L, false)

            fun dispatchStep(
                stroke: GestureDescription.StrokeDescription,
                onDone: () -> Unit
            ) {
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onDone()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, null)
                if (!ok && cont.isActive) {
                    cont.resume(false)
                }
            }

            dispatchStep(holdStartStroke) {
                if (!cont.isActive) return@dispatchStep
                dispatchStep(moveStroke) {
                    if (!cont.isActive) return@dispatchStep
                    dispatchStep(holdEndStroke) {
                        if (cont.isActive) cont.resume(true)
                    }
                }
            }
        }

    fun goHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun openAppInfo(packageName: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(intent)
    }

    fun openDeepLink(url: String, packageName: String = "com.miniclip.eightballpool") {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            if (packageName.isNotBlank()) {
                setPackage(packageName)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        startActivity(intent)
    }

    fun inputText(text: String): Boolean {
        val root = rootInActiveWindow
        if (root != null) {
            val targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableNode(root)

            if (targetNode != null) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                if (targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true
                }
                // Fallback: copy rồi paste
                setClipboardText(text)
                if (targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    return true
                }
            }
        }
        return false
    }

    fun getClipboardNumbers(): String? {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val raw = clip.getItemAt(0).coerceToText(this)?.toString() ?: return null
        val numbers = raw.replace(Regex("\\D"), "")
        return numbers.ifEmpty { null }
    }

    fun setClipboardText(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("id", text))
    }

    /**
     * Tìm và click node có chữ khớp (dùng cho màn hình App Info khi reset dữ liệu).
     */
    fun clickNodeByTexts(candidates: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()

            val matched = candidates.any { candidate ->
                text.equals(candidate, ignoreCase = true) ||
                    text.contains(candidate, ignoreCase = true) ||
                    desc.equals(candidate, ignoreCase = true)
            }

            if (matched && clickSelfOrParent(node)) {
                return true
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return false
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable && node.isVisibleToUser) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }
}
