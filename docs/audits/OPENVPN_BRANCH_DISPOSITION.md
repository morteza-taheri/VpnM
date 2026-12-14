# OpenVPN branch disposition and roadmap

Date: 2026-12-14
Repository: `morteza-taheri/VpnM`

## Decision

The two audit branches are one continuous workstream, not competing implementations.

- `audit/openvpn-module-wiring` is the completed source-integration and hardening audit baseline. It records the original decision to evaluate the maintained `schwabe/ics-openvpn` project, review VpnM's Android wiring, and selectively adopt verified improvements.
- `audit/openvpn-native-reproducible-build` descends from that audit baseline and is the active continuation. It adds pinned upstream source provenance, native build reproduction, ABI/ELF comparison, stripped and MinSizeRel experiments, and licensing provenance work.

The native-build branch is therefore the successor work branch, not a replacement Android application module. The selected architecture remains: retain VpnM's Android integration and its audited local hardening; use `schwabe/ics-openvpn` as the canonical maintained upstream; selectively port reviewed Android-side fixes; and build/evaluate upstream native components separately before any replacement.

## Disposition of audit/openvpn-module-wiring

Status: **CLOSED AS A SOURCE-AUDIT BASELINE; FROZEN; NOT MERGED**.

The branch should be retained as historical evidence and should not be deleted, force-updated, rebased, or merged into `main`. Its source audit and configured CI were completed through OVN-51. This does not mean all release acceptance passed.

Physical acceptance evidence recorded on that branch reports:
- OpenVPN UDP: PASS on the tested API 33 ARM64 device.
- OpenVPN TCP: FAIL (connected TCP socket but no OpenVPN protocol output); root cause unresolved.
- Wi-Fi/mobile handover: traffic exposure observed between tunnel teardown and replacement tunnel establishment.
- IPv6 leak freedom, API 24, management-socket overflow lifecycle, and native child-process overflow termination: not established.

These are material acceptance blockers. The branch must not be described as a fully accepted or production-ready replacement.

## Disposition of audit/openvpn-native-reproducible-build

Status: **ACTIVE, NON-PRODUCTION SUCCESSOR**.

It inherits the wiring-audit history and should be the only active OpenVPN audit branch for the current upstream/native investigation. Keep all changes isolated from `main`, production JNI directories, and the SoftEther/SSTP workstreams.

The current pinned v0.7.65 build is a reproducibility/provenance baseline because VpnM's vendored module identifies v0.7.65 and its native binaries embed that lineage. It is not a decision to freeze the product permanently on v0.7.65. A separate controlled evaluation of newer upstream v0.7.69 changes may follow after the baseline and compatibility gates are understood.

## Roadmap and acceptance gates

1. **Complete native build matrix:** run the isolated MinSizeRel experiment for armeabi-v7a, x86, and x86_64; compare flags, sizes, dynamic symbols, ELF headers, SONAME, dependencies, program headers, and required sections against Release. Keep arm64-v8a results as experimental evidence only.
2. **Reconcile upstream/native provenance:** document exact Android source baseline, OpenVPN 2 submodule SHA, OpenSSL and other dependency revisions, NDK/CMake/toolchain, patches, build flags, and artifact hashes. Do not infer historical compiler settings where evidence is absent.
3. **Resolve licensing before distribution:** complete a component/file-level license and provenance inventory, including GPLv2-with-additional-terms OpenVPN for Android material, GPLv3-origin utility files, and the module's current license notices. No license compatibility conclusion is assumed by this roadmap.
4. **Diagnose TCP independently:** reproduce the reported TCP startup hang against at least two known-good endpoints and compare the exact same profiles with a known-good OpenVPN client. Capture sanitized process stdout, management events, child-process state, and socket state before changing core versions.
5. **Close tunnel-confinement behavior:** decide and implement the intended kill-switch/lockdown policy for network handover; validate with packet capture on Wi-Fi-to-cellular and cellular-to-Wi-Fi transitions. A successful reconnect is not proof of zero leakage.
6. **Build a separate candidate APK only after static gates:** package candidate native outputs in a distinct test variant/artifact. Do not overwrite `vpnLib/src/main/jniLibs` or alter the production engine.
7. **Device qualification:** test JNI loading, PIE process startup/stop, TCP and UDP, TUN/routes, DNS, IPv4 and global IPv6, descriptor protection, overflow termination, reconnect/stop/restart, API 24 and current Android, stability, throughput, latency, and CPU.
8. **Evaluate newer upstream selectively:** after the v0.7.65 baseline is understood, compare v0.7.69 and port only changes with a demonstrated benefit and regression coverage. Do not wholesale replace VpnM's Android integration.
9. **Final integration decision:** only after all security, licensing, runtime, and device gates pass, prepare a reviewable integration PR. Merging to `main`, changing production native binaries, or publishing remains a separate explicit approval gate.

## Current decision summary

- Android integration: retain VpnM's audited integration; selectively port upstream changes.
- Canonical upstream: `schwabe/ics-openvpn`.
- Native source baseline under reproducibility audit: v0.7.65.
- Newer upstream evaluation: v0.7.69, later and separately.
- Wiring branch: frozen historical audit baseline; do not merge or delete.
- Native reproducible-build branch: sole active OpenVPN audit continuation.
- Production replacement: not approved.
- Release acceptance: not complete; TCP, handover exposure, licensing/provenance, and device qualification remain blockers.


## Diagnostic addendum — TCP startup hang (2026-12-14)

A source-path review was performed against the frozen `audit/openvpn-module-wiring` baseline after the physical acceptance report recorded a TCP endpoint socket in ESTABLISHED state but no OpenVPN protocol output.

Confirmed startup sequence in VpnM's OpenVPN 2 path:

1. `OpenVPNService.startOpenVPN()` creates and binds the management LocalServerSocket and starts its accept/read thread.
2. `VPNLaunchHelper.buildOpenvpnArgv()` launches the packaged PIE executable with `--config stdin`.
3. `OpenVPNThread` starts the child process and exposes its stdin through a FutureTask.
4. The service serializes the generated profile/configuration to the child stdin.
5. The management thread handles the local management protocol and ancillary socket descriptors, including PROTECTFD.

This ordering is consistent with the intended management-client startup design. Static inspection alone does not explain the reported TCP hang and does not establish whether the child reached TLS, sent a ClientHello, received server bytes, or stalled before OpenVPN initialization. No speculative source change is justified.

### Required controlled reproduction evidence

For the exact same profile and endpoint, compare VpnM with a known-good OpenVPN client and collect a synchronized, sanitized timeline:

- child PID, executable path, ABI, process start time, thread count, exit state and CPU time;
- native stdout lines and management events, with credentials, private keys, tokens and remote-controlled sensitive values redacted;
- profile transport directives and resolved endpoint/port (secrets removed);
- socket state plus packet capture sufficient to identify whether client payload leaves the device and whether server payload returns;
- whether the management socket accepted the child, received `>INFO`, `>STATE`, `NEED-OK` or `PROTECTFD` events, and whether the TUN interface was requested;
- timestamps for process launch, config write completion, TCP connect, first client payload, first server payload, TLS negotiation and timeout/teardown.

Test at least two independently verified TCP OpenVPN endpoints. Use the same profile on the reference client to separate endpoint/profile failure from VpnM integration behavior. Do not update the OpenVPN core or replace native binaries until this comparison identifies a plausible fault domain.

**Disposition:** TCP startup hang remains a confirmed physical acceptance failure with an unknown root cause. Source-path review completed; reproduction and packet-level diagnosis remain pending tester/device evidence.
