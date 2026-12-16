#!/usr/bin/env python3
"""Discover VPN Gate relays that explicitly advertise an SSL-VPN TCP listener.

The VPN Gate API provides current relay metrics, while the official HTML server
list provides the per-relay SoftEther SSL-VPN TCP port. OpenVPN config data and
ports are deliberately ignored.
"""
from __future__ import annotations

import argparse
import csv
import io
import ipaddress
import json
import re
import sys
import urllib.request
from html.parser import HTMLParser
from typing import Any

API_URL = "https://www.vpngate.net/api/iphone/"
SERVER_LIST_URL = "https://www.vpngate.net/en/"
USER_AGENT = "VpnM-SoftEther-Test-Discovery/1.0"
HOST_RE = re.compile(r"(?i)\b[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\.opengw\.net\b")
TCP_RE = re.compile(r"(?i)\bTCP\s*:\s*(\d{1,5})\b")
IP_RE = re.compile(r"(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?![\\d.])")


class ServerTableParser(HTMLParser):
    """Extract per-server table cells without depending on page CSS/classes."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.rows: list[list[str]] = []
        self._row: list[str] | None = None
        self._cell: list[str] | None = None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        tag = tag.lower()
        if tag == "tr":
            self._row = []
        elif tag in ("td", "th") and self._row is not None:
            self._cell = []

    def handle_data(self, data: str) -> None:
        if self._cell is not None:
            self._cell.append(data)

    def handle_endtag(self, tag: str) -> None:
        tag = tag.lower()
        if tag in ("td", "th") and self._row is not None and self._cell is not None:
            self._row.append(" ".join(" ".join(self._cell).split()))
            self._cell = None
        elif tag == "tr" and self._row is not None:
            if self._row:
                self.rows.append(self._row)
            self._row = None
            self._cell = None


def _number(value: Any, default: int = 0) -> int:
    try:
        return int(str(value).strip())
    except (TypeError, ValueError):
        return default


def parse_api_csv(source: str) -> list[dict[str, str]]:
    lines = source.lstrip("\ufeff").splitlines()
    header_index = next((i for i, line in enumerate(lines) if line.startswith("#HostName,")), None)
    if header_index is None:
        raise ValueError("VPN Gate API CSV header '#HostName,' was not found")
    header = lines[header_index].lstrip("#")
    reader = csv.DictReader([header, *lines[header_index + 1 :]])
    return [dict(row) for row in reader if row.get("HostName") and row.get("IP")]


def parse_server_list_html(source: str) -> dict[tuple[str, str], int]:
    parser = ServerTableParser()
    parser.feed(source)
    listeners: dict[tuple[str, str], int] = {}
    for cells in parser.rows:
        row_text = " ".join(cells)
        host_match = HOST_RE.search(row_text)
        if not host_match:
            continue
        host = host_match.group(0).lower().rstrip(".")
        ip_match = next((match for cell in cells if (match := IP_RE.search(cell)) and _is_ipv4(match.group(0))), None)
        if ip_match is None:
            continue
        ip = ip_match.group(0)

        # Only inspect the cell explicitly labelled SSL-VPN. Do not accidentally
        # borrow a later OpenVPN TCP port when the SoftEther listener is UDP-only.
        ssl_cell = next((cell for cell in cells if "SSL-VPN" in cell.upper()), None)
        if ssl_cell is None:
            continue
        port_match = TCP_RE.search(ssl_cell)
        if not port_match:
            continue
        port = int(port_match.group(1))
        if 1 <= port <= 65535:
            listeners[(host, ip)] = port
    return listeners


def _is_ipv4(value: str) -> bool:
    try:
        ipaddress.IPv4Address(value)
        return True
    except ipaddress.AddressValueError:
        return False


def discover(api_csv: str, server_html: str, *, limit: int = 25, max_ping_ms: int = 500) -> list[dict[str, Any]]:
    if limit < 1 or limit > 500:
        raise ValueError("limit must be between 1 and 500")
    if max_ping_ms < 0:
        raise ValueError("max_ping_ms cannot be negative")

    listeners = parse_server_list_html(server_html)
    candidates: list[dict[str, Any]] = []
    seen: set[tuple[str, str, int]] = set()
    for row in parse_api_csv(api_csv):
        host = row["HostName"].strip().lower().rstrip(".")
        ip = row["IP"].strip()
        if not HOST_RE.fullmatch(host) or not _is_ipv4(ip):
            continue
        port = listeners.get((host, ip))
        if port is None:
            continue
        ping = _number(row.get("Ping"), 2**31 - 1)
        score = _number(row.get("Score"))
        speed = _number(row.get("Speed"))
        sessions = _number(row.get("NumVpnSessions"))
        if ping < 0 or ping > max_ping_ms or score <= 0:
            continue
        identity = (host, ip, port)
        if identity in seen:
            continue
        seen.add(identity)
        candidates.append({
            "hostname": host,
            "ip": ip,
            "port": port,
            "country": row.get("CountryLong", ""),
            "country_code": row.get("CountryShort", ""),
            "score": score,
            "ping_ms": ping,
            "speed": speed,
            "sessions": sessions,
            "uptime": _number(row.get("Uptime")),
            "source": "VPN Gate official API + SSL-VPN TCP cell",
            "tls_trust": "unverified",
        })

    candidates.sort(key=lambda item: (-item["score"], item["ping_ms"], -item["speed"], item["sessions"]))
    return candidates[:limit]


def fetch_text(url: str, timeout: float) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=timeout) as response:
        charset = response.headers.get_content_charset() or "utf-8"
        return response.read().decode(charset, errors="replace")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--limit", type=int, default=25)
    parser.add_argument("--max-ping-ms", type=int, default=500)
    parser.add_argument("--timeout", type=float, default=20.0)
    parser.add_argument("--api-file", help="Use a saved API CSV instead of fetching it")
    parser.add_argument("--html-file", help="Use a saved server-list HTML instead of fetching it")
    args = parser.parse_args()

    try:
        if args.api_file:
            with open(args.api_file, encoding="utf-8-sig") as stream:
                api_csv = stream.read()
        else:
            api_csv = fetch_text(API_URL, args.timeout)
        if args.html_file:
            with open(args.html_file, encoding="utf-8-sig") as stream:
                server_html = stream.read()
        else:
            server_html = fetch_text(SERVER_LIST_URL, args.timeout)
        result = discover(api_csv, server_html, limit=args.limit, max_ping_ms=args.max_ping_ms)
        json.dump(result, sys.stdout, ensure_ascii=False, indent=2)
        sys.stdout.write("\n")
        return 0
    except Exception as error:
        print(f"VPN Gate discovery failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
