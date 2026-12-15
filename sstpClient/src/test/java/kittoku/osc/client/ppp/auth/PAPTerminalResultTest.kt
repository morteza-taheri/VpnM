package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PAPTerminalResultTest {
    @Test
    fun acceptsFramesBeforeTerminalResult() {
        assertTrue(canProcessPapAuthenticationFrame(false))
    }

    @Test
    fun ignoresQueuedFramesAfterFirstTerminalResult() {
        assertFalse(canProcessPapAuthenticationFrame(true))
    }
}
