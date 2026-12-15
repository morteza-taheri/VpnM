package kittoku.osc.client.ppp.auth

import kittoku.osc.cipher.hashMd4
import kittoku.osc.extension.toHexString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MSCHAPV2Rfc2759VectorTest {
    private fun hex(value: String): ByteArray {
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun derivesClientHlakInSendThenReceiveOrder() {
        val masterKey = hex("FDECE3717A8C838CB388E527AE3CDD31")
        val masterKeyBefore = masterKey.copyOf()

        val hlak = calculateMSCHAPV2Hlak(masterKey)

        assertEquals(
            "D5F0E9521E3EA9589645E86051C822268B7CDC149B993A1BA118CB153F56DCCB",
            hlak.toHexString()
        )
        assertArrayEquals(masterKeyBefore, masterKey)
        assertEquals(32, hlak.size)
    }

    @Test
    fun matchesRfc2759SectionNineKnownAnswerVector() {
        val passwordHash = hashMd4("clientPass".toByteArray(Charsets.UTF_16LE))
        val passwordHashBefore = passwordHash.copyOf()
        val passwordHashHash = hashMd4(passwordHash)
        val authenticatorChallenge = hex("5B5D7C7D7B3F2F3E3C2C602132262628")
        val peerChallenge = hex("21402324255E262A28295F2B3A337C7E")

        assertEquals("44EBBA8D5312B8D611474411F56989AE", passwordHash.toHexString())
        assertEquals("41C00C584BD2D91C4017A2A12FA59F3F", passwordHashHash.toHexString())

        val challenge = calculateMSCHAPV2ChallengeHash(peerChallenge, authenticatorChallenge, "User")
        assertEquals("D02E4386BCE91226", challenge.toHexString())
        val domainQualifiedChallenge = calculateMSCHAPV2ChallengeHash(
            peerChallenge,
            authenticatorChallenge,
            "DOMAIN" + 92.toChar() + "User"
        )
        assertEquals(challenge.toHexString(), domainQualifiedChallenge.toHexString())

        val ntResponse = calculateMSCHAPV2NTResponse(passwordHash, challenge)
        assertEquals(
            "82309ECD8D708B5EA08FAA3981CD83544233114A3D85D6DF",
            ntResponse.toHexString()
        )
        assertArrayEquals(passwordHashBefore, passwordHash)

        val authenticatorResponse = calculateMSCHAPV2AuthenticatorResponse(
            passwordHashHash,
            ntResponse,
            challenge
        )
        assertEquals(
            "407A5589115FD0D6209F510FE9C04566932CDA56",
            authenticatorResponse.toHexString()
        )

        val masterKey = calculateMSCHAPV2MasterKey(passwordHashHash, ntResponse)
        assertEquals("FDECE3717A8C838CB388E527AE3CDD31", masterKey.toHexString())
    }
}
