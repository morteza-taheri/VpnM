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

/** True only when the peer has supplied a usable 64-bit interface identifier. */
internal fun hasUsableIpv6cpPeerIdentifier(identifier: ByteArray?, localIdentifier: ByteArray): Boolean =
    identifier != null && isValidPppPeerInterfaceIdentifier(identifier, localIdentifier)

/** RFC 5072 §4.1 requires the U/L bit to be zero on a generated NAK suggestion. */
internal fun isValidIpv6cpNakSuggestion(
    suggested: ByteArray,
    currentIdentifier: ByteArray,
    peerIdentifier: ByteArray? = null
): Boolean =
    isValidPppPeerInterfaceIdentifier(suggested, currentIdentifier) &&
        (suggested[0].toInt() and 0x02) == 0 &&
        (peerIdentifier == null || !suggested.contentEquals(peerIdentifier))

internal fun shouldAdoptIpv6cpNakSuggestion(
    suggested: ByteArray,
    currentIdentifier: ByteArray,
    previousSuggestion: ByteArray?,
    peerIdentifier: ByteArray? = null
): Boolean =
    isValidIpv6cpNakSuggestion(suggested, currentIdentifier, peerIdentifier) &&
        (previousSuggestion == null || !suggested.contentEquals(previousSuggestion))

internal class Ipv6cpClient(bridge: SharedBridge) : ConfigClient<Ipv6cpConfigureFrame>(Where.IPV6CP, bridge) {
    private val random = SecureRandom()
    private var lastPeerNakSuggestion: ByteArray? = null
    private var lastPeerRequestIdentifier: ByteArray? = null
    private var lastPeerRequestId: Byte? = null
    private var lastPeerRequestWasMissingIdentifier = false
    private var lastPeerRequestNakSuggestion: ByteArray? = null
    private var peerOmittedIdentifierNakSent = false

    /** IPv6CP may open without IPv6 being usable when the peer omits its IID. */
    internal val hasPeerInterfaceIdentifier: Boolean
        get() = !lastPeerRequestWasMissingIdentifier &&
            hasUsableIpv6cpPeerIdentifier(lastPeerRequestIdentifier, bridge.currentIPv6)

    private fun createFreshLocalIdentifier(excluding: List<ByteArray?>): ByteArray {
        repeat(32) {
            val candidate = normalizeRandomPppInterfaceIdentifier(
                ByteArray(8).also { random.nextBytes(it) }
            )
            if (excluding.none { it != null && candidate.contentEquals(it) }) return candidate
        }
        throw IllegalStateException("Unable to generate a distinct IPv6CP interface identifier")
    }

    private fun createServerIdentifierNak(request: Ipv6cpConfigureFrame, identifier: ByteArray): Ipv6cpConfigureFrame {
        return Ipv6cpConfigureNak().also { nak ->
            nak.id = request.id
            nak.options = Ipv6cpOptionPack().also { options ->
                options.identifierOption = Ipv6cpIdentifierOption().also { identifier.copyInto(it.identifier) }
                options.order = request.options.order.toMutableMap()
                if (!options.order.containsKey(1.toByte())) {
                    options.order[1.toByte()] = (options.order.values.maxOrNull() ?: -1) + 1
                }
            }
        }
    }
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
        val peerIdentifier = request.options.identifierOption?.identifier
        if (peerIdentifier == null) {
            // RFC 5072 §4.1: suggest an IID once when the peer omits the option.
            // If its next Configure-Request still omits it, assume no support.
            if (peerOmittedIdentifierNakSent && request.id != lastPeerRequestId) return null
            peerOmittedIdentifierNakSent = true
            lastPeerRequestIdentifier = null
            lastPeerRequestId = request.id
            lastPeerRequestWasMissingIdentifier = true
            val suggestion = lastPeerRequestNakSuggestion
                ?: createFreshLocalIdentifier(listOf(bridge.currentIPv6)).also {
                    lastPeerRequestNakSuggestion = it.copyOf()
                }
            return createServerIdentifierNak(request, suggestion)
        }

        // A peer that has started including the option is negotiating it;
        // a later new Configure sequence may legitimately need the one-time prompt again.
        peerOmittedIdentifierNakSent = false
        val samePeerRequest = !lastPeerRequestWasMissingIdentifier &&
            lastPeerRequestIdentifier?.contentEquals(peerIdentifier) == true
        if (isValidPppPeerInterfaceIdentifier(peerIdentifier, bridge.currentIPv6)) {
            lastPeerRequestIdentifier = peerIdentifier.copyOf()
            lastPeerRequestId = request.id
            lastPeerRequestWasMissingIdentifier = false
            lastPeerRequestNakSuggestion = null
            return null
        }

        // Reuse a stable suggestion for retransmissions of the same Configure-Request.
        val suggestion = if (samePeerRequest) {
            lastPeerRequestNakSuggestion
        } else null
        val selected = suggestion ?: createFreshLocalIdentifier(
            listOf(bridge.currentIPv6, peerIdentifier)
        ).also {
            lastPeerRequestIdentifier = peerIdentifier.copyOf()
            lastPeerRequestId = request.id
            lastPeerRequestWasMissingIdentifier = false
            lastPeerRequestNakSuggestion = it.copyOf()
        }
        return createServerIdentifierNak(request, selected)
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
        val suggested = nak.options.identifierOption?.identifier
        if (suggested == null) {
            bridge.controlMailbox.send(
                ControlMessage(Where.IPV6CP_IDENTIFIER, Result.ERR_OPTION_REJECTED)
            )
            return
        }
        val previousSuggestion = lastPeerNakSuggestion
        if (shouldAdoptIpv6cpNakSuggestion(
                suggested,
                bridge.currentIPv6,
                previousSuggestion,
                lastPeerRequestIdentifier
            )) {
            suggested.copyInto(bridge.currentIPv6)
        } else {
            // RFC 5072 §4.1: a repeated suggestion requires a newly chosen IID.
            createFreshLocalIdentifier(listOf(bridge.currentIPv6, lastPeerRequestIdentifier, suggested))
                .copyInto(bridge.currentIPv6)
        }
        lastPeerNakSuggestion = suggested.copyOf()
    }

    override suspend fun tryAcceptClientReject(reject: Ipv6cpConfigureFrame) {
        reject.options.identifierOption?.also {
            bridge.controlMailbox.send(
                ControlMessage(Where.IPV6CP_IDENTIFIER, Result.ERR_OPTION_REJECTED)
            )
        }
    }
}
