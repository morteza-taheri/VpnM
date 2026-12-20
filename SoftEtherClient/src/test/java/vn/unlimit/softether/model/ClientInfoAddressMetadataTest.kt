package vn.unlimit.softether.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ClientInfoAddressMetadataTest {
    @Test
    fun preservesIpv4Literal() {
        assertEquals("192.0.2.10", serverAddressForClientInfo("192.0.2.10"))
    }

    @Test
    fun preservesCompressedIpv6Literal() {
        assertEquals("2001:db8::10", serverAddressForClientInfo("2001:db8::10"))
    }

    @Test
    fun doesNotResolveHostnameForOptionalMetadata() {
        assertEquals("0.0.0.0", serverAddressForClientInfo("vpn.example.invalid"))
    }

    @Test
    fun rejectsMalformedAddress() {
        assertEquals("0.0.0.0", serverAddressForClientInfo("999.2.3.4"))
    }
}
