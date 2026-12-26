package de.blinkt.openvpn.core;

import org.junit.Test;

import java.math.BigInteger;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Collection;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class NetworkSpaceRegressionTest {

    @Test
    public void duplicateSplitPrefixDoesNotCrashAndPreservesLongestPrefixMatch() {
        // Direct 32-bit analogue of the crashing sequence:
        // [0/0(-), 0/4(-), 0/2(+), 10/4(-), 12/3(+)]
        // Previously crashed at NetworkSpace.generateIPList() line 325 with IllegalStateException
        // because splitting 0/0(-) pushed a duplicate 2/3(-) alongside 2/3(+) from 0/2(+).
        NetworkSpace space = new NetworkSpace();
        space.addIP(new CIDRIP("0.0.0.0", 0), false);
        space.addIP(new CIDRIP("0.0.0.0", 4), false);
        space.addIP(new CIDRIP("0.0.0.0", 2), true);
        space.addIP(new CIDRIP("160.0.0.0", 4), false);
        space.addIP(new CIDRIP("192.0.0.0", 3), true);

        TreeSet<NetworkSpace.IpAddress> resolved = space.generateIPList();
        assertNoOverlaps(resolved);

        // 0/4(-) overrides 0/2(+) on 0.0.0.0..15.255.255.255
        assertEquals(false, lookup(resolved, ipV4(0, 0, 0, 1)));
        // 0/2(+) overrides 0/0(-) on 16.0.0.0..63.255.255.255
        assertEquals(true, lookup(resolved, ipV4(16, 0, 0, 0)));
        assertEquals(true, lookup(resolved, ipV4(32, 0, 0, 0)));
        assertEquals(true, lookup(resolved, ipV4(63, 255, 255, 255)));
        // 0/0(-) covers 64.0.0.0..191.255.255.255
        assertEquals(false, lookup(resolved, ipV4(64, 0, 0, 0)));
        assertEquals(false, lookup(resolved, ipV4(165, 1, 2, 3)));
        // 192/3(+) overrides 0/0(-) on 192.0.0.0..223.255.255.255
        assertEquals(true, lookup(resolved, ipV4(192, 0, 0, 1)));
        assertEquals(false, lookup(resolved, ipV4(224, 0, 0, 0)));
    }

    @Test
    public void fullRangeSplitAndOverlappingExclusionsMatchOracle() {
        NetworkSpace space = new NetworkSpace();
        space.addIP(new CIDRIP("0.0.0.0", 0), true);
        space.addIP(new CIDRIP("10.0.0.0", 8), false);
        space.addIP(new CIDRIP("10.10.0.0", 16), true);
        space.addIP(new CIDRIP("10.10.10.10", 32), false);
        space.addIP(new CIDRIP("192.168.0.0", 16), false);
        space.addIP(new CIDRIP("192.168.1.0", 24), true);

        TreeSet<NetworkSpace.IpAddress> resolved = space.generateIPList();
        assertNoOverlaps(resolved);

        assertEquals(true, lookup(resolved, ipV4(1, 1, 1, 1)));
        assertEquals(false, lookup(resolved, ipV4(10, 0, 0, 1)));
        assertEquals(true, lookup(resolved, ipV4(10, 10, 0, 1)));
        assertEquals(false, lookup(resolved, ipV4(10, 10, 10, 10)));
        assertEquals(true, lookup(resolved, ipV4(10, 10, 10, 11)));
        assertEquals(false, lookup(resolved, ipV4(192, 168, 2, 1)));
        assertEquals(true, lookup(resolved, ipV4(192, 168, 1, 42)));

        Collection<NetworkSpace.IpAddress> positive = space.getPositiveIPList();
        for (NetworkSpace.IpAddress ip : positive) {
            assertTrue(ip.networkMask >= 0 && ip.networkMask <= 32);
        }
    }

    @Test
    public void ipv6RoutesResolveWithoutOverlap() throws Exception {
        NetworkSpace space = new NetworkSpace();
        space.addIPv6((Inet6Address) InetAddress.getByName("::"), 0, true);
        space.addIPv6((Inet6Address) InetAddress.getByName("2001:db8::"), 32, false);
        space.addIPv6((Inet6Address) InetAddress.getByName("2001:db8:1::"), 48, true);

        TreeSet<NetworkSpace.IpAddress> resolved = space.generateIPList();
        assertNoOverlaps(resolved);

        assertEquals(true, lookup(resolved, ipv6("2001:4860:4860::8888")));
        assertEquals(false, lookup(resolved, ipv6("2001:db8::1")));
        assertEquals(true, lookup(resolved, ipv6("2001:db8:1::42")));
    }

    @Test
    public void randomizedSmallInputsAlwaysMatchLongestPrefixMatchOracle() {
        Random rng = new Random(20261226L);
        for (int trial = 0; trial < 2000; trial++) {
            NetworkSpace space = new NetworkSpace();
            int count = rng.nextInt(14);
            // Generate networks within 256.0.0.0/8? Better: use full 32-bit prefixes restricted to /28../32 around 10.0.0.0
            for (int i = 0; i < count; i++) {
                int offset = rng.nextInt(16);
                int mask = 28 + rng.nextInt(5); // 28..32 (16-address universe)
                boolean include = rng.nextBoolean();
                CIDRIP cidr = new CIDRIP("10.0.0." + offset, mask);
                cidr.normalise();
                space.addIP(cidr, include);
            }

            TreeSet<NetworkSpace.IpAddress> resolved = space.generateIPList();
            assertNoOverlaps(resolved);

            for (int host = 0; host < 16; host++) {
                BigInteger target = ipV4(10, 0, 0, host);
                Boolean expected = oracleLookup(space.mIpAddresses, target);
                Boolean actual = lookup(resolved, target);
                assertEquals("Mismatch at trial=" + trial + " host=" + host, expected, actual);
            }
        }
    }

    private static Boolean oracleLookup(Collection<NetworkSpace.IpAddress> nets, BigInteger addr) {
        NetworkSpace.IpAddress best = null;
        for (NetworkSpace.IpAddress net : nets) {
            if (net.getFirstAddress().compareTo(addr) <= 0
                    && net.getLastAddress().compareTo(addr) >= 0) {
                if (best == null || net.networkMask > best.networkMask) {
                    best = net;
                }
            }
        }
        return best == null ? null : (best.toString().isEmpty() ? null : isIncluded(best));
    }

    private static boolean isIncluded(NetworkSpace.IpAddress ip) {
        try {
            java.lang.reflect.Field field = NetworkSpace.IpAddress.class.getDeclaredField("included");
            field.setAccessible(true);
            return field.getBoolean(ip);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Boolean lookup(Collection<NetworkSpace.IpAddress> nets, BigInteger addr) {
        for (NetworkSpace.IpAddress net : nets) {
            if (net.getFirstAddress().compareTo(addr) <= 0
                    && net.getLastAddress().compareTo(addr) >= 0) {
                return isIncluded(net);
            }
        }
        return null;
    }

    private static void assertNoOverlaps(TreeSet<NetworkSpace.IpAddress> resolved) {
        BigInteger prevLast = null;
        for (NetworkSpace.IpAddress ip : resolved) {
            if (prevLast != null) {
                assertTrue(
                        "Overlapping CIDR emitted: " + ip + " prevLast=" + prevLast,
                        prevLast.compareTo(ip.getFirstAddress()) < 0
                );
            }
            assertTrue(ip.getFirstAddress().compareTo(ip.getLastAddress()) <= 0);
            prevLast = ip.getLastAddress();
        }
    }

    private static BigInteger ipV4(int a, int b, int c, int d) {
        long val = ((long) a << 24) | ((long) b << 16) | ((long) c << 8) | d;
        return BigInteger.valueOf(val);
    }

    private static BigInteger ipv6(String text) throws Exception {
        byte[] bytes = InetAddress.getByName(text).getAddress();
        BigInteger result = BigInteger.ZERO;
        for (byte b : bytes) {
            result = result.shiftLeft(8).add(BigInteger.valueOf(b & 0xFF));
        }
        return result;
    }
}
