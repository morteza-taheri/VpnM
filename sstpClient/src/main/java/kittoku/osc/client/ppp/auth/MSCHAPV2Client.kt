package kittoku.osc.client.ppp.auth

import kittoku.osc.SharedBridge
import kittoku.osc.cipher.hashMd4
import kittoku.osc.extension.sum
import kittoku.osc.extension.toHexByteArray
import kittoku.osc.extension.toHexString
import kittoku.osc.unit.ppp.auth.ChapMessageField
import kittoku.osc.unit.ppp.auth.ChapValueNameFiled
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec


internal fun isValidMSCHAPV2ServerChallenge(value: ByteArray): Boolean = value.size == 16

private fun decodeMSCHAPV2HexNibble(value: Int): Int = when (value) {
    in '0'.code..'9'.code -> value - '0'.code
    in 'A'.code..'F'.code -> value - 'A'.code + 10
    in 'a'.code..'f'.code -> value - 'a'.code + 10
    else -> -1
}

/**
 * Validates the RFC 2759 authenticator response. Once the fixed-size hex
 * response is syntactically valid, compare the decoded proof in constant time.
 */
internal fun isValidMSCHAPV2SuccessMessage(message: ByteArray, expected: ByteArray): Boolean {
    if (expected.size != 42 || message.size < expected.size) return false
    if (message[0] != 'S'.code.toByte() || message[1] != '='.code.toByte()) return false

    val actualProof = ByteArray(20)
    val expectedProof = ByteArray(20)
    try {
        for (index in 0 until 20) {
            val actualHigh = decodeMSCHAPV2HexNibble(message[2 + index * 2].toInt() and 0xFF)
            val actualLow = decodeMSCHAPV2HexNibble(message[3 + index * 2].toInt() and 0xFF)
            val expectedHigh = decodeMSCHAPV2HexNibble(expected[2 + index * 2].toInt() and 0xFF)
            val expectedLow = decodeMSCHAPV2HexNibble(expected[3 + index * 2].toInt() and 0xFF)
            if (actualHigh < 0 || actualLow < 0 || expectedHigh < 0 || expectedLow < 0) {
                return false
            }
            actualProof[index] = ((actualHigh shl 4) or actualLow).toByte()
            expectedProof[index] = ((expectedHigh shl 4) or expectedLow).toByte()
        }

        if (!MessageDigest.isEqual(actualProof, expectedProof)) return false
        if (message.size == expected.size) return true
        if (message.size <= expected.size + 3) return false

        val suffixPrefix = " M=".toByteArray(Charsets.US_ASCII)
        if (!message.copyOfRange(expected.size, expected.size + suffixPrefix.size).contentEquals(suffixPrefix)) {
            return false
        }

        return message.copyOfRange(expected.size + suffixPrefix.size, message.size)
            .all { (it.toInt() and 0xFF) in 0x20..0x7E }
    } finally {
        actualProof.fill(0)
        expectedProof.fill(0)
    }
}

private fun isEvenBits(value: Int): Boolean {
    var count = 0
    var holder = value
    repeat(8) {
        count += (holder and 1)
        holder = holder ushr 1
    }
    return count % 2 == 0
}

private fun addDESParity(bytes: ByteArray): ByteArray {
    require(bytes.size == 7)
    val buffer = ByteBuffer.allocate(8)
    buffer.position(1)
    buffer.put(bytes)
    buffer.clear()
    var holder = buffer.getLong(0)
    val mask = 0b0111_1111L

    repeat(8) {
        var value = (holder and mask).toInt()
        value = value.shl(1) + if (isEvenBits(value)) 1 else 0
        buffer.put(7 - it, value.toByte())
        holder = holder.ushr(7)
    }
    return buffer.array()
}

internal fun normalizeMSCHAPV2ChallengeUsername(username: String): String =
    username.substringAfterLast(92.toChar())

internal fun calculateMSCHAPV2ChallengeHash(
    peerChallenge: ByteArray,
    authenticatorChallenge: ByteArray,
    username: String
): ByteArray {
    require(peerChallenge.size == 16 && authenticatorChallenge.size == 16)
    val challengeUsername = normalizeMSCHAPV2ChallengeUsername(username)
    val usernameBytes = challengeUsername.toByteArray(Charsets.US_ASCII)
    val fullDigest = try {
        MessageDigest.getInstance("SHA-1").let {
            it.update(peerChallenge)
            it.update(authenticatorChallenge)
            it.update(usernameBytes)
            it.digest()
        }
    } finally {
        usernameBytes.fill(0)
    }
    return try {
        fullDigest.copyOfRange(0, 8)
    } finally {
        fullDigest.fill(0)
    }
}

internal fun calculateMSCHAPV2NTResponse(passwordHash: ByteArray, challenge: ByteArray): ByteArray {
    require(passwordHash.size == 16 && challenge.size == 8)
    val paddedHash = ByteArray(21)
    passwordHash.copyInto(paddedHash)
    try {
        val response = ByteArray(24)
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        repeat(3) { index ->
            val sevenByteKey = paddedHash.copyOfRange(index * 7, (index + 1) * 7)
            val desKey = addDESParity(sevenByteKey)
            try {
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(desKey, "DES"))
                val encryptedBlock = cipher.doFinal(challenge)
                try {
                    encryptedBlock.copyInto(response, index * 8)
                } finally {
                    // The encrypted DES block is part of the derived NT response;
                    // erase the temporary after copying it to the owned result.
                    encryptedBlock.fill(0)
                }
            } finally {
                sevenByteKey.fill(0)
                desKey.fill(0)
            }
        }
        return response
    } finally {
        paddedHash.fill(0)
    }
}

internal fun calculateMSCHAPV2AuthenticatorResponse(
    passwordHashHash: ByteArray,
    ntResponse: ByteArray,
    challenge: ByteArray
): ByteArray {
    require(passwordHashHash.size == 16 && ntResponse.size == 24 && challenge.size == 8)
    val magic1 = sum(
        "4D616769632073657276657220746F20",
        "636C69656E74207369676E696E672063",
        "6F6E7374616E74"
    ).toHexByteArray()
    val magic2 = sum(
        "50616420746F206D616B652069742064",
        "6F206D6F7265207468616E206F6E6520",
        "697465726174696F6E"
    ).toHexByteArray()

    try {
        val firstDigest = MessageDigest.getInstance("SHA-1").let {
            it.update(passwordHashHash)
            it.update(ntResponse)
            it.update(magic1)
            it.digest()
        }
        try {
            return MessageDigest.getInstance("SHA-1").let {
                it.update(firstDigest)
                it.update(challenge)
                it.update(magic2)
                it.digest()
            }
        } finally {
            firstDigest.fill(0)
        }
    } finally {
        magic1.fill(0)
        magic2.fill(0)
    }
}

internal fun calculateMSCHAPV2MasterKey(passwordHashHash: ByteArray, ntResponse: ByteArray): ByteArray {
    require(passwordHashHash.size == 16 && ntResponse.size == 24)
    val magic = sum(
        "5468697320697320746865204D505045",
        "204D6173746572204B6579"
    ).toHexByteArray()
    try {
        val fullDigest = MessageDigest.getInstance("SHA-1").let {
            it.update(passwordHashHash)
            it.update(ntResponse)
            it.update(magic)
            it.digest()
        }
        try {
            return fullDigest.copyOfRange(0, 16)
        } finally {
            fullDigest.fill(0)
        }
    } finally {
        magic.fill(0)
    }
}

internal fun <T> withPasswordHash(password: String, block: (ByteArray) -> T): T {
    val passwordBytes = password.toByteArray(Charsets.UTF_16LE)
    try {
        val passwordHash = hashMd4(passwordBytes)
        try {
            return block(passwordHash)
        } finally {
            passwordHash.fill(0)
        }
    } finally {
        passwordBytes.fill(0)
    }
}

internal fun <T> withPasswordHashHash(password: String, block: (ByteArray) -> T): T {
    val passwordBytes = password.toByteArray(Charsets.UTF_16LE)
    try {
        val passwordHash = hashMd4(passwordBytes)
        try {
            val passwordHashHash = hashMd4(passwordHash)
            try {
                return block(passwordHashHash)
            } finally {
                passwordHashHash.fill(0)
            }
        } finally {
            passwordHash.fill(0)
        }
    } finally {
        passwordBytes.fill(0)
    }
}

internal fun calculateMSCHAPV2Hlak(masterKey: ByteArray): ByteArray {
    require(masterKey.size == 16)
    val magic2 = sum(
        "4F6E2074686520636C69656E74207369",
        "64652C20746869732069732074686520",
        "73656E64206B65793B206F6E20746865",
        "2073657276657220736964652C206974",
        "20697320746865207265636569766520",
        "6B65792E"
    ).toHexByteArray()
    val magic3 = sum(
        "4F6E2074686520636C69656E74207369",
        "64652C20746869732069732074686520",
        "72656365697665206B65793B206F6E20",
        "7468652073657276657220736964652C",
        "206974206973207468652073656E6420",
        "6B65792E"
    ).toHexByteArray()
    val pad1 = ByteArray(40)
    val pad2 = ByteArray(40) { 0xF2.toByte() }

    fun deriveKey(magic: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update(masterKey)
        digest.update(pad1)
        digest.update(magic)
        digest.update(pad2)
        val fullDigest = digest.digest()
        return try {
            fullDigest.copyOfRange(0, 16)
        } finally {
            fullDigest.fill(0)
        }
    }

    try {
        // RFC 3079's Magic2 is the client-side send key; Magic3 is
        // the client-side receive key. SSTP Client HLAK preserves that order.
        val masterSendKey = deriveKey(magic2)
        try {
            val masterReceiveKey = deriveKey(magic3)
            try {
                return masterSendKey + masterReceiveKey
            } finally {
                masterReceiveKey.fill(0)
            }
        } finally {
            masterSendKey.fill(0)
        }
    } finally {
        magic2.fill(0)
        magic3.fill(0)
        pad1.fill(0)
        pad2.fill(0)
    }
}

internal class MSCHAPV2SecretBuffers {
    val serverChallenge = ByteArray(16)
    val clientChallenge = ByteArray(16)
    val clientResponse = ByteArray(24)

    fun clear() {
        serverChallenge.fill(0)
        clientChallenge.fill(0)
        clientResponse.fill(0)
    }

    fun isCleared(): Boolean =
        serverChallenge.all { it == 0.toByte() } &&
            clientChallenge.all { it == 0.toByte() } &&
            clientResponse.all { it == 0.toByte() }
}

internal class MSCHAPV2Client(private val bridge: SharedBridge) {
    private val secrets = MSCHAPV2SecretBuffers()

    internal fun processChallenge(challenge: ChapValueNameFiled): ChapValueNameFiled {
        require(isValidMSCHAPV2ServerChallenge(challenge.value)) { "MS-CHAPv2 server challenge must be exactly 16 bytes" }
        challenge.value.copyInto(secrets.serverChallenge)
        prepareClientResponse()

        return ChapValueNameFiled().also {
            it.name = bridge.HOME_USERNAME.toByteArray(Charsets.US_ASCII)
            it.value = ByteArray(49)
            secrets.clientChallenge.copyInto(it.value)
            secrets.clientResponse.copyInto(it.value, destinationOffset = 24)
        }
    }

    internal fun verifyAuthenticator(success: ChapMessageField): Boolean {
        val expected = ("S=" + checkServerResponseValue()).toByteArray(Charsets.US_ASCII)
        return try {
            isValidMSCHAPV2SuccessMessage(success.message, expected)
        } finally {
            expected.fill(0)
        }
    }

    private fun prepareClientResponse() {
        SecureRandom().nextBytes(secrets.clientChallenge)
        val challenge = calculateMSCHAPV2ChallengeHash(
            secrets.clientChallenge,
            secrets.serverChallenge,
            bridge.HOME_USERNAME
        )
        try {
            withPasswordHash(bridge.HOME_PASSWORD) { passwordHash ->
                val response = calculateMSCHAPV2NTResponse(passwordHash, challenge)
                try {
                    response.copyInto(secrets.clientResponse)
                } finally {
                    response.fill(0)
                }
            }
        } finally {
            challenge.fill(0)
        }
    }

    private fun checkServerResponseValue(): String {
        val challenge = calculateMSCHAPV2ChallengeHash(
            secrets.clientChallenge,
            secrets.serverChallenge,
            bridge.HOME_USERNAME
        )
        try {
            return withPasswordHashHash(bridge.HOME_PASSWORD) { passwordHashHash ->
                val proof = calculateMSCHAPV2AuthenticatorResponse(
                    passwordHashHash,
                    secrets.clientResponse,
                    challenge
                )
                try {
                    proof.toHexString()
                } finally {
                    proof.fill(0)
                }
            }
        } finally {
            challenge.fill(0)
        }
    }

    internal fun prepareHlak() {
        withPasswordHashHash(bridge.HOME_PASSWORD) { passwordHashHash ->
            val masterKey = calculateMSCHAPV2MasterKey(passwordHashHash, secrets.clientResponse)
            try {
                bridge.hlak = calculateMSCHAPV2Hlak(masterKey)
            } finally {
                masterKey.fill(0)
            }
        }
    }


    internal fun clearSecrets() = secrets.clear()
}
