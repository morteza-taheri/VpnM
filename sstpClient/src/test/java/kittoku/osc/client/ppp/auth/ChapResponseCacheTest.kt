package kittoku.osc.client.ppp.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ChapResponseCacheTest {
    @Test
    fun ignoresQueuedAuthenticationFramesAfterTerminalResult() {
        assertEquals(true, canProcessChapAuthenticationFrame(false))
        assertEquals(false, canProcessChapAuthenticationFrame(true))
    }

    @Test
    fun replaysResponseForExactChallengeRetransmission() {
        val cache = ChapResponseCache()
        val challenge = byteArrayOf(1, 7, 0, 24, 16, 1, 2, 3)
        val response = byteArrayOf(2, 7, 0, 60, 49, 1, 2, 3)

        assertEquals(null, cache.beginChallenge(challenge))
        cache.storeResponse(response)
        assertArrayEquals(response, cache.beginChallenge(challenge))
    }

    @Test
    fun clearsCachedResponseForNewChallenge() {
        val cache = ChapResponseCache()
        cache.beginChallenge(byteArrayOf(1, 1))
        cache.storeResponse(byteArrayOf(2, 1))

        assertEquals(null, cache.beginChallenge(byteArrayOf(1, 2)))
        assertEquals(null, cache.beginChallenge(byteArrayOf(1, 2)))
    }

    @Test
    fun recognizesExactChallengeRetransmissionEvenWithoutCachedResponse() {
        val cache = ChapResponseCache()
        val challenge = byteArrayOf(1, 7, 0, 8, 16, 1, 2, 3)

        assertEquals(false, cache.isExactDuplicateChallenge(challenge))
        assertEquals(null, cache.beginChallenge(challenge))
        assertEquals(true, cache.isExactDuplicateChallenge(challenge))
        assertEquals(null, cache.beginChallenge(challenge))
        assertEquals(false, cache.isExactDuplicateChallenge(byteArrayOf(1, 8, 0, 8, 16, 1, 2, 3)))
    }

    @Test
    fun clearsCachedChallengeAndResponseAfterAuthentication() {
        val cache = ChapResponseCache()
        val challenge = byteArrayOf(1, 1, 0, 8, 16, 1, 2, 3)
        val response = byteArrayOf(2, 1, 0, 8, 16, 1, 2, 3)

        cache.beginChallenge(challenge)
        cache.storeResponse(response)
        cache.clear()

        assertEquals(null, cache.beginChallenge(challenge))
    }

    @Test
    fun cachedResponseIsCopied() {
        val cache = ChapResponseCache()
        val challenge = byteArrayOf(1, 1)
        val response = byteArrayOf(2, 1)
        cache.beginChallenge(challenge)
        cache.storeResponse(response)
        response[0] = 99

        assertArrayEquals(byteArrayOf(2, 1), cache.beginChallenge(challenge))
    }
}
