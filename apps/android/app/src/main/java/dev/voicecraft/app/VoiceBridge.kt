package dev.voicecraft.app

import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Same-process bus between [OverlayService] and [InputWatchService].
 *
 * OEM broadcast filters (especially on vivo) are unreliable for
 * accessibility ↔ app-service traffic, even with `setPackage` +
 * `RECEIVER_NOT_EXPORTED`. Both services share a process, so we call
 * each other directly.
 */
object VoiceBridge {

    fun interface FocusListener {
        fun onFocus(focused: Boolean)
    }

    fun interface InsertHandler {
        /** @return true when the transcript was written into a field. */
        fun insert(text: String): Boolean
    }

    fun interface HomeTest {
        fun showTranscript(text: String)
    }

    internal val visibleHome = MutableStateFlow<HomeTest?>(null)

    private val focusListeners = CopyOnWriteArrayList<FocusListener>()
    private val insertHandler = AtomicReference<InsertHandler?>(null)

    // Both accessibility updates and overlay callbacks run on the main thread.
    var targetRevision: Long = 0
        private set

    fun targetChanged() {
        targetRevision++
    }

    @Volatile
    var fieldFocused: Boolean = false
        private set

    fun addFocusListener(listener: FocusListener) {
        focusListeners += listener
        listener.onFocus(fieldFocused)
    }

    fun removeFocusListener(listener: FocusListener) {
        focusListeners -= listener
    }

    fun setInsertHandler(handler: InsertHandler?) {
        insertHandler.set(handler)
    }

    val canInsert: Boolean get() = insertHandler.get() != null

    fun notifyFocus(focused: Boolean) {
        fieldFocused = focused
        for (listener in focusListeners) {
            runCatching { listener.onFocus(focused) }
        }
    }

    fun insert(text: String): Boolean {
        if (text.isBlank()) return false
        val handler = insertHandler.get() ?: return false
        return runCatching { handler.insert(text) }.getOrDefault(false)
    }
}
