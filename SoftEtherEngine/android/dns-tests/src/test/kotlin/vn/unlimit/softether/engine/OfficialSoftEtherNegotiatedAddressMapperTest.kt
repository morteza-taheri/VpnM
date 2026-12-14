package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class OfficialSoftEtherNegotiatedAddressMapperTest {
    @Test
    fun mapsIpv4AndIpv6InterfaceAddressesWithoutMappingDnsOrRoutes() {
        val result = OfficialSoftEtherNegotiatedAddressMapper.map(
            ipv4Info = arrayOf(
                "10.20.30.40",
                "255.255.255.0",
                "10.20.30.1",
                "1.1.1.1",
                "8.8.8.8",
                "192.0.2.0/24@10.20.30.1;"
            ),
            ipv6Info = arrayOf(
                "2001:db8:1::10",
                "64",
                "fe80::1",
                "2001:db8:1::",
                "2001:4860:4860::8888"
            ),
            useIpv4 = true,
            useIpv6 = true
        )

        assertEquals("10.20.30.40", result.ipv4Address)
        assertEquals(24, result.ipv4PrefixLength)
        assertEquals("2001:db8:1::10", result.ipv6Address)
        assertEquals(64, result.ipv6PrefixLength)
        assertEquals("2001:db8:1::", result.ipv6RoutedPrefix)
    }

    @Test
    fun ipv4OnlyDoesNotRequireOrInventIpv6Settings() {
        val result = OfficialSoftEtherNegotiatedAddressMapper.map(
            ipv4Info = arrayOf("10.0.0.8", "255.255.0.0", "", "", "", ""),
            ipv6Info = null,
            useIpv4 = true,
            useIpv6 = false
        )

        assertEquals("10.0.0.8", result.ipv4Address)
        assertEquals(16, result.ipv4PrefixLength)
        assertNull(result.ipv6Address)
        assertNull(result.ipv6PrefixLength)
        assertNull(result.ipv6RoutedPrefix)
    }

    @Test
    fun ipv6OnlyDoesNotRequireOrInventIpv4Settings() {
        val result = OfficialSoftEtherNegotiatedAddressMapper.map(
            ipv4Info = null,
            ipv6Info = arrayOf("2001:db8::5", "128", "", "", ""),
            useIpv4 = false,
            useIpv6 = true
        )

        assertNull(result.ipv4Address)
        assertNull(result.ipv4PrefixLength)
        assertEquals("2001:db8::5", result.ipv6Address)
        assertEquals(128, result.ipv6PrefixLength)
    }

    @Test
    fun acceptsRouterAdvertisementPrefixWithoutAutonomousIpv6Address() {
        val result = OfficialSoftEtherNegotiatedAddressMapper.map(
            ipv4Info = null,
            ipv6Info = arrayOf("", "64", "fe80::1", "2001:db8:abcd::", "2001:4860:4860::8888"),
            useIpv4 = false,
            useIpv6 = true
        )

        // RFC 4861 allows a routed prefix without granting SLAAC address creation.
        assertNull(result.ipv6Address)
        assertEquals(64, result.ipv6PrefixLength)
        assertEquals("2001:db8:abcd::", result.ipv6RoutedPrefix)
    }

    @Test
    fun rejectsMalformedArrayShapesAndMissingEnabledFamilies() {
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                arrayOf("10.0.0.1"), null, useIpv4 = true, useIpv6 = false
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, null, useIpv4 = true, useIpv6 = false
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, arrayOf("2001:db8::1"), useIpv4 = false, useIpv6 = true
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, null, useIpv4 = false, useIpv6 = false
            )
        }
    }

    @Test
    fun rejectsMalformedIpv4AddressAndNonContiguousMask() {
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                arrayOf("10.0.0.999", "255.255.255.0", "", "", "", ""),
                null, useIpv4 = true, useIpv6 = false
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                arrayOf("10.0.0.1", "255.0.255.0", "", "", "", ""),
                null, useIpv4 = true, useIpv6 = false
            )
        }
    }

    @Test
    fun rejectsMalformedIpv6AddressPrefixAndRoutedPrefix() {
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, arrayOf("2001:db8::zz", "64", "", "", ""),
                useIpv4 = false, useIpv6 = true
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, arrayOf("2001:db8::1", "129", "", "", ""),
                useIpv4 = false, useIpv6 = true
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OfficialSoftEtherNegotiatedAddressMapper.map(
                null, arrayOf("2001:db8::1", "64", "", "192.0.2.1", ""),
                useIpv4 = false, useIpv6 = true
            )
        }
    }

    @Test
    fun acceptsAnEmptyOptionalIpv6RoutedPrefix() {
        val result = OfficialSoftEtherNegotiatedAddressMapper.map(
            null, arrayOf("2001:db8::1", "64", "fe80::1", "", ""),
            useIpv4 = false, useIpv6 = true
        )
        assertNull(result.ipv6RoutedPrefix)
    }
}
