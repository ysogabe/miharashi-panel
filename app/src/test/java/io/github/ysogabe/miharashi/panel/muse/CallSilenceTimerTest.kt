// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details.
package io.github.ysogabe.miharashi.panel.muse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallSilenceTimerTest {
    private val shown = mutableListOf<Int>()
    private val timer = CallSilenceTimer { shown.add(it) }

    @Test fun noSpeechEndsAfterSevenSeconds() {
        for (second in 0..6) assertFalse(timer.expired(false, second * 1000L))
        assertEquals(listOf(5, 4, 3, 2, 1), shown)
        assertTrue(timer.expired(false, 7000))
    }

    @Test fun busyTimeDoesNotConsumeReplyWindow() {
        timer.reply("おはようございます。")
        assertFalse(timer.expired(true, 0))
        assertFalse(timer.expired(true, 60_000))
        assertFalse(timer.expired(false, 61_000))
        assertFalse(timer.expired(false, 75_999))
        assertTrue(timer.expired(false, 76_000))
    }

    @Test fun questionWaitsThirtySeconds() {
        for (text in listOf("どうですか？", "Ready? ", "始めましょうか。")) {
            timer.reply(text)
            assertFalse(timer.expired(false, 0))
            assertFalse(timer.expired(false, 29_999))
            assertTrue(timer.expired(false, 30_000))
        }
    }

    @Test fun speechAndNewReplyCancelCountdown() {
        timer.expired(false, 0)
        timer.expired(false, 6000)
        timer.speech()
        assertFalse(timer.expired(false, 7000))
        timer.expired(false, 17_000)
        assertFalse(timer.expired(true, 18_000))
        assertEquals(listOf(1, 0, 5, 0), shown)
    }
}
