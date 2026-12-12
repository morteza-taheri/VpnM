package kittoku.osc.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TlsSessionReadinessTest {
    @Test
    fun rejectsUninitializedEngineSessionMarkers() {
        assertFalse(isEstablishedTlsSession("NONE", "SSL_NULL_WITH_NULL_NULL"))
        assertFalse(isEstablishedTlsSession("TLSv1.3", "SSL_NULL_WITH_NULL_NULL"))
        assertFalse(isEstablishedTlsSession("NONE", "TLS_AES_128_GCM_SHA256"))
    }

    @Test
    fun acceptsNegotiatedTlsSession() {
        assertTrue(isEstablishedTlsSession("TLSv1.3", "TLS_AES_128_GCM_SHA256"))
        assertTrue(isEstablishedTlsSession("TLSv1.2", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"))
    }
}
