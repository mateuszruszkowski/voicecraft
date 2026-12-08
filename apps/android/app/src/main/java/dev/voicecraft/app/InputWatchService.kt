package dev.voicecraft.app

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watches for a focused editable field (so the bubble can appear) and writes
 * the transcript into that field.
 *
 * The last focused field is remembered, so a result still lands correctly if
 * the keyboard was closed while the clip was uploading.
 */
class InputWatchService : AccessibilityService() {

    companion object {
        private const val TAG = "VoiceCraft.A11y"

        private val PLACEHOLDERS = listOf(
            "SMS/MMS",
            "SMS",
            "MMS",
            "Message",
            "Wiadomość",
            "Search",
            "Szukaj",
            "Type a message",
            "Napisz wiadomość",
            "Say something",
            "Aa"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var hideTask: Runnable? = null
    private var reportedFocused = false
    private var lastTarget: AccessibilityNodeInfo? = null
    private var lastEditablePackage = ""

    private val insertHandler = VoiceBridge.InsertHandler { text -> insertSync(text) }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            handler.post { hideNow() }
        }
    }

    /** Secondary path for older builds / external tooling. */
    private val insertReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val text = intent?.getStringExtra(OverlayService.EXTRA_TEXT) ?: return
            if (text.isBlank()) return
            handler.post {
                val ok = inject(text)
                report(ok)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        VoiceBridge.setInsertHandler(insertHandler)
        ContextCompat.registerReceiver(
            this,
            insertReceiver,
            IntentFilter(OverlayService.ACTION_INSERT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        handler.post { notifyFocus(findEditable() != null) }
        Log.i(TAG, "connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString().orEmpty()
        if (pkg == packageName) return

        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            onWindowChanged(pkg)
            return
        }

        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                if (findEditable() != null) notifyFocus(true) else scheduleHideCheck()
            }
        }
    }

    private fun onWindowChanged(pkg: String) {
        if (isIme(pkg)) return

        if (findEditable() != null) {
            notifyFocus(true)
            return
        }

        if (!reportedFocused) return

        if (pkg == lastEditablePackage) {
            scheduleHideCheck()
        } else {
            hideNow()
        }
    }

    private fun hideNow() {
        hideTask?.let { handler.removeCallbacks(it) }
        hideTask = null
        if (!reportedFocused) return
        reportedFocused = false
        broadcastFocus(false)
    }

    private fun isIme(pkg: String): Boolean {
        val imm = getSystemService(InputMethodManager::class.java) ?: return false
        return runCatching {
            imm.enabledInputMethodList.any { it.packageName == pkg }
        }.getOrDefault(false)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        VoiceBridge.setInsertHandler(null)
        runCatching { unregisterReceiver(insertReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        handler.removeCallbacksAndMessages(null)
        lastTarget = null
        super.onDestroy()
    }

    // --------------------------------------------------------------- focus

    private fun notifyFocus(focused: Boolean) {
        if (focused) {
            hideTask?.let { handler.removeCallbacks(it) }
            hideTask = null
            if (!reportedFocused) {
                reportedFocused = true
                broadcastFocus(true)
            }
        } else {
            scheduleHideCheck()
        }
    }

    private fun scheduleHideCheck() {
        if (!reportedFocused) return
        hideTask?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            if (findEditable() == null) {
                reportedFocused = false
                broadcastFocus(false)
            }
        }
        hideTask = task
        handler.postDelayed(task, 150)
    }

    private fun broadcastFocus(focused: Boolean) {
        VoiceBridge.notifyFocus(focused)
        sendBroadcast(
            Intent(OverlayService.ACTION_FOCUS)
                .setPackage(packageName)
                .putExtra(OverlayService.EXTRA_FOCUSED, focused)
        )
    }

    // -------------------------------------------------------------- target

    private fun findEditable(): AccessibilityNodeInfo? = runCatching {
        val root = rootInActiveWindow ?: return null
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable && focused.isVisibleToUser) {
            rememberTarget(focused)
            return focused
        }
        val found = searchFocused(root, 0)
        if (found != null) {
            rememberTarget(found)
        }
        return found
    }.getOrNull()

    private fun rememberTarget(node: AccessibilityNodeInfo) {
        if (lastTarget != node) VoiceBridge.targetChanged()
        lastTarget = AccessibilityNodeInfo.obtain(node)
        lastEditablePackage = node.packageName?.toString().orEmpty()
    }

    private fun searchFocused(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 16) return null
        if (node.isEditable && node.isFocused && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val hit = searchFocused(child, depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    private fun targetForInsert(): AccessibilityNodeInfo? {
        val cached = lastTarget
        if (cached != null) {
            val alive = runCatching { cached.refresh() }.getOrDefault(false)
            if (alive && runCatching { cached.isEditable }.getOrDefault(false)) return cached
        }
        return findEditable()
    }

    // --------------------------------------------------------------- inject

    private fun insertSync(text: String): Boolean {
        if (Looper.myLooper() == handler.looper) return inject(text)

        val ok = AtomicBoolean(false)
        val done = CountDownLatch(1)
        handler.post {
            try {
                ok.set(inject(text))
            } finally {
                done.countDown()
            }
        }
        runCatching { done.await(1500, TimeUnit.MILLISECONDS) }
        return ok.get()
    }

    private fun inject(text: String): Boolean {
        val node = targetForInsert()
        if (node == null) {
            Log.w(TAG, "inject: no editable target")
            return false
        }

        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }

        val base = existing(node)
        val merged = when {
            base.isEmpty() -> text
            base.last().isWhitespace() -> base + text
            else -> "$base $text"
        }

        if (setText(node, merged)) {
            moveCursorToEnd(node, merged.length)
            Log.i(TAG, "inject: SET_TEXT ok (${merged.length} chars)")
            return true
        }

        if (base.isNotEmpty() && setText(node, "") && setText(node, text)) {
            moveCursorToEnd(node, text.length)
            Log.i(TAG, "inject: clear+SET_TEXT ok")
            return true
        }

        if (paste(node, text)) {
            Log.i(TAG, "inject: PASTE ok")
            return true
        }

        Log.w(TAG, "inject: all strategies failed for ${node.className}")
        return false
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                value
            )
        }
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    private fun paste(node: AccessibilityNodeInfo, value: String): Boolean {
        val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = runCatching {
            clip.setPrimaryClip(ClipData.newPlainText("VoiceCraft", value))
        }.isSuccess
        if (!copied) return false

        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { Thread.sleep(40) }

        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
    }

    /**
     * Placeholder text ("Search YouTube", "SMS/MMS") is often reported as the
     * field's text, so treat hint matches and common placeholders as empty.
     */
    private fun existing(node: AccessibilityNodeInfo): String {
        val current = runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        if (current.isEmpty()) return ""

        val hint = runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
        if (hint.isNotEmpty() && current == hint) return ""

        val normalized = current.trim()
        if (PLACEHOLDERS.any { it.equals(normalized, ignoreCase = true) }) return ""

        val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
        val id = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault("")
        if (className.contains("EditText") && current == id) return ""

        return current
    }

    private fun moveCursorToEnd(node: AccessibilityNodeInfo, length: Int) {
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, length)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args) }
    }

    private fun report(ok: Boolean) {
        sendBroadcast(
            Intent(OverlayService.ACTION_INSERT_RESULT)
                .setPackage(packageName)
                .putExtra(OverlayService.EXTRA_OK, ok)
        )
    }
}
