#!/usr/bin/env python3
"""Offline tests for VPN Gate API + official SSL-VPN TCP port correlation."""
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
from vpngate_servers import discover, parse_api_csv, parse_server_list_html  # noqa: E402

API = """*vpn_servers
#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
relay-a.opengw.net,192.0.2.10,900,18,5000000,Japan,JP,20,864000,1000,2000000,2weeks,operator,,IGNORED
relay-b.opengw.net,198.51.100.20,800,30,9000000,Korea Republic of,KR,10,864000,2000,3000000,2weeks,operator,,IGNORED
relay-c.opengw.net,203.0.113.30,700,12,7000000,USA,US,5,864000,3000,4000000,2weeks,operator,,IGNORED
"""

HTML = """<table>
<tr><td>Japan</td><td>relay-a.opengw.net</td><td>192.0.2.10 (provider.example)</td>
<td>Logging policy: 2 Weeks</td><td><a>SSL-VPN</a> Connect guide<br/>TCP: 995<br/>UDP: Supported</td>
<td><a>OpenVPN</a> TCP: 443</td></tr>
<tr><td>Korea</td><td>relay-b.opengw.net</td><td>198.51.100.20 (provider.example)</td>
<td>Logging policy: 2 Weeks</td><td><a>SSL-VPN</a> Connect guide<br/>UDP: Supported</td>
<td><a>OpenVPN</a> TCP: 1194</td></tr>
<tr><td>USA</td><td>relay-c.opengw.net</td><td>203.0.113.30</td>
<td>Logging policy: 2 Weeks</td><td><a>SSL-VPN</a> Connect guide<br/>TCP: 65536</td></tr>
</table>
"""


class VpnGateDiscoveryTest(unittest.TestCase):
    def test_api_csv_header_and_fields_are_parsed(self):
        rows = parse_api_csv(API)
        self.assertEqual(len(rows), 3)
        self.assertEqual(rows[0]["HostName"], "relay-a.opengw.net")
        self.assertEqual(rows[0]["IP"], "192.0.2.10")

    def test_only_ssl_vpn_tcp_port_is_used(self):
        ports = parse_server_list_html(HTML)
        self.assertEqual(ports, {("relay-a.opengw.net", "192.0.2.10"): 995})
        # relay-b's later OpenVPN TCP port must not be borrowed.
        # relay-c's out-of-range SSL-VPN port must be rejected.

    def test_api_and_html_are_joined_by_both_hostname_and_ip(self):
        candidates = discover(API, HTML, limit=10)
        self.assertEqual(len(candidates), 1)
        self.assertEqual(candidates[0]["hostname"], "relay-a.opengw.net")
        self.assertEqual(candidates[0]["ip"], "192.0.2.10")
        self.assertEqual(candidates[0]["port"], 995)
        self.assertEqual(candidates[0]["tls_trust"], "unverified")
        self.assertNotIn("OpenVPN_ConfigData_Base64", candidates[0])

    def test_ping_filter_and_limit_are_applied(self):
        self.assertEqual(discover(API, HTML, limit=1, max_ping_ms=10), [])
        with self.assertRaises(ValueError):
            discover(API, HTML, limit=0)


if __name__ == "__main__":
    unittest.main()
