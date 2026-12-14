package kittoku.osc.client.ppp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IpcpAddressValidationTest {
    @Test
    fun acceptsUsableUnicastAddresses() {
        assertTrue(isValidIpcpUnicastAddress(byteArrayOf(10, 0, 0, 1)))
        assertTrue(isValidIpcpUnicastAddress(byteArrayOf(8, 8, 8, 8)))
        assertTrue(isValidIpcpUnicastAddress(byteArrayOf(169.toByte(), 254.toByte(), 1, 2)))
    }

    @Test
    fun rejectsInvalidPeerAddressOptionsInsteadOfAcknowledgingThem() {
        assertTrue(shouldRejectIpcpPeerAddressOption(ByteArray(4)))
        assertTrue(shouldRejectIpcpPeerAddressOption(byteArrayOf(127, 0, 0, 1)))
        assertFalse(shouldRejectIpcpPeerAddressOption(byteArrayOf(10, 0, 0, 1)))
        assertFalse(shouldRejectIpcpPeerAddressOption(null))
    }

    @Test
    fun rejectsUnspecifiedLoopbackMulticastAndReservedAddresses() {
        assertFalse(isValidIpcpUnicastAddress(ByteArray(4)))
        assertFalse(isValidIpcpUnicastAddress(byteArrayOf(127, 0, 0, 1)))
        assertFalse(isValidIpcpUnicastAddress(byteArrayOf(224.toByte(), 0, 0, 1)))
        assertFalse(isValidIpcpUnicastAddress(byteArrayOf(240.toByte(), 0, 0, 1)))
        assertFalse(isValidIpcpUnicastAddress(byteArrayOf(-1, -1, -1, -1)))
        assertFalse(isValidIpcpUnicastAddress(byteArrayOf(1, 2, 3)))
    }
}
