package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LcpEchoStateTest {
    @Test
    fun echoRequestIsIgnoredBeforeLcpOpens() {
        assertFalse(shouldReplyToLcpEcho(false))
    }

    @Test
    fun echoRequestIsAnsweredAfterLcpOpens() {
        assertTrue(shouldReplyToLcpEcho(true))
    }
}
