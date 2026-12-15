package kittoku.osc.client

import kittoku.osc.unit.sstp.CERT_HASH_PROTOCOL_SHA1
import kittoku.osc.unit.sstp.CERT_HASH_PROTOCOL_SHA256
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class SstpCryptoBindingVectorTest {
    private fun hex(value: String): ByteArray {
        val compact = value.replace(Regex("\\s+"), "")
        return ByteArray(compact.length / 2) { index ->
            compact.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private fun packet(hashProtocol: Byte, nonce: ByteArray, certificateHash: ByteArray): ByteArray {
        require(nonce.size == 32)
        require(certificateHash.size == if (hashProtocol == CERT_HASH_PROTOCOL_SHA1) 20 else 32)
        return ByteBuffer.allocate(112).apply {
            put(hex("10 01 00 70 00 04 00 01 00 03 00 68"))
            put(byteArrayOf(0, 0, 0, hashProtocol))
            put(nonce)
            put(certificateHash)
            put(ByteArray(32 - certificateHash.size))
            put(ByteArray(32))
        }.array()
    }

    @Test
    fun matchesMicrosoftSha256CryptoBindingKnownAnswer() {
        val hlak = hex("2A 1B B4 0D 55 AB 0F 5E F3 2F 06 F2 B3 CC 73 C4 8F D3 FA C4 1D 7A 13 15 A1 92 28 D9 02 4C A1 64")
        val nonce = hex("41 2B 48 9A EB D7 EC C7 D0 89 66 F2 6B E7 CD 72 B2 31 A0 E9 21 0D 7C 91 B3 08 86 2B 03 44 C4 35")
        val certHash = hex("79 93 EF 31 4C 49 3D AC E9 F0 2D 60 E7 E6 1C 84 B6 69 0A AF E9 D7 AE EA 92 CB BE 8A D5 99 42 2D")
        val actual = calculateSstpCompoundMac(CERT_HASH_PROTOCOL_SHA256, hlak, packet(CERT_HASH_PROTOCOL_SHA256, nonce, certHash))
        assertEquals("52A68EFD8CFFBF52770B8F0FE8EC73716583AF6D611EB6D179B3B20840985449", actual.joinToString("") { "%02X".format(it.toInt() and 0xFF) })
    }

    @Test
    fun matchesMicrosoftSha1CryptoBindingKnownAnswerAndPadding() {
        val hlak = hex("4B 31 28 F4 39 25 D9 00 6E EF B1 C4 E8 65 15 A1 D8 8E 56 BA B3 CA 2B DF 03 73 B7 F5 A8 A1 3B 19")
        val nonce = hex("0F 1A 2D 58 D4 A3 E3 00 0F AD 3C E4 90 6E 07 B7 07 AA 9E 44 1C CE AC 5C BD 7B 2C C1 C9 D8 6C DF")
        val certHash = hex("58 26 B6 29 BD A5 9B 8E 6F D8 DC D2 62 2F D3 4C 53 48 05 A5")
        val actual = calculateSstpCompoundMac(CERT_HASH_PROTOCOL_SHA1, hlak, packet(CERT_HASH_PROTOCOL_SHA1, nonce, certHash))
        assertEquals("69915DD583D8062FEF16F61DB2F03290EC27CB6C", actual.joinToString("") { "%02X".format(it.toInt() and 0xFF) })
    }

    @Test
    fun rejectsNonZeroCompoundMacField() {
        val packet = packet(CERT_HASH_PROTOCOL_SHA256, ByteArray(32), ByteArray(32))
        packet[80] = 1
        assertThrows(IllegalArgumentException::class.java) {
            calculateSstpCompoundMac(CERT_HASH_PROTOCOL_SHA256, ByteArray(32), packet)
        }
    }

    @Test
    fun rejectsHashProtocolMismatch() {
        val packet = packet(CERT_HASH_PROTOCOL_SHA256, ByteArray(32), ByteArray(32))
        assertThrows(IllegalArgumentException::class.java) {
            calculateSstpCompoundMac(CERT_HASH_PROTOCOL_SHA1, ByteArray(32), packet)
        }
    }
}
