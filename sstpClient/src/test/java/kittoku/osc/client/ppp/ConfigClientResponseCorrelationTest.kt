package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigClientResponseCorrelationTest {
    @Test
    fun ignoresResponsesWithStaleIdentifiers() {
        assertTrue(shouldIgnoreClientConfigureResponse(false, 7, 8))
    }

    @Test
    fun ignoresDuplicateResponsesAfterLocalConfigurationWasAcknowledged() {
        assertTrue(shouldIgnoreClientConfigureResponse(true, 8, 8))
    }

    @Test
    fun acceptsOnlyOutstandingResponseWhileWaitingForAcknowledgement() {
        assertFalse(shouldIgnoreClientConfigureResponse(false, 8, 8))
    }
}
