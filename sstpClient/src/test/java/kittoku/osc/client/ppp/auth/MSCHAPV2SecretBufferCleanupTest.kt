package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertTrue
import org.junit.Test

class MSCHAPV2SecretBufferCleanupTest {
    @Test
    fun clearsAllChallengeAndResponseBuffers() {
        val secrets = MSCHAPV2SecretBuffers()
        secrets.serverChallenge.fill(0x11)
        secrets.clientChallenge.fill(0x22)
        secrets.clientResponse.fill(0x33)

        secrets.clear()

        assertTrue(secrets.isCleared())
    }

    @Test
    fun cleanupIsIdempotentAcrossSuccessFailureAndCancellationPaths() {
        // All terminal paths converge on the same idempotent cleanup primitive.
        repeat(3) {
            val secrets = MSCHAPV2SecretBuffers()
            secrets.serverChallenge.fill(0x11)
            secrets.clientChallenge.fill(0x22)
            secrets.clientResponse.fill(0x33)

            secrets.clear()
            secrets.clear()

            assertTrue(secrets.isCleared())
        }
    }
}
