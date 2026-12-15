package kittoku.osc.client.ppp.auth

import kittoku.osc.unit.ppp.auth.EAP_CODE_RESPONSE
import kittoku.osc.unit.ppp.auth.EAP_TYPE_NOTIFICATION
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class EapResponseCacheTest {
    @Test
    fun notificationRequestGetsEmptyNotificationResponse() {
        val response = buildEapNotificationResponse(42)

        assertEquals(EAP_CODE_RESPONSE, response.code)
        assertEquals(42.toByte(), response.id)
        assertEquals(EAP_TYPE_NOTIFICATION, response.type)
        assertArrayEquals(ByteArray(0), response.typeData)
    }

    @Test
    fun replaysOnlyTheExactMostRecentRequestResponsePair() {
        val cache = EapResponseCache()
        val request = byteArrayOf(1, 7, 0, 5, 2)
        val response = byteArrayOf(2, 7, 0, 5, 2)

        assertEquals(null, cache.beginRequest(request))
        cache.storeResponse(response)
        assertArrayEquals(response, cache.beginRequest(request))
        assertEquals(null, cache.beginRequest(byteArrayOf(1, 8, 0, 5, 2)))
        assertEquals(null, cache.beginRequest(byteArrayOf(1, 8, 0, 5, 2)))
    }

    @Test
    fun rejectsDifferentRequestReusingImmediatelyPreviousIdentifier() {
        val cache = EapResponseCache()
        val first = byteArrayOf(1, 7, 0, 5, 2)
        val changed = byteArrayOf(1, 7, 0, 5, 26)

        assertEquals(null, cache.beginRequest(first, 7))
        assertEquals(false, cache.hasConflictingIdentifier(7, first))
        assertEquals(true, cache.hasConflictingIdentifier(7, changed))
        assertEquals(false, cache.hasConflictingIdentifier(8, changed))
    }

    @Test
    fun exactRetransmissionWithoutCachedResponseIsRecognizedAndNotReprocessed() {
        val cache = EapResponseCache()
        val request = byteArrayOf(1, 9, 0, 5, 26)

        assertEquals(false, cache.isExactDuplicateRequest(request))
        assertEquals(null, cache.beginRequest(request, 9))
        assertEquals(true, cache.isExactDuplicateRequest(request))
        assertEquals(null, cache.beginRequest(request, 9))
        assertEquals(false, cache.isExactDuplicateRequest(byteArrayOf(1, 10, 0, 5, 26)))
    }

    @Test
    fun clearsCachedRequestAndResponseAfterAuthentication() {
        val cache = EapResponseCache()
        val request = byteArrayOf(1, 1, 0, 5, 26)
        val response = byteArrayOf(2, 1, 0, 5, 26)

        cache.beginRequest(request, 1)
        cache.storeResponse(response)
        cache.clear()

        assertEquals(false, cache.isExactDuplicateRequest(request))
        assertEquals(null, cache.beginRequest(request, 1))
    }

    @Test
    fun cachedResponsesAreDefensiveCopies() {
        val cache = EapResponseCache()
        val request = byteArrayOf(1, 1)
        val response = byteArrayOf(2, 1)

        cache.beginRequest(request)
        cache.storeResponse(response)
        response[0] = 99

        assertArrayEquals(byteArrayOf(2, 1), cache.beginRequest(request))
    }

    @Test
    fun acceptsOnlySuccessOrFailureForLastResponseIdentifier() {
        assertEquals(true, matchesEapResultIdentifier(7, 7))
        assertEquals(false, matchesEapResultIdentifier(8, 7))
        assertEquals(false, matchesEapResultIdentifier(7, null))
    }

    @Test
    fun rejectsResultWhileANewRequestIsStillOutstanding() {
        assertEquals(true, canAcceptEapResult(7, 7, null))
        assertEquals(false, canAcceptEapResult(7, 7, 8))
        assertEquals(false, canAcceptEapResult(8, 7, null))
        assertEquals(false, canAcceptEapResult(7, 7, null, authenticationComplete = true))
    }

    @Test
    fun clearsOnlyTheUnansweredRequestIdentifierThatWasJustProcessed() {
        assertEquals(null, clearUnansweredEapRequestIdentifier(7, 7))
        assertEquals(8.toByte(), clearUnansweredEapRequestIdentifier(8, 7))
        assertEquals(null, clearUnansweredEapRequestIdentifier(null, 7))
    }

    @Test
    fun allowsNakOnlyBeforeAnyNonNakResponse() {
        assertEquals(true, canSendEapNak(false))
        assertEquals(false, canSendEapNak(true))
    }

    @Test
    fun identityAndNotificationAreNotAuthenticationMethodResponses() {
        assertEquals(false, isEapAuthenticationMethodResponse(1))
        assertEquals(false, isEapAuthenticationMethodResponse(2))
        assertEquals(false, isEapAuthenticationMethodResponse(3))
        assertEquals(true, isEapAuthenticationMethodResponse(4))
        assertEquals(true, isEapAuthenticationMethodResponse(26))
    }

    @Test
    fun rejectsIdentityRequeryAfterMethodResponseBegins() {
        assertEquals(true, canRespondToEapIdentity(false))
        assertEquals(false, canRespondToEapIdentity(true))
    }
}
