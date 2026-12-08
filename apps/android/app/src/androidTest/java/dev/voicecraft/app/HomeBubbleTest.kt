package dev.voicecraft.app

import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class HomeBubbleTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun homeIsATargetWithoutAnEditorAndReceivesItsOwnLateResult() {
        compose.activityRule.scenario.use { screen ->
            val home = requireNotNull(awaitHome(visible = true))
            compose.onNodeWithText("Test dyktowania").performScrollTo().assertIsDisplayed()
            screen.moveToState(Lifecycle.State.CREATED)
            awaitHome(visible = false)

            screen.onActivity { home.showTranscript("Test chmurki") }
            screen.moveToState(Lifecycle.State.RESUMED)
            assertSame(home, awaitHome(visible = true))
            screen.recreate()
            val restored = awaitHome(visible = true) as HomeTestResult
            assertSame(home, restored)
            assertEquals("Test chmurki", restored.transcript)
            compose.onNodeWithText("Test chmurki").performScrollTo().assertIsDisplayed()
        }
        awaitHome(visible = false)
    }

    private fun awaitHome(visible: Boolean) = runBlocking {
        withTimeout(10_000) { VoiceBridge.visibleHome.first { (it != null) == visible } }
    }

    // Dedicated emulator with mic/overlay permission and a dry-run relay forwarded on port 18893.
    @Test
    fun recordsFromTheVisibleHomeBubbleAndDisplaysTheRelayResponse() {
        assumeTrue(Build.VERSION.SDK_INT >= 29 && Build.PRODUCT.startsWith("sdk_"))
        assumeTrue(InstrumentationRegistry.getArguments().getString("dryRunBubble") == "true")
        val savedHost = Prefs.relayHost
        val savedFallback = Prefs.fallbackHost
        val savedTrigger = Prefs.trigger
        val savedOnlyFocused = Prefs.onlyWhenFocused
        try {
            Prefs.relayHost = "http://127.0.0.1:18893"
            Prefs.fallbackHost = ""
            Prefs.trigger = Trigger.TAP
            Prefs.onlyWhenFocused = true
            val home = requireNotNull(awaitHome(true)) as HomeTestResult
            compose.onNodeWithText("Start chmurki").performScrollTo().performClick()
            compose.waitUntil(5_000) { OverlayService.alive }
            fun tapBubble() = compose.runOnIdle {
                val bubble = WindowInspector.getGlobalWindowViews().filterIsInstance<BubbleView>().single()
                val layout = bubble.layoutParams as WindowManager.LayoutParams
                assertEquals(1f, layout.alpha, 0f)
                assertEquals(0, layout.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val touch = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, 12f, 12f, 0)
                    try { bubble.dispatchTouchEvent(touch) } finally { touch.recycle() }
                }
                bubble.state
            }
            assertEquals(BubbleView.RECORDING, tapBubble())
            SystemClock.sleep(900)
            assertEquals(BubbleView.BUSY, tapBubble())
            compose.waitUntil(10_000) { home.transcript.contains("audio bytes") }
            assertTrue(Regex("""received [1-9]\d+ audio bytes""").containsMatchIn(home.transcript))
            compose.onNodeWithText(home.transcript).performScrollTo().assertIsDisplayed()
        } finally {
            compose.activity.stopService(android.content.Intent(compose.activity, OverlayService::class.java))
            Prefs.relayHost = savedHost
            Prefs.fallbackHost = savedFallback
            Prefs.trigger = savedTrigger
            Prefs.onlyWhenFocused = savedOnlyFocused
        }
    }
}
