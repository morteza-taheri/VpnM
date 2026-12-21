package vn.unlimit.vpngate.automode

import java.net.InetAddress

/**
 * Pure longest-prefix route evaluator for active liveness destinations.
 *
 * The Android adapter must pass routes from the exact VPN Network whose
 * NetworkCapabilities owner UID equals this app. This class deliberately
 * knows nothing about Android classes so prefix selection is JVM-testable.
 *
 * Android RouteInfo route types use the Linux values: UNICAST=1, UNREACHABLE=7,
 * THROW=9. Unknown route types fail closed.
 */
internal object ProbeRouteEligibility {

    const val RTN_UNICAST = 1
    const val RTN_UNREACHABLE = 7
    const val RTN_THROW = 9

    data class Route(
        val destinationAddress: String,
        val prefixLength: Int,
        val routeType: Int,
    )

    enum class Decision {
        VPN_UNICAST,
        BYPASSED,
        UNREACHABLE,
        NO_MATCH,
        INVALID_TARGET,
        AMBIGUOUS,
    }

    /**
     * Returns the decision made by the most-specific matching route.
     * Equal-length conflicting winners are ambiguous and never authorize I/O.
     */
    fun evaluate(targetAddress: String, routes: List<Route>): Decision {
        val target = parseNumericAddress(targetAddress) ?: return Decision.INVALID_TARGET
        val matching = routes.mapNotNull { route ->
            val destination = parseNumericAddress(route.destinationAddress) ?: return@mapNotNull null
            if (destination.size != target.size) return@mapNotNull null
            val maxPrefix = destination.size * 8
            if (route.prefixLength !in 0..maxPrefix) return@mapNotNull null
            if (matches(target, destination, route.prefixLength)) route else null
        }
        if (matching.isEmpty()) return Decision.NO_MATCH
        val longest = matching.maxOf { it.prefixLength }
        val winners = matching.filter { it.prefixLength == longest }
            .map { it.routeType }.distinct()
        if (winners.size != 1) return Decision.AMBIGUOUS
        return when (winners.single()) {
            RTN_UNICAST -> Decision.VPN_UNICAST
            RTN_THROW -> Decision.BYPASSED
            RTN_UNREACHABLE -> Decision.UNREACHABLE
            else -> Decision.AMBIGUOUS
        }
    }

    fun eligibleTargets(targets: List<String>, routes: List<Route>): List<String> =
        targets.distinct().filter { evaluate(it, routes) == Decision.VPN_UNICAST }

    private fun matches(target: ByteArray, network: ByteArray, prefixLength: Int): Boolean {
        val wholeBytes = prefixLength / 8
        val remainingBits = prefixLength % 8
        for (i in 0 until wholeBytes) {
            if (target[i] != network[i]) return false
        }
        if (remainingBits == 0) return true
        val mask = (0xff shl (8 - remainingBits)) and 0xff
        return (target[wholeBytes].toInt() and 0xff and mask) ==
            (network[wholeBytes].toInt() and 0xff and mask)
    }

    /** Accept numeric IPv4/IPv6 literals only; never perform DNS in route selection. */
    private fun parseNumericAddress(value: String): ByteArray? {
        val text = value.trim()
        if (text.isEmpty()) return null
        if (text.contains(':')) {
            if (!text.matches(Regex("[0-9a-fA-F:.%]+"))) return null
        } else {
            if (!text.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))) return null
            val octets = text.split('.').map { it.toIntOrNull() ?: return null }
            if (octets.any { it !in 0..255 }) return null
        }
        return runCatching { InetAddress.getByName(text.substringBefore('%')).address }.getOrNull()
    }
}

/** Route-filtered endpoints for one immutable VPN route snapshot. */
internal data class ProbeTargets(
    val tcp: List<Pair<String, Int>>,
    val udp: List<Pair<String, Int>>,
)
