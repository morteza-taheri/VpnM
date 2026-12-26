/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import android.annotation.TargetApi;
import android.net.IpPrefix;
import android.os.Build;

import androidx.annotation.NonNull;

import java.lang.annotation.Target;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Deque;
import java.util.Comparator;
import java.util.Collections;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Locale;
import java.util.TreeSet;
import java.util.Vector;

import de.blinkt.openvpn.BuildConfig;



public class NetworkSpace {

    static void assertTrue(boolean f)
    {
        if (!f)
            throw new IllegalStateException();
    }

    static class IpAddress implements Comparable<IpAddress> {
        private BigInteger netAddress;
        public int networkMask;
        private boolean included;
        private boolean isV4;
        private BigInteger firstAddress;
        private BigInteger lastAddress;


        /**
         * sorts the networks with following criteria:
         * 1. compares first 1 of the network
         * 2. smaller networks are returned as smaller
         */
        @Override
        public int compareTo(@NonNull IpAddress another) {
            int comp = getFirstAddress().compareTo(another.getFirstAddress());
            if (comp != 0)
                return comp;


            if (networkMask > another.networkMask)
                return -1;
            else if (another.networkMask == networkMask)
                return 0;
            else
                return 1;
        }

        /**
         * Warning ignores the included integer
         *
         * @param o the object to compare this instance with.
         */
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof IpAddress))
                return super.equals(o);


            IpAddress on = (IpAddress) o;
            return (networkMask == on.networkMask) && on.getFirstAddress().equals(getFirstAddress());
        }

        public IpAddress(CIDRIP ip, boolean include) {
            included = include;
            netAddress = BigInteger.valueOf(ip.getInt());
            networkMask = ip.len;
            isV4 = true;
        }

        public IpAddress(Inet6Address address, int mask, boolean include) {
            networkMask = mask;
            included = include;

            int s = 128;

            netAddress = BigInteger.ZERO;
            for (byte b : address.getAddress()) {
                s -= 8;
                netAddress = netAddress.add(BigInteger.valueOf((b & 0xFF)).shiftLeft(s));
            }
        }

        public BigInteger getLastAddress() {
            if (lastAddress == null)
                lastAddress = getMaskedAddress(true);
            return lastAddress;
        }


        public BigInteger getFirstAddress() {
            if (firstAddress == null)
                firstAddress = getMaskedAddress(false);
            return firstAddress;
        }


        private BigInteger getMaskedAddress(boolean one) {
            BigInteger numAddress = netAddress;

            int numBits;
            if (isV4) {
                numBits = 32 - networkMask;
            } else {
                numBits = 128 - networkMask;
            }

            for (int i = 0; i < numBits; i++) {
                if (one)
                    numAddress = numAddress.setBit(i);
                else
                    numAddress = numAddress.clearBit(i);
            }
            return numAddress;
        }


        @NonNull
        @Override
        public String toString() {
            //String in = included ? "+" : "-";
            if (isV4)
                return String.format(Locale.US, "%s/%d", getIPv4Address(), networkMask);
            else
                return String.format(Locale.US, "%s/%d", getIPv6Address(), networkMask);
        }

        IpAddress(BigInteger baseAddress, int mask, boolean included, boolean isV4) {
            this.netAddress = baseAddress;
            this.networkMask = mask;
            this.included = included;
            this.isV4 = isV4;
        }


        public IpAddress[] split() {
            IpAddress firstHalf = new IpAddress(getFirstAddress(), networkMask + 1, included, isV4);
            IpAddress secondHalf = new IpAddress(firstHalf.getLastAddress().add(BigInteger.ONE), networkMask + 1, included, isV4);
            if (BuildConfig.DEBUG)
                assertTrue(secondHalf.getLastAddress().equals(getLastAddress()));
            return new IpAddress[]{firstHalf, secondHalf};
        }

        String getIPv4Address() {
            if (BuildConfig.DEBUG) {
                assertTrue(isV4);
                assertTrue(netAddress.longValue() <= 0xffffffffl);
                assertTrue(netAddress.longValue() >= 0);
            }
            long ip = netAddress.longValue();
            return String.format(Locale.US, "%d.%d.%d.%d", (ip >> 24) % 256, (ip >> 16) % 256, (ip >> 8) % 256, ip % 256);
        }

        String getIPv6Address() {
            if (BuildConfig.DEBUG) assertTrue(!isV4);
            BigInteger r = netAddress;

            String ipv6str = null;
            boolean lastPart = true;

            while (r.compareTo(BigInteger.ZERO) == 1) {

                long part = r.mod(BigInteger.valueOf(0x10000)).longValue();
                if (ipv6str != null || part != 0) {
                    if (ipv6str == null && !lastPart)
                            ipv6str = ":";

                    if (lastPart)
                        ipv6str = String.format(Locale.US, "%x", part, ipv6str);
                    else
                        ipv6str = String.format(Locale.US, "%x:%s", part, ipv6str);
                }

                r = r.shiftRight(16);
                lastPart = false;
            }
            if (ipv6str == null)
                return "::";


            return ipv6str;
        }

        public boolean containsNet(IpAddress network) {
            // this.first >= net.first &&  this.last <= net.last
            BigInteger ourFirst = getFirstAddress();
            BigInteger ourLast = getLastAddress();
            BigInteger netFirst = network.getFirstAddress();
            BigInteger netLast = network.getLastAddress();

            boolean a = ourFirst.compareTo(netFirst) != 1;
            boolean b = ourLast.compareTo(netLast) != -1;
            return a && b;

        }

        @TargetApi(Build.VERSION_CODES.TIRAMISU)
        public IpPrefix getPrefix() throws UnknownHostException {
            if (isV4){
                /* add 0x01 00 00 00 00, so that all representations are 5 byte otherwise
                /* numbers that are above 0x7fffffff get a leading 0x00 byte to not be negative
                 and small number 1-3 bytes*/
                byte[] ipBytes = netAddress.add(BigInteger.valueOf(0x0100000000L)).toByteArray();
                ipBytes = Arrays.copyOfRange(ipBytes, 1, 5);

                InetAddress inet4addr = Inet4Address.getByAddress(ipBytes);
                return new IpPrefix(inet4addr, networkMask);
            }
            else
            {
                /* same dance for IPv6 */
                byte[] ipBytes = netAddress.add(BigInteger.ONE.shiftLeft(128)).toByteArray();
                ipBytes = Arrays.copyOfRange(ipBytes, 1, 17);

                InetAddress inet6addr = Inet6Address.getByAddress(ipBytes);
                return new IpPrefix(inet6addr, networkMask);
            }
        }
    }


    TreeSet<IpAddress> mIpAddresses = new TreeSet<IpAddress>();


    public Collection<IpAddress> getNetworks(boolean included) {
        Vector<IpAddress> ips = new Vector<IpAddress>();
        for (IpAddress ip : mIpAddresses) {
            if (ip.included == included)
                ips.add(ip);
        }
        return ips;
    }

    public void clear() {
        mIpAddresses.clear();
    }


    void addIP(CIDRIP cidrIp, boolean include) {

        mIpAddresses.add(new IpAddress(cidrIp, include));
    }

    /**
     * Replace an equal prefix's include/exclude state. TreeSet ordering treats
     * the included flag as non-key metadata, so a plain add() cannot override
     * an existing server route with an explicit split-routing exclusion.
     */
    void addIPOverride(CIDRIP cidrIp, boolean include) {
        IpAddress address = new IpAddress(cidrIp, include);
        mIpAddresses.remove(address);
        mIpAddresses.add(address);
    }

    public void addIPSplit(CIDRIP cidrIp, boolean include) {
        IpAddress newIP = new IpAddress(cidrIp, include);
        IpAddress[] splitIps = newIP.split();
        for (IpAddress split : splitIps)
            mIpAddresses.add(split);
    }

    void addIPv6(Inet6Address address, int mask, boolean included) {
        mIpAddresses.add(new IpAddress(address, mask, included));
    }

    void addIPv6Override(Inet6Address address, int mask, boolean included) {
        IpAddress ip = new IpAddress(address, mask, included);
        mIpAddresses.remove(ip);
        mIpAddresses.add(ip);
    }

    private static final class ResolvedInterval {
        BigInteger start;
        BigInteger end;
        final boolean included;
        final boolean isV4;

        ResolvedInterval(BigInteger start, BigInteger end, boolean included, boolean isV4) {
            this.start = start;
            this.end = end;
            this.included = included;
            this.isV4 = isV4;
        }
    }

    private static void appendInterval(
            List<ResolvedInterval> intervals,
            BigInteger start,
            BigInteger end,
            boolean included,
            boolean isV4
    ) {
        if (start.compareTo(end) > 0) {
            return;
        }
        if (!intervals.isEmpty()) {
            ResolvedInterval prev = intervals.get(intervals.size() - 1);
            if (prev.included == included
                    && prev.isV4 == isV4
                    && prev.end.add(BigInteger.ONE).equals(start)) {
                prev.end = end;
                return;
            }
        }
        intervals.add(new ResolvedInterval(start, end, included, isV4));
    }

    private static void emitRangeAsCidrs(
            BigInteger start,
            BigInteger end,
            boolean included,
            boolean isV4,
            TreeSet<IpAddress> out
    ) {
        int maxBits = isV4 ? 32 : 128;
        BigInteger cur = start;
        while (cur.compareTo(end) <= 0) {
            int trailingZeros = cur.signum() == 0
                    ? maxBits
                    : Math.min(cur.getLowestSetBit(), maxBits);
            BigInteger remaining = end.subtract(cur).add(BigInteger.ONE);
            int maxLenBits = remaining.bitLength() - 1;
            int hostBits = Math.min(trailingZeros, maxLenBits);
            int mask = maxBits - hostBits;
            out.add(new IpAddress(cur, mask, included, isV4));
            cur = cur.add(BigInteger.ONE.shiftLeft(hostBits));
        }
    }

    TreeSet<IpAddress> generateIPList() {
        TreeSet<IpAddress> ipsDone = new TreeSet<IpAddress>();
        if (mIpAddresses.isEmpty()) {
            return ipsDone;
        }

        // Preorder sort: ascending first address, then widest network (smallest mask) first.
        // Because mIpAddresses is a TreeSet keyed by (firstAddress, -networkMask), each
        // (firstAddress, networkMask) pair is unique and every enclosing parent strictly
        // precedes all of its descendants.
        List<IpAddress> sorted = new ArrayList<IpAddress>(mIpAddresses);
        Collections.sort(sorted, new Comparator<IpAddress>() {
            @Override
            public int compare(IpAddress a, IpAddress b) {
                int comp = a.getFirstAddress().compareTo(b.getFirstAddress());
                if (comp != 0) {
                    return comp;
                }
                return Integer.compare(a.networkMask, b.networkMask);
            }
        });

        List<ResolvedInterval> intervals = new ArrayList<ResolvedInterval>();
        Deque<IpAddress> stack = new ArrayDeque<IpAddress>();
        BigInteger cursor = BigInteger.ZERO;

        for (IpAddress nextNet : sorted) {
            BigInteger nextFirst = nextNet.getFirstAddress();

            // Close active enclosing networks that end before nextNet begins.
            while (!stack.isEmpty() && stack.peek().getLastAddress().compareTo(nextFirst) < 0) {
                IpAddress top = stack.pop();
                BigInteger start = cursor.compareTo(top.getFirstAddress()) > 0
                        ? cursor
                        : top.getFirstAddress();
                BigInteger end = top.getLastAddress();
                if (start.compareTo(end) <= 0) {
                    appendInterval(intervals, start, end, top.included, top.isV4);
                    cursor = end.add(BigInteger.ONE);
                }
            }

            // Emit the uncovered prefix of the current enclosing network before nextNet starts.
            if (!stack.isEmpty()) {
                IpAddress top = stack.peek();
                BigInteger start = cursor.compareTo(top.getFirstAddress()) > 0
                        ? cursor
                        : top.getFirstAddress();
                if (start.compareTo(nextFirst) < 0) {
                    appendInterval(
                            intervals,
                            start,
                            nextFirst.subtract(BigInteger.ONE),
                            top.included,
                            top.isV4
                    );
                }
            }

            cursor = nextFirst;
            stack.push(nextNet);
        }

        // Flush remaining active networks.
        while (!stack.isEmpty()) {
            IpAddress top = stack.pop();
            BigInteger start = cursor.compareTo(top.getFirstAddress()) > 0
                    ? cursor
                    : top.getFirstAddress();
            BigInteger end = top.getLastAddress();
            if (start.compareTo(end) <= 0) {
                appendInterval(intervals, start, end, top.included, top.isV4);
                cursor = end.add(BigInteger.ONE);
            }
        }

        for (ResolvedInterval interval : intervals) {
            emitRangeAsCidrs(interval.start, interval.end, interval.included, interval.isV4, ipsDone);
        }

        return ipsDone;
    }

    Collection<IpAddress> getPositiveIPList() {
        TreeSet<IpAddress> ipsSorted = generateIPList();

        Vector<IpAddress> ips = new Vector<IpAddress>();
        for (IpAddress ia : ipsSorted) {
            if (ia.included)
                ips.add(ia);
        }

        return ips;
    }

}
