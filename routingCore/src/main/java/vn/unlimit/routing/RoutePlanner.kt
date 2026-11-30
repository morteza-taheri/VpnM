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

        val original = includedRoutes.distinct()
        // Enforce the bound even when there are no exclusions. Otherwise a
        // caller can accidentally pass an already oversized route set through
        // this planner and assume it has been validated.
        if (original.size > maxRoutes) return Result(original, true)

        var current = original
        for (excluded in bypassRoutes.distinct()) {
            val next = LinkedHashSet<IpCidr>()
            for (route in current) {
                for (fragment in route.subtract(excluded)) {
                    next.add(fragment)
                    // Check while accumulating rather than after expanding an
                    // entire intermediate list. This keeps memory bounded and
                    // preserves fail-closed behaviour on route explosion.
                    if (next.size > maxRoutes) return Result(original, true)
                }
            }
            current = next.toList()
        }
        return Result(current, false)
    }

    const val DEFAULT_MAX_ROUTES = 1024
}
