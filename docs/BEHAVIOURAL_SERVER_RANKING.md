# Behaviour-based Auto Mode server selection

## Scope

Auto Mode no longer uses VPN Gate CSV/HTML performance fields as quality inputs.
Advertised ping, connected-session count, uptime, speed and publisher score remain
available as source metadata where the UI or diagnostics need them, but they do
not decide the Auto Mode candidate order.

CSV/HTML sources are still used for server identity, IP/hostname, protocol
capabilities, ports and OpenVPN download descriptors. Those are connection
configuration facts, not performance scores.

## What is measured

The app records real byte-counter deltas from the active VPN implementation:

| Stored protocol key | Connection type |
| --- | --- |
| `OPENVPN_UDP` | OpenVPN UDP |
| `OPENVPN_TCP` | OpenVPN TCP |
| `SOFTETHER_UDP` | SoftEther UDP |
| `SOFTETHER_TCP` | SoftEther TCP |
| `MS_SSTP` | Microsoft SSTP |

Every record is keyed by server identity, protocol and physical network type.
Wi-Fi, cellular and unknown-network histories are separate. A network handover
does not merge the records into one profile.

For every non-empty measured window, inbound bytes, outbound bytes, combined
traffic bytes and combined bidirectional throughput are accumulated. Thus a
low-rate or one-way window still contributes its real traffic volume and rate.

## When a connection counts as successful

A completed handshake is not a successful behavioural session.

A session is counted once only after the tunnel has remained up for at least
**60 seconds** and the monitor observes **two consecutive 3-second windows**
each containing at least 16 KiB inbound and 1 KiB outbound traffic, with a
plausible combined rate of at least 32 kbit/s. A gap longer than 10 seconds
breaks the consecutive-window qualification. The 60-second minimum prevents a
short-lived handshake or brief burst from being treated as a durable success. These thresholds are only for qualifying a
successful session; they do not discard other non-empty traffic windows from
the byte and rate aggregates.

The qualified-session update and its traffic aggregate are written in one Room
transaction. A monitor-session token prevents the same qualified session from
incrementing the success count twice.

## Ranking order

The candidate comparator uses a strict, lexicographic priority rather than
invented percentage weights:

1. More traffic-qualified successful sessions.
2. Greater cumulative inbound + outbound traffic.
3. Higher average combined bidirectional traffic rate.
4. Higher peak combined bidirectional traffic rate.

For each server, Auto Mode compares the best observed profile among the
currently enabled and usable protocols. The per-protocol records remain
separate; this aggregation does not change the user's protocol-priority order.

Missing behavioural history is neutral. A server with no measurements is not
punished for lacking a sample, and the comparator does not fall back to
publisher-reported speed, ping, sessions, uptime or score. CSV/HTML ping and
the app's active RTT measurement are not ranking tie-breakers. The reachability
gate remains a separate connection-safety check: an unknown probe result does
not count as a failure.

## Upgrade behaviour

Room schema version 15 creates the per-network/per-protocol performance table.
It does not backfill it from old CSV/HTML values or old throughput rows, because
those are not equivalent to the new measured byte counters. Existing
handshake-only success counters are reset during migration so they cannot be
promoted as traffic-qualified history. Failure records are retained.
