package kittoku.osc.terminal

import android.os.Build
import android.net.IpPrefix
import android.os.ParcelFileDescriptor
import kittoku.osc.ControlMessage
import kittoku.osc.Result
import kittoku.osc.SharedBridge
import kittoku.osc.Where
import kittoku.osc.extension.toHexByteArray
import vn.unlimit.routing.IpCidr
import vn.unlimit.routing.RoutePlanner
import kittoku.osc.preference.LIST_TYPE_ALLOWED
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.accessor.getStringPrefValue
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer


internal class IPTerminal(private val bridge: SharedBridge) {
    private var fd: ParcelFileDescriptor? = null

    private val includedRoutesV4 = mutableListOf<IpCidr>()
    private val includedRoutesV6 = mutableListOf<IpCidr>()

    private var inputStream: FileInputStream? = null
    private var outputStream: FileOutputStream? = null

    private val doEnableAppBasedRule = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ENABLE_APP_BASED_RULE, bridge.prefs)
    private val isAllowedList = getStringPrefValue(OscPrefKey.ROUTE_APP_LIST_TYPE, bridge.prefs) == LIST_TYPE_ALLOWED
    private val doAddDefaultRoute = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ADD_DEFAULT_ROUTE, bridge.prefs)
    private val doRoutePrivateAddresses = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ROUTE_PRIVATE_ADDRESSES, bridge.prefs)
    private val doUseCustomDNSServer = getBooleanPrefValue(OscPrefKey.DNS_DO_USE_CUSTOM_SERVER, bridge.prefs)
    private val doAddCustomRoutes = getBooleanPrefValue(OscPrefKey.ROUTE_DO_ADD_CUSTOM_ROUTES, bridge.prefs)

    internal suspend fun initialize() {
        if (bridge.PPP_IPv4_ENABLED) {
            if (bridge.currentIPv4.contentEquals(ByteArray(4))) {
                bridge.controlMailbox.send(ControlMessage(Where.IPv4, Result.ERR_INVALID_ADDRESS))
                return
            }

            InetAddress.getByAddress(bridge.currentIPv4).also {
                bridge.builder.addAddress(it, 32)
            }

            if (doUseCustomDNSServer) {
                // A blank field is allowed by Settings; never pass an empty
                // resolver to VpnService.Builder. Fall back independently so
                // one valid custom address is preserved when the other is blank.
                val primaryDns = getStringPrefValue(OscPrefKey.DNS_CUSTOM_ADDRESS, bridge.prefs)
                    .takeIf { it.isNotBlank() } ?: "9.9.9.9"
                val secondaryDns = getStringPrefValue(OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY, bridge.prefs)
                    .takeIf { it.isNotBlank() } ?: "149.112.112.112"
                bridge.builder.addDnsServer(primaryDns)
                bridge.builder.addDnsServer(secondaryDns)
            }

            if (!bridge.currentProposedDNS.contentEquals(ByteArray(4))) {
                InetAddress.getByAddress(bridge.currentProposedDNS).also {
                    bridge.builder.addDnsServer(it)
                }
            }

            // Fallback: if no DNS was configured at all, use public DNS to avoid DNS leaks
            if (!doUseCustomDNSServer && bridge.currentProposedDNS.contentEquals(ByteArray(4))) {
                bridge.builder.addDnsServer("8.8.8.8")
                bridge.builder.addDnsServer("8.8.4.4")
            }

            setIPv4BasedRouting()
        }

        // IPv6 is optional: if the server never negotiated an IPv6CP
        // interface identifier, keep the connection IPv4-only instead of aborting.
        if (bridge.PPP_IPv6_ENABLED && !bridge.currentIPv6.contentEquals(ByteArray(8))) {
            ByteArray(16).also { // for link local addresses
                "FE80".toHexByteArray().copyInto(it)
                ByteArray(6).copyInto(it, destinationOffset = 2)
                bridge.currentIPv6.copyInto(it, destinationOffset = 8)
                bridge.builder.addAddress(InetAddress.getByAddress(it), 64)
            }

            // Source the tunnel from the per-install ULA so the server's NAT66
            // (fd00::/8) can route IPv6; a link-local address alone can never
            // reach off-link hosts. A bad ULA must not take down the tunnel.
            if (bridge.homeUlaV6.isNotEmpty()) {
                try {
                    InetAddress.getByName(bridge.homeUlaV6).also {
                        bridge.builder.addAddress(it, 64)
                    }
                } catch (_: Exception) {
                }
            }

            setIPv6BasedRouting()
        }

        if (doAddCustomRoutes) {
            // A malformed custom route must not leave a partially configured TUN
            // active. addCustomRoutes() reports the parsing error; abort setup so
            // the caller can handle the failed initialization.
            if (!addCustomRoutes()) return
        }

        installPlannedRoutes()

        if (doEnableAppBasedRule) {
            addAppBasedRules()
        }

        if (bridge.excludedApps.isNotEmpty()) {
            addExcludedAppRules()
        }

        bridge.builder.setMtu(bridge.PPP_MTU)
        bridge.builder.setBlocking(true)

        fd = bridge.builder.establish()!!.also {
            inputStream = FileInputStream(it.fileDescriptor)
            outputStream = FileOutputStream(it.fileDescriptor)
        }

        bridge.controlMailbox.send(ControlMessage(Where.IP, Result.PROCEEDED))
    }

    private fun setIPv4BasedRouting() {
        if (doAddDefaultRoute) {
            includedRoutesV4 += IpCidr.parse("0.0.0.0/0")!!
        }

        if (doRoutePrivateAddresses) {
            includedRoutesV4 += listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
                .mapNotNull { IpCidr.parse(it) }
        }
    }

    private fun setIPv6BasedRouting() {
        if (doAddDefaultRoute) {
            includedRoutesV6 += IpCidr.parse("::/0")!!
        }

        if (doRoutePrivateAddresses) {
            includedRoutesV6 += IpCidr.parse("fc00::/7")!!
        }
    }

    /**
     * Install the complete SSTP route set once all base and custom routes have
     * been collected. API 33+ uses native exclusions; API 24-32 gets a bounded
     * positive-route complement. Invalid input or overflow keeps the original
     * included routes, so the VPN remains the safe default.
     */
    private fun installPlannedRoutes() {
        val bypass = bridge.service.getSplitRoutingBypassCidrs().map { IpCidr.parse(it) }
        if (bypass.any { it == null }) {
            includedRoutesV4.forEach { bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength) }
            includedRoutesV6.forEach { bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength) }
            return
        }
        val bypass4 = bypass.filterNotNull().filter { it.isIpv4 }
        val bypass6 = bypass.filterNotNull().filterNot { it.isIpv4 }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            includedRoutesV4.forEach {
                bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength)
            }
            includedRoutesV6.forEach {
                bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength)
            }
            if (includedRoutesV4.isNotEmpty()) bypass4.forEach {
                bridge.builder.excludeRoute(IpPrefix(InetAddress.getByAddress(it.addressBytes), it.prefixLength))
            }
            if (includedRoutesV6.isNotEmpty()) bypass6.forEach {
                bridge.builder.excludeRoute(IpPrefix(InetAddress.getByAddress(it.addressBytes), it.prefixLength))
            }
            return
        }

        val result4 = RoutePlanner.subtract(includedRoutesV4, bypass4)
        val result6 = RoutePlanner.subtract(includedRoutesV6, bypass6)
        val routes4 = if (result4.exceededLimit || result6.exceededLimit) includedRoutesV4 else result4.routes
        val routes6 = if (result4.exceededLimit || result6.exceededLimit) includedRoutesV6 else result6.routes
        routes4.forEach {
            bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength)
        }
        routes6.forEach {
            bridge.builder.addRoute(InetAddress.getByAddress(it.addressBytes), it.prefixLength)
        }
    }

    private fun addAppBasedRules() {
        bridge.selectedApps.forEach {
            if (isAllowedList) {
                bridge.builder.addAllowedApplication(it.packageName)
            } else {
                bridge.builder.addDisallowedApplication(it.packageName)
            }
        }

        // Auto Mode's liveness probe runs from this app's UID and must traverse
        // the SSTP TUN. In allow-list mode Android excludes every app not named
        // by addAllowedApplication(), including the VPN app itself. OpenVPN
        // explicitly adds self when no app is allowed; SSTP must preserve the
        // same invariant even when the user selected other apps.
        if (isAllowedList) {
            val selfPackage = bridge.service.packageName
            if (bridge.selectedApps.none { it.packageName == selfPackage }) {
                bridge.builder.addAllowedApplication(selfPackage)
            }
        }
    }

    private fun addExcludedAppRules() {
        // v1.0.47 (§1.6.40): the app's OWN package is skipped. The
        // `ROUTE_EXCLUDED_APPS` set is written from the `excluded_app` table,
        // which always contains the hidden "Self" row; applying it made every
        // socket the collector bound to the VPN network fail with
        // `EPERM (Operation not permitted)`. Per-request binding (v1.0.45)
        // already isolates management traffic. User-added exclusions are
        // applied unchanged.
        val selfPackage = bridge.service.packageName
        bridge.excludedApps
            .filterNot { it == selfPackage }
            .forEach { bridge.builder.addDisallowedApplication(it) }
    }

    private suspend fun addCustomRoutes(): Boolean {
        getStringPrefValue(OscPrefKey.ROUTE_CUSTOM_ROUTES, bridge.prefs).split("\n").filter { it.isNotEmpty() }.forEach {
            val parsed = it.split("/")
            if (parsed.size != 2) {
                bridge.controlMailbox.send(ControlMessage(Where.ROUTE, Result.ERR_PARSING_FAILED))
                return false
            }

            val cidr = IpCidr.parse(it)
            if (cidr == null) {
                bridge.controlMailbox.send(ControlMessage(Where.ROUTE, Result.ERR_PARSING_FAILED))
                return false
            }
            if (cidr.isIpv4) includedRoutesV4 += cidr else includedRoutesV6 += cidr
        }

        return true
    }

    internal fun writePacket(start: Int, size: Int, buffer: ByteBuffer) {
        // nothing will be written until initialized
        // the position won't be changed
        outputStream?.write(buffer.array(), start, size)
    }

    internal fun readPacket(buffer: ByteBuffer) {
        buffer.clear()
        buffer.position(inputStream?.read(buffer.array(), 0, bridge.PPP_MTU) ?: buffer.position())
        buffer.flip()
    }

    internal fun close() {
        fd?.close()
    }
}
