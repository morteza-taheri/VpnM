package kittoku.osc.client.ppp

import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.normalizeRandomPppInterfaceIdentifier
import kittoku.osc.unit.ppp.Ipv6cpConfigureAck
import kittoku.osc.unit.ppp.Ipv6cpConfigureFrame
import kittoku.osc.unit.ppp.Ipv6cpConfigureNak
import kittoku.osc.unit.ppp.Ipv6cpConfigureReject
import kittoku.osc.unit.ppp.Ipv6cpConfigureRequest
import kittoku.osc.unit.ppp.option.Ipv6cpIdentifierOption
import kittoku.osc.unit.ppp.option.Ipv6cpOptionPack
import java.security.SecureRandom


internal fun isValidPppPeerInterfaceIdentifier(identifier: ByteArray, localIdentifier: ByteArray): Boolean =
    identifier.size == 8 &&
        localIdentifier.size == 8 &&
        identifier.any { it != 0.toByte() } &&
        !identifier.contentEquals(localIdentifier)

internal class Ipv6cpClient(bridge: SharedBridge) : ConfigClient<Ipv6cpConfigureFrame>(Where.IPV6CP, bridge) {
    private val random = SecureRandom()
    override fun tryCreateServerReject(request: Ipv6cpConfigureFrame): Ipv6cpConfigureFrame? {
        val reject = Ipv6cpOptionPack()

        if (request.options.unknownOptions.isNotEmpty()) {
            reject.unknownOptions = request.options.unknownOptions
        }

        return if (reject.allOptions.isNotEmpty()) {
            Ipv6cpConfigureReject().also {
                it.id = request.id
                it.options = reject
                it.options.order = request.options.order
            }
        } else null
    }

    override fun tryCreateServerNak(request: Ipv6cpConfigureFrame): Ipv6cpConfigureFrame? {
        val peerIdentifier = request.options.identifierOption?.identifier ?: return null
        if (isValidPppPeerInterfaceIdentifier(peerIdentifier, bridge.currentIPv6)) return null

        // RFC 5072 requires the two PPP endpoints to negotiate distinct,
        // non-zero interface identifiers. Replace a zero or duplicate peer IID.
        val suggestedIdentifier = createSuggestedPeerIdentifier(peerIdentifier)
        return Ipv6cpConfigureNak().also { nak ->
            nak.id = request.id
            nak.options = Ipv6cpOptionPack().also { options ->
                options.identifierOption = Ipv6cpIdentifierOption().also {
                    suggestedIdentifier.copyInto(it.identifier)
                }
                options.order = request.options.order.toMutableMap()
            }
        }
    }

    private fun createSuggestedPeerIdentifier(peerIdentifier: ByteArray): ByteArray {
        repeat(16) {
            val candidate = normalizeRandomPppInterfaceIdentifier(
                ByteArray(8).also { random.nextBytes(it) }
            )
            if (!candidate.contentEquals(bridge.currentIPv6) &&
                !candidate.contentEquals(peerIdentifier)) {
                return candidate
            }
        }
        throw IllegalStateException("Unable to generate a distinct IPv6CP peer identifier")
    }

    override fun createServerAck(request: Ipv6cpConfigureFrame): Ipv6cpConfigureFrame {
        return Ipv6cpConfigureAck().also {
            it.id = request.id
            it.options = request.options
        }
    }

    override fun createClientRequest(): Ipv6cpConfigureFrame {
        val request = Ipv6cpConfigureRequest()

        request.options.identifierOption = Ipv6cpIdentifierOption().also {
            bridge.currentIPv6.copyInto(it.identifier)
        }

        return request
    }

    override suspend fun tryAcceptClientNak(nak: Ipv6cpConfigureFrame) {
        nak.options.identifierOption?.also {
            if (!isValidPppPeerInterfaceIdentifier(it.identifier, bridge.currentIPv6)) {
                bridge.controlMailbox.send(
                    ControlMessage(Where.IPV6CP_IDENTIFIER, Result.ERR_OPTION_REJECTED)
                )
            } else {
                it.identifier.copyInto(bridge.currentIPv6)
            }
        }
    }

    override suspend fun tryAcceptClientReject(reject: Ipv6cpConfigureFrame) {
        reject.options.identifierOption?.also {
            bridge.controlMailbox.send(
                ControlMessage(Where.IPV6CP_IDENTIFIER, Result.ERR_OPTION_REJECTED)
            )
        }
    }
}
