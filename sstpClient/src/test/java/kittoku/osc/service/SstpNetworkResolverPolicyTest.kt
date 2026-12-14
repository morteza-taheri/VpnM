package kittoku.osc.service

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

class SstpNetworkResolverPolicyTest {
    @Test
    fun ipLiteralDetectionRejectsMalformedNumericAddresses() {
        assertEquals(true, isSstpIpLiteral("1.1.1.1"))
        assertEquals(true, isSstpIpLiteral("2001:4860:4860::8888"))
        assertEquals(false, isSstpIpLiteral("999.1.1.1"))
        assertEquals(false, isSstpIpLiteral("vpn.example"))
    }

    @Test
    fun parsesOnlySuccessfulGlobalIpv4ARecords() {
        val json = """{"Status":0,"Answer":[{"name":"sstp.example","type":28,"data":"2001:db8::1"},{"name":"sstp.example","type":1,"TTL":60,"data":"8.8.8.8"}]}"""
        assertEquals("8.8.8.8", parseSstpDnsJson(json))
    }

    @Test
    fun rejectsNonSuccessDnsResponse() {
        assertNull(parseSstpDnsJson("""{"Status":3,"Answer":[{"type":1,"data":"8.8.8.8"}]}"""))
    }

    @Test
    fun rejectsPrivateAndSpecialPurposeIpv4() {
        listOf("10.0.0.1", "172.16.0.1", "192.168.1.1", "100.64.0.1", "198.18.0.1", "203.0.113.4", "192.88.99.1", "192.0.0.1", "192.0.2.1")
            .forEach { value ->
                assertEquals(value, false, isGlobalSstpIpv4(InetAddress.getByName(value)))
            }
    }

    @Test
    fun acceptsPublicIpv4AndRejectsMalformedDnsData() {
        assertNotNull(parseSstpIpv4("1.1.1.1"))
        assertEquals(true, isGlobalSstpIpv4(InetAddress.getByName("1.1.1.1")))
        assertEquals(true, isGlobalSstpIpv4(InetAddress.getByName("192.0.1.1")))
        assertNull(parseSstpIpv4("256.1.1.1"))
        assertNull(parseSstpIpv4("1.2.3"))
        assertNull(parseSstpDnsJson("""{"Status":0,"Answer":[{"type":1,"data":"10.0.0.1"}]}"""))
    }

    @Test
    fun parsesRecordsWithNestedMetadataAndReorderedFields() {
        val json = """{"Answer":[{"meta":{"source":"resolver","flags":[1,2]},"data":"9.9.9.9","TTL":60,"type":1}],"Status":0}"""
        assertEquals("9.9.9.9", parseSstpDnsJson(json))
    }

    @Test
    fun rejectsMalformedJsonAndWrongFieldTypes() {
        assertNull(parseSstpDnsJson("""{"Status":0,"Answer":[{"type":1,"data":"""))
        assertNull(parseSstpDnsJson("""{"Status":"0","Answer":[{"type":"1","data":"8.8.8.8"}]}"""))
        assertNull(parseSstpDnsJson("""{"Answer":[{"type":1,"data":"8.8.8.8"}]}"""))
        assertNull(parseSstpDnsJson("""{"Status":true,"Answer":[{"type":1,"data":"8.8.8.8"}]}"""))
    }
    @Test
    fun dohReadTimeoutIsBoundedByAbsoluteDeadline() {
        assertEquals(4_000, remainingSstpDohTimeoutMillis(10_000_000_000L, 0L))
        assertEquals(1_500, remainingSstpDohTimeoutMillis(10_000_000_000L, 8_500_000_000L))
        assertEquals(1, remainingSstpDohTimeoutMillis(10_000_000_000L, 9_999_999_999L))
    }

    @Test
    fun dohReadTimeoutFailsAfterAbsoluteDeadline() {
        try {
            remainingSstpDohTimeoutMillis(10_000_000_000L, 10_000_000_000L)
            throw AssertionError("Expected SocketTimeoutException")
        } catch (_: java.net.SocketTimeoutException) {
            // Expected: no additional read may start after the total deadline.
        }
    }

}
