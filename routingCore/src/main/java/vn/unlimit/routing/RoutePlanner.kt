package vn.unlimit.routing

/**
 * Computes positive TUN routes that preserve the included route set while
 * carving bypass networks out of it. This is needed on Android API 24–32,
 * where VpnService.Builder has no excludeRoute().
 */
object RoutePlanner {
    data class Result(
        val routes: List<IpCidr>,
        val exceededLimit: Boolean
    )

    fun subtract(
        includedRoutes: Collection<IpCidr>,
        bypassRoutes: Collection<IpCidr>,
        maxRoutes: Int = DEFAULT_MAX_ROUTES
    ): Result {
        require(maxRoutes > 0) { "maxRoutes must be positive" }
        var current = includedRoutes.distinct()
        for (excluded in bypassRoutes.distinct()) {
            val next = ArrayList<IpCidr>()
            for (route in current) {
                next += route.subtract(excluded)
                if (next.size > maxRoutes) {
                    // Fail closed: return the original VPN routes rather than
                    // accidentally sending more traffic outside the tunnel.
                    return Result(includedRoutes.distinct(), true)
                }
            }
            current = next
        }
        return Result(current.distinct(), false)
    }

    const val DEFAULT_MAX_ROUTES = 1024
}
