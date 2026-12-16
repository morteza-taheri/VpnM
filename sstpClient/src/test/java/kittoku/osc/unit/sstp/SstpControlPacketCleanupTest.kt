package kittoku.osc.unit.sstp

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SstpControlPacketCleanupTest {
    @Test
    fun connectAckDisposesNonceAfterSessionCopy() {
        val packet = SstpCallConnectAck()
        packet.request.nonce.fill(0x5A)

        packet.clearPayloadData()

        assertArrayEquals(ByteArray(32), packet.request.nonce)
    }

    @Test
    fun callConnectedDisposesAllCryptoBindingArrays() {
        val packet = SstpCallConnected()
        packet.binding.nonce.fill(0x11)
        packet.binding.certHash.fill(0x22)
        packet.binding.compoundMac.fill(0x33)

        packet.clearPayloadData()

        assertArrayEquals(ByteArray(32), packet.binding.nonce)
        assertArrayEquals(ByteArray(32), packet.binding.certHash)
        assertArrayEquals(ByteArray(32), packet.binding.compoundMac)
    }

    @Test
    fun negativeAckDisposesStatusAndTrailingPayloads() {
        val packet = SstpCallConnectNak()
        val status = StatusInfo().also { it.holder = byteArrayOf(1, 2, 3) }
        packet.statusInfos.add(status)
        packet.holder = byteArrayOf(4, 5, 6)

        packet.clearPayloadData()

        assertArrayEquals(ByteArray(0), status.holder)
        assertArrayEquals(ByteArray(0), packet.holder)
        org.junit.Assert.assertTrue(packet.statusInfos.isEmpty())
    }

    @Test
    fun terminatePacketDisposesOptionalStatusInfo() {
        val packet = SstpCallAbort()
        val status = StatusInfo().also { it.holder = byteArrayOf(7, 8) }
        packet.statusInfo = status

        packet.clearPayloadData()

        assertArrayEquals(ByteArray(0), status.holder)
        org.junit.Assert.assertNull(packet.statusInfo)
    }
}
