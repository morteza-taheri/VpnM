# OpenVPN module and integration audit

Date: 2026-12-13
Repository: `morteza-taheri/VpnM`
Audit branch: `audit/openvpn-module-wiring`
Base: `main`

## Scope and isolation

This audit is isolated from `main`, `feature/softether-native-engine`, and `audit/sstp-module-wiring`. No merge or production-branch modification is included.

Scope includes the vendored OpenVPN-for-Android implementation in `vpnLib/` (README identifies upstream baseline `schwabe/ics-openvpn v0.7.65`) and all VpnM integration paths: profile parsing/storage/download/repair, manual connection, Auto Mode, VPN service lifecycle, routing/DNS, network binding, permissions, JNI/native packaging, security, R8, tests and CI.

## Confirmed repository facts

- `settings.gradle` includes `:vpnLib`; `app/build.gradle` depends on `:vpnLib` and enables legacy JNI library packaging.
- `vpnLib/build.gradle` is an Android library with namespace `de.blinkt.openvpn`, Java/Kotlin target 17, AIDL and BuildConfig enabled, and dependency on `:routingCore`.
- Library release minification is disabled deliberately to avoid a second R8 pass; app-level minification remains enabled.
- `vpnLib/src/main/AndroidManifest.xml` declares ACCESS_NETWORK_STATE, RECEIVE_BOOT_COMPLETED and VIBRATE. The app manifest declares `de.blinkt.openvpn.core.OpenVPNService` as a non-exported VpnService with BIND_VPN_SERVICE and `foregroundServiceType=specialUse`.
- `vpnLib/README.md` identifies upstream baseline `schwabe/ics-openvpn/tree/v0.7.65` and GPL licensing. The exact upstream commit corresponding to the vendored tree and all local patches have not yet been established.
- The vendored module contains Java/Kotlin sources, AIDL interfaces, four `pie_openvpn.*` assets, and three JNI libraries per ABI (`libopenvpn.so`, `libovpnexec.so`, `libovpnutil.so`) for arm64-v8a, armeabi-v7a, x86 and x86_64.
- `NativeUtils.loadOsslUtil()` calls `System.loadLibrary("osslutil")`, but no `libosslutil.so` appears anywhere in the current recursive Git tree. The call site and whether this method is reachable in production still need tracing; treat as a packaging/provenance risk, not yet a confirmed runtime failure.
- Top-level README documents OpenVPN TCP/UDP manual connections. Auto Mode requires a non-empty local cached profile and must not download profiles during candidate scanning or connection.
- `main` build configuration is versionCode 166 / versionName 2.4.32.

## Findings from source trace

### OVN-01 — Auto Mode swallows OpenVPN profile-build/start exceptions

**Status: correction applied on audit branch; CI/device verification pending.**

`app/src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt`, `connectOpenVpn()` (around line 888) wraps parsing, conversion, profile customization, temporary-profile persistence and `VPNLaunchHelper.startOpenVpn()` in `catch (e: Exception)`, where it only logs the error. The separate missing-profile case correctly sets `lastMissingConfig` and returns `MISSING_CONFIG`, but parser/conversion/storage/start exceptions do not set an equivalent terminal outcome or propagate a typed failure. `awaitArmedOutcome()` has explicit handling for missing config, tunnel-up, native failure/busy and timeout; absent a watcher callback, a local build failure can therefore be reported as `TIMED_OUT` rather than a local profile/start error.

**Change made (commit `69688c3403976f2e5242caa286fb4cf4d8f35481`):** the connector now rethrows preparation/start exceptions after logging and explicitly rethrows coroutine cancellation. The existing controller catch path records `CONNECT_THREW` with `HistoryOutcome.NEUTRAL`, then performs cleanup for a potentially partially-started service. This avoids misclassifying local profile/storage/start failures as endpoint timeouts or server failures. Source-shape regression checks were added. The distinct outcome enum is not required because the controller already has a neutral exception path.

### OVN-02 — Server identity verification warning is diagnostic, not a gate

**Status: security policy review required.**

Both manual `DetailActivity` and Auto Mode inspect `VpnProfile.mServerIdentityWarning`, but the current behavior logs a warning (and manual UI displays a toast) and proceeds to connect. Source trace confirms the parser maps `remote-cert-tls server` to `mExpectTLSCert`, `verify-x509-name` / `tls-remote` to name-check fields, and `peer-fingerprint` to fingerprint pinning. The warning is raised when a non-static-key TLS profile has none of those server identity checks. This does **not** by itself prove CA-chain validation is disabled; it means a certificate chaining to the configured CA may be accepted without checking that it represents a VPN server or the intended server identity. Manual flow displays a warning toast and continues; Auto Mode only logs and continues.

**Disposition:** keep this as a security-policy decision, not an automatic parser rewrite. Before enforcing a gate, capture real VPN Gate TCP/UDP profiles and test whether they carry CA material and server-role/name constraints. Define explicit trust states (CA+server role, CA+name, fingerprint-pinned, CA-only, and no-CA/invalid), then decide which may connect, require acknowledgement, or fail closed. Never fabricate a hostname or disable CA validation to make a profile pass. Add parser fixtures and manual/Auto Mode tests for every state.

### OVN-03 — Native library inventory has an unresolved `osslutil` reference

**Status: closed on the audit branch; the unresolved optional-library reference was removed.**

The current `NativeUtils.java` no longer declares or calls `getOpenSSLVersion()` / `loadOsslUtil()`; its static initializer loads only the packaged `ovpnutil` library. The recursive tree contains no `libosslutil.so`, and the optional `osslutil` JNI surface was removed rather than left as a latent `UnsatisfiedLinkError` path. Re-open this finding only if an OpenSSL-version Java API is reintroduced.

### OVN-04 — OpenVPN module provenance is not yet reproducible

**Status: partially resolved; embedded native identity and ABI contents are verified, but reproducible rebuilding remains open.**

The four shipped `libopenvpn.so` artifacts were extracted from CI APKs and matched byte-for-byte to the tracked Git blobs. Their embedded build identity is `icsopenvpn/v0.7.65-0-g566ebc9f2`; ELF metadata identifies Android NDK r30-beta1 and Android Clang 21. This narrows the native core revision and toolchain identity beyond the README tag alone. The matching OpenVPN C source tree, exact configure/build inputs, complete patch series and reproducible build recipe are still absent from VpnM, so these embedded strings are not a reproducible-build attestation.

**Remaining correction:** recover or reconstruct the exact native source and patch set, record configure flags and OpenSSL build inputs, and add a CI job that rebuilds each supported ABI and compares the produced artifact metadata.

### OVN-05 — Existing OpenVPN-specific unit coverage is uneven

**Status: partially improved; focused regression tests were added, while broader dependency-injected coverage remains open.**

In addition to the existing profile/download/Auto Mode tests, the audit branch now has OpenVPN-specific regression coverage for null-safe process termination, cancelled stdin-future translation, complete hexadecimal process-log flag parsing, and management-command log redaction. Source-shape checks also cover Auto Mode preparation exception propagation, cancellation preservation, manual runtime-storage containment, and the no-redownload guard. These tests do not replace deterministic fake-DAO/repository tests for profile-manager mutex/cancellation/storage behavior or injected service-start/management-socket fault tests.

**Remaining correction:** add deterministic coroutine tests with fake DAO/repository, and adapter tests with injected parser/profile launcher/service boundary. Add instrumentation coverage for management sockets, ancillary descriptors, Orbot races, and service replacement.

### OVN-06 — Cleartext transport policy deserves an end-to-end threat review

**Status: architecture review required.**

`app/src/main/res/xml/network_security_config.xml` permits cleartext at the platform base-config level. The collector path is more constrained than the XML suggests: `collectorClientBuilder()` installs `CleartextMirrorInterceptor`, disables automatic redirects, and `HttpFetcher.execute()` checks each redirect; the raw-socket exception is entered only when `SourceUrl.forMirror(...)` validates a discovered mirror, and its redirect path requires HTTP and the exact same host and port. `OpenVpnProfileDownloader` defaults to `OkHttpFetcher` and supplies the source-specific `RedirectPolicy`; it validates the final URL again before accepting a downloaded profile. This materially reduces the risk inside the known collector path.

**Residual risk:** Android's base-config remains globally permissive for every other app HTTP stack that does not use these guarded classes. The raw-socket mirror path also intentionally bypasses OkHttp interceptors; its safety depends on `SourceUrl` validation and same-authority redirect checks remaining intact. Complete a repository-wide inventory of URLConnection/OkHttp/third-party clients and add a test proving profile URLs cannot escape their source-specific redirect authority. Do not replace the rotating-mirror exception with a static host allowlist that breaks mirror discovery.


### OVN-07 — `.gitmodules` declares `vpnLib` as a submodule, but the current tree vendors it as a normal directory

**Status: confirmed repository metadata inconsistency.**

The root `.gitmodules` still declares submodule path `vpnLib` and URL `git@github.com:hoang-rio/vpnLib.git`. However, the root Git tree reports `vpnLib` as a normal directory (mode `040000`), not a gitlink (mode `160000`). The same tree shape is present for `sstpClient` and `SoftEtherClient`, while all three paths remain declared in `.gitmodules`.

**Required correction:** determine whether these modules were intentionally converted to vendored source. If so, remove or accurately revise stale submodule metadata in a separate repository-maintenance change, and document the pinned upstream commit for each vendored module. Do not run submodule update commands or rewrite module contents until the intended ownership model is confirmed.


### OVN-08 — Upstream tree comparison shows substantial local divergence; native binaries differ

**Status: confirmed comparison result; semantic review outstanding.**

The public upstream repository referenced by `.gitmodules`, `hoang-rio/vpnLib`, currently points to commit `3d567e3751feb27136e07f8297042e567df29dc4` (2026-11-30). Its README identifies the source baseline as `schwabe/ics-openvpn v0.7.69`, whereas this VpnM tree's `vpnLib/README.md` says `v0.7.65`. Comparing the 89 tracked files under VpnM `vpnLib/` with the 89 files in the current upstream tree found 45 byte-identical files, 43 differing files, one VpnM-only file (`ic_notification.xml`) and one upstream-only file (`ic_notification.png`). The differing set includes `OpenVPNService.java`, `OpenVpnManagementThread.java`, `ConfigParser.java`, `VpnProfile.java`, `ProfileManager.java`, `VPNLaunchHelper.java`, all four `libopenvpn.so` binaries, all four `libovpnutil.so` binaries, and all four `pie_openvpn.*` assets.

Important local changes must be preserved during any upstream refresh: `ConfigParser` adds hard limits (2 MiB config, 20,000 lines, 64 KiB per line, 1 MiB inline block) and the SEC-F5 server-identity warning; `ProfileManager` refuses silent plaintext fallback if encrypted profile storage fails; `OpenVPNService` contains the app's shared split-routing integration and foreground-service deadline hardening. The current upstream `ProfileManager` has a plaintext fallback after encrypted-write failure, so blindly syncing it would regress the local fail-closed storage policy.

**Required correction:** do not wholesale replace the local module with upstream. Establish the exact historical source commit used by VpnM, compare each local patch against that base, review Java/AIDL changes separately from native binary changes, and identify whether upstream v0.7.69 changes are compatible. Native updates require ABI, JNI symbol, OpenSSL/OpenVPN version, checksum, minified APK and device regression evidence.

### OVN-09 — Android 12+ background keepalive can reject `startForegroundService()`

**Status: correction applied on audit branch; CI/device verification pending.**

`keepVPNAlive.onStartJob()` calls `VPNLaunchHelper.startOpenVpn()` to restart a saved profile. The local `VPNLaunchHelper.startOpenVpn()` previously called `context.startForegroundService()` without handling Android 12+ `ForegroundServiceStartNotAllowedException`. Upstream commit `3d567e3751feb27136e07f8297042e567df29dc4` contains a targeted guard for this best-effort background keepalive path.

**Change made:** on `audit/openvpn-module-wiring`, `VPNLaunchHelper.startOpenVpn()` now catches `RuntimeException` only to recognize `ForegroundServiceStartNotAllowedException` on Android S+, logs a warning and skips the best-effort restart. All other runtime exceptions are rethrown so genuine failures remain visible.

Commit: `ed37ffd155edc6c380ea71be3c3565aa0d845902`.

**Verification:** Android CI/build passed for commit `e38a763bfff3e918e42a7358fa69ae5ba5e13aec` (run [48891186951](https://github.com/morteza-taheri/VpnM/actions/runs/48891186951)); unit tests, instrumentation-test compilation, Pro Debug APK, ARM64-compatible Pro Debug APK, Pro Release APK, signed ARM64-compatible Pro APK and native build steps all succeeded. The later `0aa7176952f8be05efed7c396d821a47de920db9` commit only cleans report formatting and has a separate CI run pending at the time of this update. Android 12+ background keepalive and foreground/manual start behavior still require device testing.



### OVN-11 — OpenVPN address-family and split-routing controls (source review)

**Status: no default IPv6-family bypass defect identified in source; device leak testing remains required.**

`VpnProfile.mBlockUnusedAddressFamilies` defaults to `true`. In `OpenVPNService.openTun()`, `allowFamily(AF_INET/AF_INET6)` is called only when that block flag is false. This is an important safety default: a profile that does not configure an address family does not automatically ask Android to let that family bypass the VPN. IPv4 and IPv6 route sets are installed separately; Android 13+ uses the native include/exclude route representation, while older releases use the positive-route planner. The local split-routing bypass CIDRs are applied before installation. The service also skips excluding the app's own package from the tunnel, and `allowBypass()` remains controlled by the profile's explicit `mAllowAppVpnBypass` flag (false by default).

**Remaining verification:** test real VPN Gate profiles that negotiate IPv4 only, IPv6 only, and dual stack on Android 8/10/13/14+; inspect effective routes and DNS after connection; verify IPv6 does not escape when the server supplies no IPv6 tunnel route; and verify split-routing exclusions do not accidentally broaden beyond the user-configured CIDRs. A successful build or unit test cannot establish packet-level leak freedom.

### OVN-10 — Manual profile preparation does not catch the encrypted-storage failure path

**Status: correction applied on audit branch; CI/device verification pending.**

`DetailActivity.loadVpnProfile()` parses the selected profile, configures routing/DNS and calls `ProfileManager.setTemporaryProfile()` inside a `try` that catches `IOException` and `ConfigParser.ConfigParseError`. The vendored `ProfileManager.saveProfile()` deliberately throws `IllegalStateException` when encrypted profile output fails, refusing to fall back to plaintext (SEC-F16). That runtime exception is not caught by `loadVpnProfile()`, so a Keystore/EncryptedFile failure can escape the manual preparation path instead of being converted into a controlled profile-load failure. The same storage failure is also swallowed by Auto Mode's broad `catch (Exception)` (OVN-01), producing misleading timeout behavior.

**Change made (commits `69688c3403976f2e5242caa286fb4cf4d8f35481` and `d17501a9c64ca9ab91c3cf22e3b7d26a90e6d3c4`):** manual profile loading now catches runtime preparation/storage failures and returns a controlled failure without weakening ProfileManager's fail-closed encryption. A per-load flag prevents `prepareVpn()` from mistaking a local storage failure for a missing profile and starting an unnecessary network download; it shows the existing recoverable profile error instead. A source-shape regression check covers the catch and no-redownload guard. Fault-injection verification of the encrypted-storage failure remains pending.


### OVN-12 — SSTP DNS-over-HTTPS helper uses an independent redirect-following HTTP stack

**Status: contained to fixed HTTPS bootstrap endpoints; redirect authority is not explicitly verified.**

A broader app-network inventory found `app/src/main/java/vn/unlimit/vpngate/network/SstpHostResolver.kt` as a separate `HttpURLConnection` client. It queries only two hard-coded HTTPS DoH endpoints (`https://1.1.1.1/dns-query` and `https://dns.google/resolve`) and requests JSON A records. Unlike the collector's `OkHttpFetcher`, this helper does not disable automatic redirects, does not inspect the final URL/redirect chain, and does not explicitly pin the response to the original endpoint authority. It also catches `Throwable` and returns null, which can obscure serious runtime failures (including cancellation if called from a cancellable context).

This is not an OpenVPN profile-download path and does not establish a current exploit. It is nevertheless relevant to OVN-06 because the app-wide Network Security Config permits cleartext globally, and this helper is an independent network stack. Its fixed HTTPS starting URLs reduce exposure, but explicit redirect confinement and bounded response-size handling should be added before treating it as equivalent to the guarded collector transport.

**Required correction:** prefer the shared fetch abstraction with a source-specific HTTPS-only redirect policy, or disable redirects and reject any response whose final URL authority/scheme differs from the configured DoH endpoint. Catch expected I/O/URL exceptions rather than `Throwable`; preserve coroutine cancellation if the helper is made suspending. Add tests for cross-authority redirects, HTTPS-to-HTTP downgrade, oversized/truncated JSON, malformed DNS answers, and fallback from Cloudflare to Google. Do not add a static allowlist for VPN Gate's rotating cleartext mirrors; this finding concerns the separate fixed DoH endpoints only.

### OVN-13 — OpenVPN control-socket protection failure is acknowledged as success

**Status: Java descriptor transport/lifecycle hardened; protect-failure semantics remain blocked on the missing native source.**

The OpenVPN Android management path receives the engine's ancillary socket descriptor for `PROTECTFD`. In `OpenVpnManagementThread.protectFileDescriptor()`, the result of `mOpenVPNService.protect(fdint)` is only logged when false. The method returns no success value. In `processNeedCommand()`, the `PROTECTFD` case leaves the default response status as `ok` and then sends `needok 'PROTECTFD' ok` even if protection failed or the descriptor was missing. Reflection failures are also logged without converting the request into a failed connection state.

This is inherited from the upstream `schwabe/ics-openvpn v0.7.65` implementation, not introduced by VpnM. OpenVPN's Android documentation says this callback exists to exempt the remote socket from being routed into the VPN. The native `protect_fd_nonlocal()` calls `management_android_control(..., "PROTECTFD", ...)`, but discards its boolean return. The management helper does return false when the answer is not `ok`, yet the socket caller ignores that result and continues toward `connect()`. Thus, a Java-only change from `ok` to `cancel` improves observability/protocol correctness but does **not** guarantee the native connection attempt aborts.

There are two distinct failure layers:
1. Java currently acknowledges success even when `VpnService.protect(fd)` returns false, the descriptor is missing, or descriptor extraction fails.
2. The vendored native OpenVPN binary's source implementation ignores the management callback result. The repository contains prebuilt `libopenvpn.so` files for four ABIs, but no corresponding OpenVPN C source/build recipe in `vpnLib` was found during this audit. Therefore, a complete native fix cannot be claimed from the current Java source alone.

**Required correction:** first make Java return a truthful `cancel` and emit a typed local failure; then ensure the current native attempt is stopped at the service/process boundary when protection fails, since the current native caller ignores `cancel`. The long-term complete fix is to vendor the exact matching OpenVPN C source and patch `protect_fd_nonlocal()` to check the boolean result and fail the connection before using an unprotected socket, then rebuild and package all supported ABIs (arm64-v8a, armeabi-v7a, x86, x86_64). Do not patch an unrelated upstream version without provenance verification. Add fault-injection tests for protect=true, protect=false, missing ancillary FD, reflection failure, and network handover. Verify on-device that no control socket is routed into its own TUN and that protection failure cannot be recorded as a successful connection.

Reference evidence: OpenVPN Android integration contract and native source show the PROTECTFD flow; the current `socket.c` caller discards `management_android_control()`'s result, while `manage.c` returns false for non-`ok` responses. This is the key reason a Java-only `cancel` response is insufficient.

Relevant reference implementation/docs: OpenVPN Android integration contract (`doc/android.txt`), socket callback (`src/openvpn/socket.c`), and management callback return semantics (`src/openvpn/manage.c`). See also the vendored Java implementation in `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java`.

### OVN-14 — Underlying-network change detection uses a coarse legacy identity

**Status: inherited upstream behavior; network-handover reliability risk; device verification required.**

`vpnLib/src/main/java/de/blinkt/openvpn/core/DeviceStateReceiver.java` listens for `ConnectivityManager.CONNECTIVITY_ACTION` and obtains the active network through deprecated `getActiveNetworkInfo()`. It classifies a newly connected network as the same network when only `NetworkInfo.getType()` and `NetworkInfo.getExtraInfo()` match the previous values. It does not compare Android `Network` handles or validated transport/capability identity. The source even contains a disabled block that would have appended Wi-Fi BSSID/network ID, but that logic is commented out.

The receiver forwards this boolean to `OpenVpnManagementThread.networkChange(sameNetwork)`. That method sends either `network-change samenetwork` or `network-change` to the OpenVPN engine. Per OpenVPN's Android integration notes, the distinction matters: without peer-id, a changed network causes a USR1 reconnect, while a same-network event primarily re-protects sockets. Two distinct underlying networks that reuse the same type and extra-info (e.g. same SSID/APN identity) can therefore be misclassified as unchanged and delay or prevent the expected reconnect.

**Required correction:** on supported Android versions, track the active `Network` identity with `ConnectivityManager.NetworkCallback` and compare network handles plus relevant capabilities/transports; retain a carefully bounded compatibility path for older Android versions. Ensure transient loss/availability events are debounced without suppressing real handovers. Test Wi-Fi→mobile, mobile→Wi-Fi, Wi-Fi AP roam with same SSID, same-SSID different AP/network, cellular handover, no-network interval, and rapid flapping on Android 8/10/13/14+. Verify both peer-id and non-peer-id profiles. Do not infer network identity from SSID alone.


### OVN-15 — OpenVPN native runtime is shipped as prebuilt binaries without matching source/build provenance

**Status: partially resolved at binary-identity level; reproducible native source/build provenance remains a release-maintenance gap.**

The repository contains only prebuilt OpenVPN native libraries under `vpnLib/src/main/jniLibs`; the recursive source tree contains no matching OpenVPN C source tree or NDK build recipe under `vpnLib`. The README identifies an upstream Android app baseline (`schwabe/ics-openvpn v0.7.65`) but does not identify the exact native OpenVPN core commit, compiler/NDK version, configure flags, patch set, or reproducible build procedure.

The current package includes `libopenvpn.so`, `libovpnexec.so`, and `libovpnutil.so` for arm64-v8a, armeabi-v7a, x86, and x86_64. For `libopenvpn.so`, the Git blob identities/sizes are:
- arm64-v8a: `fc6e8167cb07675286f8c14cb607c0f035f5f482` / 6,661,536 bytes
- armeabi-v7a: `2901d2b1ccd1fdc21aaaf578bae747bb22ead1fe` / 4,423,804 bytes
- x86: `1b7993eb9878df051ad6f00a6a9fec264e97ba0d` / 6,261,516 bytes
- x86_64: `b376917332ae80690df65dc073af04341591fcd7` / 7,618,368 bytes

These are Git object identities, not cryptographic attestations of compiler provenance or proof that binaries were built from the stated README baseline. Subsequent APK inspection confirmed that each ABI's embedded OpenVPN identity is `icsopenvpn/v0.7.65-0-g566ebc9f2`; ARM ELF metadata identifies NDK r30-beta1 / Android Clang 21. This materially improves revision/toolchain attribution, but the source tree and reproducible build inputs are still missing.

**Required correction:** recover or reconstruct the exact native source and patch set, record the OpenVPN core commit, NDK/Clang versions, build flags, and reproducible build steps, then add a CI job that builds and packages each supported ABI and compares the produced artifact metadata. Until this is done, native-level fixes such as the OVN-13 PROTECTFD handling cannot be safely delivered or verified by modifying Java alone.

## Required trace matrix

| Area | Required evidence |
|---|---|
| Dependency and provenance | Gradle inclusion, source tree, exact upstream commit, local patch series, binary hashes/toolchain |
| Profile model/storage | Parsing, validation, server identity, Room cache, temporary profile, encryption/fallback, cache invalidation |
| Profile acquisition | VPN Gate descriptor, URL/token refresh, redirects, mirror allowlist, body validation, download, repair, cancellation, batch concurrency |
| Manual connection | UI action → profile selection/download → parse → auth defaults → split routing/DNS → temporary profile → service start → tunnel established |
| Auto Mode | Eligibility gate, cache-only invariant, attempt arm/reset, profile lookup, preparation/start result, timeout/cancellation, history attribution and retry behavior |
| VPN service lifecycle | VpnService declaration, consent, foreground notification, start/stop/reconnect, process death, Android 8+ background restrictions |
| Routing and DNS | TUN builder, allowed/disallowed apps, IPv4/IPv6 routes, DNS, MTU, bypass policy, leak tests and shared routing policy |
| Network binding | Socket protection/binding, underlying network selection, reconnect/network handover, VPN-under-VPN behavior |
| Native/runtime packaging | JNI declarations, required ABI `.so` inventory, missing-library detection, NDK/CMake, manifest merge, APK contents, native version strings |
| Security | CA/hostname/server-role checks, auth defaults, credentials/config redaction, profile encryption and fallback, backup/restore, exported components |
| R8/resources | Keep rules, reflection/AIDL/JNI reachability, shrink configuration, resource packaging and minified-runtime tests |
| Tests/CI | Unit/instrumentation coverage, concurrency/cancellation, ABI build matrix, static checks, artifact inspection, device-only acceptance tests |

## Additional engineering recommendations

1. Establish a single typed OpenVPN connection lifecycle contract: `PREPARING → START_REQUESTED → CONNECTING → CONNECTED → DISCONNECTING → DISCONNECTED/FAILED`. State transitions must be attempt-ID scoped so stale callbacks from an earlier attempt cannot complete a newer one.
2. Separate local preparation failures (missing/invalid profile, parse failure, storage failure, permission missing, service-start rejection) from remote endpoint failures (TLS/auth/transport). Only attributable remote failures may affect server health ranking.
3. Keep parsing/validation and profile transformation off the main thread where safe; keep Android service/VPN API calls on the required thread. Measure rather than assume performance gains.
4. Build a deterministic profile validation stage before service start: size/encoding bounds, required client directives, valid remote host/port, protocol-port consistency, certificate/key pairing, unsupported directives and server identity policy.
5. Add a no-leak acceptance suite: DNS, IPv4, IPv6, IPv6-disabled servers, tunnel loss, reconnect, captive portal, Wi-Fi/mobile handover, split-tunnel allowlist/denylist, and excluded-app behavior.
6. Add observability with structured, redacted events and monotonic timestamps for profile lookup, parse, service start, first CONNECTED state, first byte, teardown request and teardown completion. Never log credentials, inline keys, full profiles, or sensitive tokens.
7. Benchmark TCP and UDP separately on the same device/network/server set; record connection latency, throughput, CPU, memory, battery and reconnect recovery. Do not tune MTU/ciphers globally without reproducible measurements.
8. Add reproducible CI artifact checks: inspect merged manifest and APK/AAB native entries for every ABI, run minified release smoke tests, verify JNI symbols/load paths, and archive test reports plus binary checksums.
9. Review GPL obligations and notices for the vendored upstream source and native artifacts before any distribution; retain provenance and license files.
10. Keep OpenVPN's engine independent from protocol selection and Auto Mode policy. Expose a narrow adapter/lifecycle API shared at the orchestration layer, while preserving protocol-specific internals.

## Audit status

**In progress; not yet complete.** Source-tree inventory, upstream comparison and first integration paths have been inspected. OVN-01 remains a high-priority defect candidate; OVN-02 through OVN-08 and OVN-10 require the listed policy/provenance/runtime checks. OVN-09 has one narrowly scoped code correction committed, but no CI or device verification has yet been completed. No runtime/device verification is claimed.

## Acceptance standard

Each trace-matrix row and finding must have concrete source references and a disposition (pass, defect, risk, or device-only verification). Changes must be narrowly scoped to `audit/openvpn-module-wiring`, regression-tested where feasible, and committed only to this branch. A green build alone is not proof of correct VPN runtime behavior. No merge to `main` or other protocol branches without explicit approval.

## Initial limitations

Repository source and metadata were inspected through GitHub. No local Android SDK/device session was available in this audit step, so actual APK extraction, native ELF inspection, on-device tunnel/leak testing, and measured performance remain outstanding.

### CI status at HEAD `51ef47859bba968d352bca6a3f069f9a296c57cb`

The Android CI run `48931492973` (run 1296, push event) was still **pending** when checked on 2026-12-12. GitHub had not yet created any jobs for that run, so no conclusion can be drawn from it. The earlier successful run `48891186951` remains evidence for the earlier code commit only, not for this latest HEAD. Check the current run again before marking the branch build-verified.


## Native source recovery investigation — 2026-12-12

**New result: a reproducible upstream source baseline has been located, but binary provenance is still unproven.**

The local `vpnLib/README.md` points to `schwabe/ics-openvpn` tag `v0.7.65`. GitHub resolves that tag to full commit `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`. Its source tree contains `main/src/main/cpp/CMakeLists.txt` (blob `82a8bbbe3cf6c9a26207023130f7ff8c4c35b661`) and a native OpenVPN 2 submodule gitlink at `main/src/main/cpp/openvpn` pointing to `schwabe/openvpn` commit `566ebc9f23259f5d55a8cc763c761073090f0595`. The CMake file explicitly compiles `src/openvpn/socket.c`, `src/openvpn/manage.c`, and the OpenVPN native shared library, so this is a concrete source-recovery route for investigating OVN-13 rather than a guessed source version.

The same tag records additional native dependency gitlinks: OpenVPN 3 `c4f61851e119dbe4cd57521a7ff4b0e5805fa65e`, Asio `8806a6803cde7054c3049d3666d3ec36786568c5`, fmt `1be298e1bd68957e4cd352e1f676f00e07dcfb57`, LZ4 `5ff839680134437dbf4678f3d0c7b371d84f4964`, and mbedTLS `b1c8e41ae3b36a9a88e0cbee10ed38a577b54726`. The OpenSSL submodule gitlink is pinned to `19a1b558a09892381199b2d1484fe1c0ba6d76cf` and must be checked out at that exact SHA before any build attempt.

**Important version discrepancy:** the current upstream `hoang-rio/vpnLib` README now says it was built from `ics-openvpn v0.7.69` (upstream vpnLib HEAD `3d567e3751feb27136e07f8297042e567df29dc4`, dated 2026-11-30), while this repository's vendored `vpnLib/README.md` still says `v0.7.65`. This does not establish which exact source produced the currently vendored binaries. The upstream vpnLib repository's `src/main` also contains only Android Java/AIDL/assets/resources and prebuilt `jniLibs`, not the missing native CMake source tree. Therefore it is not a direct native source archive.

The upstream `ics-openvpn v0.7.65` CMake file itself configures OpenVPN 2 and OpenVPN 3 builds, builds `ovpnutil` and `osslutil`, and uses native dependency submodules. This confirms the absence of `libosslutil.so` in the current VpnM package is a packaging/source mismatch worth tracing; do not assume the Java load path is reachable or silently add a library without establishing call reachability and ABI compatibility.

**Next verification steps (not yet completed):**
1. Retrieve the exact gitlinks for OpenSSL and all native dependencies from tag `v0.7.65`, then obtain a complete recursive source checkout pinned to those immutable SHAs.
2. Compare the local Android Java sources and native packaging metadata against the upstream tag and against upstream `hoang-rio/vpnLib` history to identify whether the local module actually descends from v0.7.65 or contains later cherry-picks.
3. Inspect each shipped ELF's build-id, exported JNI symbols, linked dependencies, and embedded version strings; compare these against clean builds for all four ABIs. A matching version string alone is not sufficient.
4. Only after establishing a defensible source/binary match, patch the native `PROTECTFD` caller to honor `management_android_control()` failure and rebuild all shipped ABIs. Do not treat a Java-only response change as a complete fix.

### CI status at HEAD `6f605a633b06226e64cfa797383d4cc713c2859a`

GitHub Actions run `48934535449` (Android CI, run 1318) is attached to this exact HEAD and was **pending** when checked on 2026-12-12. The jobs endpoint returned no jobs yet, so there is no build result to report. Run `48934508166` (run 1317, HEAD `102aeeda27cf3a910eb5657883a0018872c84aab`) was still in progress at the same check. Neither run currently proves the latest branch build passes.


## OVN-13 native call-site trace — source-level confirmation (2026-12-12)

The pinned OpenVPN 2 source at `schwabe/openvpn@566ebc9f23259f5d55a8cc763c761073090f0595` has now been inspected directly.

- `src/openvpn/manage.c`: `management_android_control()` calls `management_query_user_pass(..., GET_USER_PASS_NEED_OK, ...)` but does not check that function's boolean result. It then returns whether the response password equals `"ok"`. If the management query is interrupted, the cleared response remains non-ok and this helper returns false.
- `src/openvpn/manage.h`: declares `management_android_control()` as returning `bool`.
- `src/openvpn/socket.c`: `protect_fd_nonlocal()` is declared `static void`, sends `PROTECTFD`, and discards the boolean return from `management_android_control()`.
- The helper is called from two distinct paths:
  1. `openvpn_connect()` immediately before the native `connect()` call.
  2. `phase2()` after TCP/UDP/SOCKS setup when a socket descriptor remains valid.
- Therefore the defect is not simply “Java always says success”: even if the Android management response is correctly changed to non-ok on protect failure, native `socket.c` still proceeds unless the boolean is propagated and acted on at both call sites. The TCP connect path must not call `connect()` after failed protection. The phase2 path must close/abort the socket setup and report a fatal connection setup error through the engine's existing signal/error flow.

**Patch design (not yet applied):** change `protect_fd_nonlocal()` to return `bool` (local addresses return true; missing management/protect rejection return false or use the project's established fatal path); check the result in both call sites; in `openvpn_connect()` return a deterministic failure before `connect()`; in `phase2()` enter its established teardown/error path before publishing the socket as ready. Add native unit/integration coverage for management response `ok`, `cancel`, management disconnect/interruption, local-address exemption, TCP remote connect, UDP remote setup and SOCKS proxy setup. The exact failure propagation needs to respect this pinned revision's socket and signal conventions; no guessed errno or signal has been inserted.

**Additional observation:** `management_android_control()` itself also ignores the boolean return of `management_query_user_pass()`. Its current cleared-structure behavior makes interruption appear as false in the response comparison, but this is implicit. The patch should explicitly check the query result and return false, making the management contract clear and testable.

Source files inspected:
- `src/openvpn/socket.c` blob `7c6217af91df225c9baebf86b0c89893df0f6e45`
- `src/openvpn/manage.c` blob `b88e4b40d72f03ba64b026f050fbef9d2c3c3fc8`
- `src/openvpn/manage.h` blob `4627448201d2600fad79250376795299bc36b023`

### CI status refresh

- Run `48935821261`, commit `d0b521fc2a6287ce8f1e1a992797ca5292da981b`: **success** (`build-pro`).
- Run `48935835595`, commit `d76b335e1ca781bc70cb57e1cc5a6951db8fd056` (current branch HEAD at the time of check): **in progress** (`build-pro`).
- The successful `d0b521f` run verifies that commit only; it does not yet verify the later report-only commit `d76b335`.


## OVN-13 call-graph refinement and CI verification — 2026-12-12

The earlier two-call-site summary is refined by tracing the surrounding callers in the pinned OpenVPN 2 revision:

- In `phase2_tcp_client()`, `socket_connect()` invokes `openvpn_connect()`. A nonzero connect/protection status causes `socket_connect()` to close the descriptor, set it to `SOCKET_UNDEFINED`, and register `SIGUSR1` with reason `connection-failed`. `phase2_tcp_client()` then returns when it sees the signal. Consequently, if protection failure is represented as a nonzero status from `openvpn_connect()`, the existing caller already tears down the TCP socket—but the current implementation never does this because `protect_fd_nonlocal()` is void and discards the management result.
- `link_socket_init_phase2()` makes a second protection attempt only when `sock->sd != -1`, after the TCP/UDP/SOCKS setup helper returns. For a TCP client, this can be a second attempt on the already-connected descriptor; it is not a substitute for protecting before `connect()`. For UDP, this is the main protection point after socket creation. The current code still ignores its result and then proceeds to `phase2_set_socket_flags()` and address publication.
- In UDP-over-SOCKS, the TCP control connection is protected by the `openvpn_connect()` path; the UDP data socket is handled by the later phase-2 protection call. Both descriptors therefore need explicit, independently checked protection outcomes.
- `management_query_user_pass()` returns false when its standalone management wait/event loop is interrupted by a signal. `management_android_control()` currently ignores that boolean and relies on the cleared response password failing the later `strcmp("ok", ...)`. The safer explicit contract is: if the query returns false, return false immediately; otherwise compare the response token.

This narrows the native patch design: preserve the established TCP teardown semantics by translating a failed protect operation into a nonzero local setup result before the native `connect()`; do not label it as a remote-server failure or feed it into server bad-ranking. For the later UDP/data-socket protection point, use a local fatal/setup-abort path that prevents the descriptor from reaching the ready state. The exact signal severity and whether to use a dedicated local error classification must be verified against the Android service adapter before implementation. No native code has been changed yet.

### Latest CI verification

GitHub Actions run `48938243528` is now **completed / success** for exact branch HEAD `31824f265217503996e0bec167ef86c6ab8b3e8d`. Its `build-pro` job completed successfully, including unit tests, split-routing/SoftEther tests, app and SoftEther instrumentation compilation, Debug APK assembly, ARM64-compatible Debug APK assembly, Release APK assembly, signed ARM64-compatible Pro Release APK, and Pro APK upload. The AAB and per-ABI release APK steps were skipped by workflow conditions. This is a build/CI result only; it is not native PROTECTFD runtime validation or an on-device VPN/leak test.

The earlier pending status recorded for run `48938243528` is superseded by this result. No changes were made to `main` or `feature/softether-native-engine`; no PR or merge was created.


## OVN-13 Android management response trace — confirmed Java-side defect (2026-12-12)

The Android response path has now been traced in the exact VpnM audit-branch sources, closing an important gap in the earlier native-only analysis:

- `OpenVpnManagementThread.processNeedCommand()` initializes `status = "ok"`. In its `PROTECTFD` case it dequeues a descriptor and calls `protectFileDescriptor(fdtoprotect)`, but it never changes `status` based on the result. It then unconditionally sends `needok 'PROTECTFD' ok`.
- `protectFileDescriptor()` currently returns `void`. It calls `mOpenVPNService.protect(fdint)`; when Android returns false it only logs `Could not protect VPN socket`, closes the transferred descriptor, and returns. Reflection/descriptor errors are also logged without communicating failure to the management response.
- The `PROTECTFD` branch does not null-check the dequeued descriptor before passing it to the helper. The helper catches a resulting `NullPointerException`, logs it, and the caller still reports `ok`.
- The legacy asynchronous `PROTECTFD: ` command branch also calls the void helper and has no response channel; the pinned native `management_android_control(..., GET_USER_PASS_NEED_OK, ...)` path uses the synchronous `NEED-OK` command path above.

This confirms a two-layer failure-propagation defect: the Android layer can falsely acknowledge protection, and the native layer independently discards the boolean returned by `management_android_control()`. Both sides must be corrected together. A Java-only change that sends `cancel` is insufficient until native `socket.c` checks the returned boolean; conversely, a native-only check cannot detect the real Android protect failure while Java always answers `ok`.

**Required coordinated correction (not yet applied):**
1. Change the Android descriptor-protection helper to return a structured success/failure result. Return failure for a missing descriptor, descriptor extraction/reflection failure, Binder/RemoteException, or `VpnService.protect(fd) == false`; close the transferred descriptor in a guaranteed cleanup path.
2. In `processNeedCommand()`, set response to `ok` only on confirmed success; otherwise respond `cancel`. Do not swallow a protect failure as a warning-only event.
3. In native `management_android_control()`, explicitly check `management_query_user_pass()` and return false on interruption/cancel; then check the actual response token.
4. In native `protect_fd_nonlocal()`, return and propagate failure at both TCP pre-connect and UDP/data-socket setup call sites. Ensure failure cannot be misclassified as a remote endpoint failure or used to penalize server ranking.
5. Add JVM tests for descriptor missing, reflection failure, protect true/false, Binder exception, and guaranteed close; add native tests for management ok/cancel/interruption and TCP/UDP/SOCKS paths.

The Java/Kotlin management source is present in VpnM, but the corresponding pinned C sources are not currently vendored as editable source in this repository (the shipped native libraries are prebuilt). The audit branch has since hardened the Java side: received ancillary descriptors are closed on all paths; TUN descriptor attachment and the matching management write are serialized as one operation; pending ancillary state is reset in a finally block; and buffered management events are ignored after session shutdown. These changes close Java-side ownership and stale-session hazards, but do not change the inherited false-success behavior of `VpnService.protect(fd)`: the Java helper still cannot safely propagate a failed protection result through the shipped native caller. The coordinated native fix remains blocked.

Relevant VpnM source files at the audited HEAD:
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVpnManagementThread.java` (blob `77c80b14d38e04e1f04510acce43ec5d5aad9529`)
- `vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java` (blob `c7a10bd8e114e80518f5583ce0916e74f22e39d9`)


## OVN-13 connection-failure classification guard and final CI artifacts — 2026-12-12

A further caller-level check changes the native patch acceptance criteria:

- `openvpn_connect()` currently calls `protect_fd_nonlocal()` before `connect()`, but the helper is `void` and the management result is ignored.
- `socket_connect()` treats every nonzero return from `openvpn_connect()` as a TCP connection failure: it closes the socket and registers `SIGUSR1` with the exact text `connection-failed`. In this pinned revision, `register_signal()` maps that text to `SIG_SOURCE_CONNECTION_FAILED`.
- Therefore, a naive patch that returns an arbitrary nonzero errno for Android `VpnService.protect()` failure would flow into the existing connection-failed classification. That would incorrectly conflate a local Android protection failure with a remote endpoint failure and may contaminate server/protocol health accounting.
- The later `link_socket_init_phase2()` protection check is also before `phase2_set_socket_flags()` and `linksock_print_addr()`; it must abort socket publication on failure. It is distinct from the earlier pre-connect check and may protect the same TCP socket again. UDP sockets and UDP-over-SOCKS data sockets rely on this later check; the SOCKS TCP control socket uses the pre-connect path.

**Updated implementation gate:** do not implement protection failure as a generic nonzero `openvpn_connect()` status unless the caller is also changed to preserve a distinct local-failure classification. The patch must explicitly distinguish (a) DNS/remote/connect failures from (b) local descriptor transfer/protection failures, and tests must prove the latter cannot create a remote-server bad verdict, consume a remote retry budget, or silently become a timeout. A dedicated internal result/signal or explicit management-to-app local-error path is preferable to overloading `SIGUSR1 connection-failed`. The exact propagation route still needs an end-to-end source trace through OpenVPNService status delivery and AutoModeController outcome mapping before code is changed.

### CI run and artifacts

The latest branch HEAD `9cf340817bae6769b5cf2790f1a3ada084831eb2` passed workflow run `48939725053` (`build-pro`, success). Its completed steps include unit tests, split-routing and SoftEther unit tests, app/SoftEther instrumentation compilation, Pro Debug APK, ARM64 Android 8+ Debug APK, Pro Release APK, signed ARM64 Android 8+ Pro Release APK, and unit-test report upload. Available artifacts at run completion:
- `apk-pro` (artifact `16602935362`)
- `vpnm-pro-debug-apk` (artifact `16602795187`)
- `vpnm-pro-arm64-android8-release-apk` (artifact `16602711759`)
- `unit-test-reports` (artifact `16602666212`)
- `vpnm-pro-arm64-android8-debug-apk` (artifact `16602502145`)
- `softether-instrumentation-apks` (artifact `16601574641`)

The preceding run `48939632485` on commit `4520cab500a734b8bcffbf7f63dea98389481ee4` failed at Unit tests because Gradle could not resolve `org.gradle.toolchains.foojay-resolver-convention:1.0.0` from the configured plugin repositories. The newer HEAD run succeeded, so the failure is recorded as a transient dependency-resolution/build-environment failure rather than a code regression. A separate older run `48938243528` also succeeded on the previous report commit.

The GitHub Actions build does not build the missing pinned OpenVPN C sources from this VpnM tree and does not test PROTECTFD behavior. No APK has been installed or runtime-tested as part of this audit step.


## OVN-15 ELF identity and four-ABI verification — 2026-12-12

The CI Pro APK artifacts were downloaded and the actual `libopenvpn.so` files extracted and inspected with `file`, `readelf`, `strings`, `llvm-objdump`, and Git's blob hashing.

All four ABI files in `app-pro-debug.apk` match the previously recorded Git blob IDs byte-for-byte (the output of `git hash-object` is identical to the tracked Git blob SHA):

| ABI | Size | Git blob SHA (exact match) |
|---|---:|---|
| arm64-v8a | 6,661,536 | `fc6e8167cb07675286f8c14cb607c0f035f5f482` |
| armeabi-v7a | 4,423,804 | `2901d2b1ccd1fdc21aaaf578bae747bb22ead1fe` |
| x86 | 6,261,516 | `1b7993eb9878df051ad6f00a6a9fec264e97ba0d` |
| x86_64 | 7,618,368 | `b376917332ae80690df65dc073af04341591fcd7` |

Each ABI embeds the same build identity with the matching ABI suffix:
`OpenVPN 2.7-icsopenvpn [git:icsopenvpn/v0.7.65-0-g566ebc9f2]`, built on `Sep 7 2026`. This matches the pinned OpenVPN source commit prefix `566ebc9f2` and the v0.7.65 tag. The ELF files are stripped and have no GNU build-id note. The ARM64 and ARMv7 files report Android API 23 and NDK r30-beta1 (14904198) in their ELF identification. Embedded compiler strings identify Android Clang 21 builds. Thus the exact four shipped OpenVPN core binaries are now positively matched to the pinned source revision at the embedded revision/build-string level and byte-for-byte to the repository's tracked binaries. This closes the earlier uncertainty about the `libopenvpn.so` provenance. It does not prove that the build was reproducible from the available source tree, nor does it independently attest the toolchain inputs beyond the embedded metadata.

### Binary-level confirmation of the ignored management return

The ARM64 ELF exports `management_android_control` and `management_query_user_pass`. Disassembly of `management_android_control` shows a call to `management_query_user_pass`; the return value in the return register is then overwritten by loading/comparing the response password bytes. The function returns the comparison result and does not branch on the query function's boolean result. This independently confirms that the shipped binary contains the same ignored-boolean behavior found in the pinned source.

The ELF also exports `openvpn_connect` and `link_socket_init_phase2`. The native management/protection path is therefore present in the actual shipped core, not an unused or absent source-only code path.

### Artifact scope

- The Pro Release APK artifact contained ARM64 and ARMv7 OpenVPN libraries.
- The Pro Debug APK artifact contained all four ABIs and was used for the complete four-ABI comparison.
- The signed ARM64 Android 8+ Release APK is a separate CI artifact; this ELF comparison used the Pro Debug APK because it carries all four ABIs.
- These are inspection results of the CI artifacts, not an on-device PROTECTFD test. No source or binary changes were made.


## OVN-13 Auto Mode outcome propagation — local-failure classification requirement (2026-12-12)

The end-to-end Auto Mode consumer was traced to avoid choosing a native signal that would silently poison server health:

- `TunnelStateWatcher.updateState()` completes the armed OpenVPN attempt-failure callback only for `ConnectionStatus.LEVEL_AUTH_FAILED`. `LEVEL_NOTCONNECTED` only reports a loss when `connectedStack == OPENVPN`; before a tunnel is established, that guard normally does not complete the armed attempt.
- `AndroidConnectionAdapter.awaitArmedOutcome()` maps that callback to `AttemptOutcome.NATIVE_ERROR`; if no callback arrives before the attempt deadline, it returns `TIMED_OUT`.
- `AutoModeController` treats `NATIVE_ERROR` as `HistoryOutcome.FAILURE / SERVER_REJECTED` and marks endpoint rejection evidence. It treats `TIMED_OUT` as `HistoryOutcome.NEUTRAL / TIMEOUT_UNATTRIBUTED`, but still records a session wedge against that server and excludes/reorders it under the wedge policy.
- A generic thrown exception from the synchronous adapter connect stage is already handled as `CONNECT_THREW / NEUTRAL`, but PROTECTFD occurs asynchronously inside the native service after `VPNLaunchHelper.startOpenVpn()` returns; it does not naturally enter that synchronous exception path.

Consequently neither generic native connection-failure nor current timeout behavior is an acceptable representation of a local `VpnService.protect()` failure. It must be a dedicated local attempt outcome, with an explicit path from the Java management thread/service to the app's armed watcher and controller. The app-side outcome must record a neutral local reason (for example, `PROTECTFD_FAILED` / `LOCAL_SOCKET_PROTECTION_FAILED`), must not call `recordWedge(server, ...)`, and must not set `sawEndpointRejection`. This is now a mandatory acceptance criterion for OVN-13, alongside socket teardown and descriptor cleanup.

**Do not implement** by mapping PROTECTFD failure to `LEVEL_AUTH_FAILED` or by reusing `SIGUSR1 connection-failed`: the former currently becomes a durable server rejection; the latter does not have a dedicated early-failure mapping in the watcher and can become a timeout/wedge. A safe implementation needs coordinated changes to the native management result, Android management response, `TunnelStateWatcher`, adapter outcome model, Auto Mode history reason/handling, and unit tests. No production code change is made in this audit commit.


### OVN-16 — DeviceStateReceiver shares screen state and traffic-window data across threads

**Status: correction applied on audit branch; CI/device verification pending.**

`VpnStatus.updateByteCount()` dispatches listeners on the caller's thread. For OpenVPN 2, byte-count updates arrive from the management reader thread, while screen and connectivity broadcasts arrive on Android's main thread. `DeviceStateReceiver` previously read and wrote its `network`, `screen`, and `userpause` state without cross-thread visibility guarantees, and the screen-off traffic sliding window was a mutable `LinkedList` accessed from both callback paths.

The audit branch marks the three connection-state fields volatile and protects screen transitions plus traffic-window access with a dedicated lock. The traffic-window pruning path also handles an empty window explicitly. A low-traffic pause is posted back to the main looper and re-checks the screen state before sending the management pause command, preventing a stale pause from racing after a screen-on resume.

**Remaining verification:** run screen-off traffic-threshold tests while byte-count updates are active; exercise simultaneous screen-on/network-loss events and rapid transitions on Android 8/10/13/14+. The source change is not a substitute for those runtime checks.


### OVN-17 — Forced process stop waits while holding the process-identity lock

**Status: correction applied on audit branch; CI passed on commit `8509285`; new correction awaits CI.**

`forceStopOpenVpnProcess()` previously held `mProcessLock` while sleeping for up to one second after interrupting the process thread. The lock protects process/thread identity and is also used by the process-completion callback and replacement path. Holding it during a timed wait unnecessarily blocks those paths and can delay cleanup/replacement bookkeeping. The method now snapshots and interrupts the exact thread under the lock, releases the lock, then joins that thread for at most one second. If the caller is interrupted, its interrupt status is restored. It also avoids self-join.

The preceding audit head `8509285ae872711f29a39e77a5beaac88233a507` passed workflow runs #1588 and #1590. This confirms the earlier lifecycle, management, log, and DeviceStateReceiver changes compile and pass the configured CI workflow; it does not establish device-level VPN behavior. This OVN-17 change is newer and requires its own CI run.

**Runtime verification still required:** replace a live session while the old process is exiting; verify the command handler remains responsive; confirm an interrupted service command preserves interruption and does not start a replacement before the old process has been given its bounded shutdown window.


### OVN-18 — Orbot status callback assumes a non-null Intent extras Bundle

**Status: correction applied on audit branch; CI pending.**

The management thread's registered Orbot `onStatus()` callback iterated
`statusIntent.getExtras().keySet()` without checking whether the Intent or
Bundle was null. An empty status broadcast could therefore throw a
NullPointerException on the broadcast/callback path. The callback now treats
missing Intent/extras as an empty status event and returns safely. For populated
events it logs only extra key names, not values supplied by the external app,
reducing unnecessary external-data exposure in debug logs.

This is separate from the OrbotHelper broadcast-context guard already recorded
under the earlier lifecycle work: that guard protects outbound broadcast after
callback removal; OVN-18 protects inbound status parsing.

**Runtime verification:** deliver status broadcasts with null Intent, null
extras, empty extras, and normal extras while the session is both active and
shutting down.


### OVN-19 — Queued DeviceStateReceiver registration can outlive its VPN session

**Status: correction applied on audit branch; CI pending.**

The service creates a `DeviceStateReceiver` on the command-handler thread but
posts its actual registration to the main looper. If the OpenVPN process exits
or permission is revoked before that queued callback runs, the callback could
register a receiver for a session that has already ended. The service teardown
also used the global `mDeviceStateReceiver` field as the condition for
unregistering the receiver argument; a stale receiver could therefore be left
registered when the field had already been cleared or replaced.

The queued registration captures its exact management instance and
checks that it is still active and permission has not been revoked. A dedicated
receiver lock now makes the active-session check plus registration one atomic
transaction relative to teardown: `endVpnService()` cannot clear the receiver
before a queued callback registers it. Teardown clears the active management
reference and captures/clears the receiver under the same lock, then posts
removal to the main looper. The receiver reference is volatile for Binder and
service callback visibility. The unregister helper checks its argument itself,
removes its byte-count listener, and treats an already-unregistered receiver
as idempotent teardown rather than printing a stack trace.

The preceding branch head `8509285ae872711f29a39e77a5beaac88233a507` passed
CI runs #1588 and #1590. This OVN-19 change is newer and awaits its own CI.

**Runtime verification:** rapid connect/disconnect before the main-looper
registration runs; permission revocation during that window; immediate
replacement with a second profile; confirm exactly one receiver and one
byte-count listener remain for the active session and none remain after stop.


### OVN-20 — Late management callbacks can dereference a retired service management instance

**Status: correction applied on audit branch; CI pending.**

OVN-19 retires `mManagement` during service teardown so queued receiver
registration cannot attach to an ended session. A source-wide call-site review
then identified two service callbacks that checked and used the volatile field
in separate reads, and one custom-control response path that dereferenced it
without a null check. A teardown between the check and use could therefore
produce a NullPointerException; a late custom-control message could also arrive
after the management instance had been retired.

The challenge-response and custom-control response paths now snapshot the
management reference once and send only when that snapshot is non-null.
Challenge-response encoding uses the standard UTF-8 charset constant and
ignores a null response defensively. This keeps late callbacks harmless after
session teardown.

**Runtime verification:** deliver a challenge response and custom-control
message concurrently with disconnect/replacement; verify no crash and no
command is written to a retired management socket.


### OVN-21 — Interrupting the Java runner does not guarantee the child process exits

**Status: correction applied on audit branch; CI pending.**

The forced-stop path previously interrupted the Java process-reader thread and
waited for it, but did not explicitly destroy the OpenVPN 2 child process.
`BufferedReader.readLine()` on the process stdout stream is not guaranteed to
unblock on Java thread interruption alone. This is especially relevant when the
management socket has not connected yet and the graceful `signal SIGINT`
command could not be delivered.

`forceStopOpenVpnProcess()` now snapshots both the exact Java thread and its
associated runner under `mProcessLock`, releases the lock, destroys the child
process when the runner is an OpenVPN 2 `OpenVPNThread`, interrupts the reader
thread, and joins that exact thread for at most one second. The process destroy
operation is deliberately outside the identity lock. The optional OpenVPN 3
runner remains on its own implementation path.

This supplements OVN-17: the lock is not held during waiting, and the underlying
child process is explicitly terminated so stdout closure can release the reader.

**Runtime verification:** stop during management-listener startup before native
connect; stop while stdout is idle; replace an active session; confirm process
PID disappearance, reader-thread termination, and no stale completion callback
tearing down the replacement session.


---

## وضعیت تجمیعی ممیزی و CI — 2026-12-12

**آخرین شاخه ممیزی:** `audit/openvpn-module-wiring`  
**آخرین commit بررسی‌شده:** `e670506e0e53d5edeaa5f935e14d1033a87bb95b`  
**وضعیت CI:** موفق — اجرای #1662، شناسه `49012842314`  
**اجرای قبلی:** #1652، شناسه `49011974230` نیز موفق است.

### شواهد CI روی آخرین commit

اجرای #1662 دقیقاً روی SHA بالا انجام شده و نتیجه workflow برابر `success` است. Job اصلی `build-pro` نیز موفق شده است. مراحل زیر با موفقیت خاتمه یافته‌اند:

- Unit tests
- Split-routing and SoftEther unit tests
- Compile app Android instrumentation tests
- Compile SoftEther Android instrumentation tests
- Assemble installable Pro Debug APK
- Build ARM64-compatible Pro Debug APK for Android 8+
- Assemble Pro Release APK
- Build signed ARM64-compatible Pro Release APK
- Upload Pro APK و artifactهای مربوط

مراحل انتشار Release و ساخت AAB در این workflow طبق تنظیمات فعلی Skip شده‌اند؛ این موارد شکست محسوب نمی‌شوند.

### اصلاحات اخیر که اکنون از CI عبور کرده‌اند

- **OVN-17:** انتظار برای خاتمه Thread دیگر در حالی که `mProcessLock` قفل است انجام نمی‌شود؛ Thread و Runner ابتدا snapshot می‌شوند و انتظار خارج از قفل صورت می‌گیرد.
- **OVN-18:** callback وضعیت Orbot در برابر Intent یا Extras تهی ایمن شده است.
- **OVN-19:** ثبت Receiver در Main Looper در برابر پایان نشست و لغو مجوز با قفل مشترک هماهنگ شده است؛ teardown همان Receiver را به‌صورت idempotent حذف می‌کند.
- **OVN-20:** callbackهای دیررس پاسخ Challenge و پیام Custom Control از یک snapshot از Management استفاده می‌کنند و پس از بازنشسته شدن آن، ارسال انجام نمی‌دهند.
- **OVN-21:** توقف اجباری OpenVPN 2 علاوه بر توقف Thread جاوا، پردازش فرزند را از طریق `stopProcess()` خاتمه می‌دهد. انتظار برای خروج پردازش/بسته‌شدن stdout پیش از interrupt کردن Reader انجام می‌شود؛ مسیر Runnerهای دیگر نیز انتظار محدود دارد. هیچ انتظار یا destroy پردازشی زیر `mProcessLock` انجام نمی‌شود.

**اصلاح توضیح OVN-21:** ترتیب نهایی پیاده‌سازی این است که برای OpenVPN 2 ابتدا `stopProcess()` اجرا می‌شود، سپس به Thread فرصت خروج طبیعی داده می‌شود و فقط در صورت زنده ماندن، interrupt و انتظار کوتاه دوم اعمال می‌شود. بنابراین توصیف قدیمی‌تر OVN-21 که از interrupt فوری Reader صحبت می‌کند، با کد نهایی جایگزین می‌شود.

### مواردی که CI نمی‌تواند تأیید کند

موارد زیر همچنان به بررسی سیاست محصول، منبع native یا اجرای واقعی روی دستگاه نیاز دارند و نباید به‌عنوان PASS اعلام شوند:

1. **PROTECTFD و طبقه‌بندی شکست محلی در Auto Mode:** نتیجه شکست `VpnService.protect()` باید از ردشدن سرور تفکیک شود؛ مسیر کامل native-to-controller و آزمون عدم ثبت server rejection / wedge هنوز نیازمند تکمیل است.
2. **سیاست اعتماد به گواهی و هویت سرور:** تصمیم امنیتی محصول لازم است؛ تغییر خودکار رفتار می‌تواند سازگاری با سرورهای فعلی را بشکند.
3. **Cleartext HTTP و Network Security Config:** باید دامنه‌ها و نیازهای واقعی منابع دریافت پروفایل، از جمله mirrorهای VPN Gate، پیش از محدودسازی بررسی شوند.
4. **منبع و زنجیره ساخت native:** باینری‌های OpenVPN در APK با نسخه pin شده و blobهای مخزن تطبیق داده شده‌اند؛ این تطبیق به‌تنهایی بازتولیدپذیری کامل build را ثابت نمی‌کند.
5. **PROTECTFD native و مدیریت descriptor:** رفتار کامل native بدون سورس و ابزار ساخت متناظر قابل اثبات نیست.
6. **IPv6، مسیرهای exclude و نشت ترافیک:** نیازمند تست روی دستگاه و شبکه واقعی است.
7. **OpenVPN 3:** پیاده‌سازی قابل استفاده در این درخت سورس موجود/فعال نیست؛ `VpnProfile.doUseOpenVPN3()` مقدار false می‌دهد. پشتیبانی OpenVPN 3 تأیید نشده است.
8. **Receiver و lifecycle:** تست‌های instrumentation در CI کامپایل شده‌اند، اما raceهای ثبت/حذف Receiver، قطع سریع، لغو مجوز و جایگزینی نشست هنوز باید روی Android واقعی اجرا شوند.

### نتیجه ممیزی

- **Static/source audit و اصلاحات Java انجام‌شده:** تکمیل‌شده در محدوده موارد ثبت‌شده.
- **CI/build/test خودکار روی آخرین commit:** PASS.
- **تأیید runtime روی دستگاه:** باز؛ انجام‌نشده در این ممیزی.
- **تأیید سیاست امنیتی، native provenance کامل و PROTECTFD end-to-end:** باز و نیازمند شواهد/تصمیم جداگانه.
- **آمادگی برای جایگزینی موتور فعال یا ادعای تأیید کامل OpenVPN:** تأیید نمی‌شود تا موارد باز بالا بسته و تست دستگاه ثبت شوند.

این ممیزی فقط روی شاخه `audit/openvpn-module-wiring` انجام شده است؛ هیچ merge به `main`، تغییری در شاخه `feature/softether-native-engine` یا جایگزینی موتور فعال انجام نشده است.


### OVN-22 — Forced stop can race with OpenVPN child-process publication

**Status: correction applied; CI for this follow-up pending.**

A final interleaving review of OVN-21 found a narrow but important startup race: `forceStopOpenVpnProcess()` can call `OpenVPNThread.stopProcess()` before `ProcessBuilder.start()` has returned and assigned `mProcess`. In that ordering, the earlier stop implementation sees a null process. If startup then publishes a child process, the reader may block on stdout and the child can outlive the service's bounded join. The process reference also needed cross-thread visibility.

The runner now publishes both the process reference and a stop-request flag as volatile state. `stopProcess()` sets the cancellation flag before reading the current process reference. Process publication goes through a single helper: after assigning the new process, it checks the flag and immediately destroys the child if a stop was already requested. This covers both interleavings: process published before stop (stop sees and destroys it), and stop requested before publication (publisher sees the flag and destroys it).

A regression unit test exercises the stop-before-publication ordering with a tracking Process double. It does not launch a real native OpenVPN process; process startup/shutdown behavior still requires device-level validation.


### OVN-23 — Snapshot management and receiver references in public service callbacks

**Status: correction applied; CI pending.**

A final concurrency pass found two check-then-use patterns in `OpenVPNService`:

- `stopVPN()` called `getManagement()` once for the null check and a second time for the invocation. Because teardown clears the volatile management reference, it could become null between those reads and throw `NullPointerException` on a late disconnect request.
- `userPause()` and the PAUSE/RESUME start-command branches similarly checked the receiver field and then dereferenced it in a separate read.

The service now snapshots `mManagement` and `mDeviceStateReceiver` once per operation. PAUSE/RESUME route through the same null-safe helper. A concurrent teardown may still mean that a request is not delivered to a retired session (which is correct), but it cannot fail because the field changed between the check and use.


### OVN-24 — Retire DeviceStateReceiver callbacks during session teardown

**Status: correction applied; CI pending.**

A further lifecycle review found that unregistering `DeviceStateReceiver` did not cancel its delayed 20-second network-disconnect runnable or queued screen-off/byte-count pause work. The receiver also remained installed as the management instance's `PausedStateCallback`. A callback already queued at teardown could therefore issue a late pause command and retain the old management/session objects after replacement.

The receiver now has an idempotent shutdown state. Shutdown cancels the delayed disconnect runnable, clears its traffic window, detaches itself from the management pause callback, and makes incoming broadcasts, network changes, user-pause calls, byte-count updates, and queued pause work no-ops. `unregisterDeviceStateReceiver()` retires the receiver before unregistering it and removing its byte-count listener.

This is a source-level lifecycle correction. Actual Android main-looper ordering and network/screen broadcast behavior still require device validation.


**OVN-24 follow-up:** The shutdown flag is also rechecked after acquiring the traffic-window lock in `updateByteCount()`. This closes the small interleaving where a callback passed its initial check, shutdown cleared the window, and the callback then repopulated it.


### OVN-25 — Do not acknowledge PROTECTFD when socket protection fails

**Status: correction applied; CI pending.**

The management `NEED-OK: PROTECTFD` handler previously called Android `VpnService.protect(fd)`, logged a warning if it returned false, but still sent the default `needok 'PROTECTFD' ok` response. That acknowledged success even though the socket might remain subject to the VPN route, risking a routing loop or broken tunnel transport.

The handler now propagates the actual protection result into the management acknowledgement: `ok` only when `protect()` succeeds, otherwise `cancel`. Missing ancillary descriptors and reflection/protection exceptions also fail closed and produce `cancel`. The descriptor is still closed in all non-null cases. The asynchronous `PROTECTFD:` event path now reports a missing descriptor explicitly. A pure unit test covers both acknowledgement mappings.


### OVN-26 — Explicitly stop the child process when the Android service is destroyed

**Status: correction applied; CI pending.**

The previous `onDestroy()` path sent a best-effort management SIGINT but did not invoke the bounded process-stop path. If destruction occurred while the OpenVPN 2 process was starting and the management client had not connected yet, the listener could be closed without delivering SIGINT and the child process could outlive the service.

The service now publishes its no-more-starts state while holding `mProcessLock`, snapshots management, stops management outside the lock, and then calls `forceStopOpenVpnProcess()` to destroy the exact OpenVPN 2 child and perform the bounded thread join. Process startup publication uses the same lock and checks the revocation/destruction flag: either startup publishes the runner before teardown snapshots it, or startup is rejected and its management listener is stopped. This closes the start-vs-destroy interleaving without waiting or socket I/O under `mProcessLock`.

Device process-lifecycle behavior remains subject to real Android validation; CI can validate compilation and unit tests but cannot prove the OS-level child-process behavior.


### OVN-27 — Enforce fail-closed teardown when PROTECTFD cannot be honored

**Status: correction applied; CI pending.**

OVN-25 corrects the Java management acknowledgement, but the pinned OpenVPN executable is distributed as native binaries and the matching native source/build chain is not present in this repository. Therefore the audit cannot prove that every native socket-setup path propagates a management `cancel` response and aborts before using an unprotected socket.

To avoid relying on that unverified native behavior, the Java layer now independently fails closed: a missing ancillary descriptor, `VpnService.protect(fd) == false`, or descriptor extraction/protection exception reports the failure to `OpenVPNService`. The service queues teardown on its command handler, verifies that the callback belongs to the current management instance (so a stale session cannot kill a replacement), sends a best-effort management stop, destroys/joins the exact OpenVPN 2 process, and ends that VPN session. The management acknowledgement remains `cancel` on failure.

This is a defensive Java-side stop path, not proof of native error propagation. CI can validate compilation/unit tests; device validation must confirm the process exits, no replacement session is affected, and no traffic escapes during the failure window.


### OVN-28 — Keep local PROTECTFD failures out of server-health scoring

**Status: correction applied; CI pending.**

The fail-closed stop from OVN-27 exposed a separate Auto Mode attribution issue: `TunnelStateWatcher` previously treated only OpenVPN authentication failure as a fast terminal attempt verdict. A process terminated because Android refused socket protection could therefore wait out the full attempt timeout and be recorded as a timeout/wedge against the server.

The service now publishes a dedicated `LOCAL_PROTECTFD_FAILED` state before stopping the process. `TunnelStateWatcher` routes that state to a separate local-failure callback; the adapter races it alongside tunnel-up, native-busy, and endpoint-failure signals. A new `LOCAL_ERROR` attempt outcome maps to `LOCAL_FAILURE` and records a neutral `LOCAL_RUNTIME_ERROR` history event. It does not set `sawEndpointRejection`, create a wedge, or condemn the selected server. The controller also skips the endpoint-specific slot wait for this already-terminated local failure.

A JVM classification test verifies that `LOCAL_ERROR` cannot map to `ENDPOINT_REJECTED`. This is still subject to the CI run and device validation of the full state-event ordering.


**OVN-27/28 follow-up:** The asynchronous `PROTECTFD:` event form has no NEED-OK response. Its missing-descriptor branch now invokes the same session-identity-checked fail-closed callback as the synchronous `NEED-OK: PROTECTFD` path, rather than only logging the error.


**OVN-28 UI-state follow-up:** The synthetic local-failure status uses the existing `state_disconnected` resource rather than resource ID zero, so the normal status UI always receives a valid localized state resource while the diagnostic message retains the precise local failure.


### OVN-29 — Close the management listener when the OpenVPN child exits early

**Status: correction applied; CI pending.**

A final startup-failure review found that `endVpnService()` cleared `mManagement` without stopping the captured management implementation. If the native OpenVPN child exited before connecting to the local management socket, `OpenVpnManagementThread.run()` could remain blocked in `LocalServerSocket.accept()`. The service then dropped its only reference, and `onDestroy()` could no longer close that listener.

Teardown now snapshots and clears the exact management instance together with the device-state receiver, then calls its idempotent `stopVPN(false)` outside the receiver lock. This closes the listener/accepted socket and cancels Orbot callbacks even when no native management client ever connected. Runtime exceptions are contained so receiver cleanup and the remaining service teardown still proceed.

This is a source-level lifecycle fix; CI validates build/tests, while actual early-start failure and thread termination remain part of device validation.


### OVN-30 — Process termination guarantee is platform-dependent

**Status: source contract reviewed; no cross-version guarantee claimed.**

The OpenVPN 2 runner calls Process.destroy() and the service then waits for the reader thread with bounded joins. This is materially stronger than interrupting the Java reader alone: the child process is explicitly targeted and its stdout is expected to close. However, the Android Process API documents that whether destroy() forcibly terminates the child is implementation-dependent. The stronger destroyForcibly() API was added only in API 26, while this application supports API 24.

**Disposition:** do not add an unconditional destroyForcibly() call or an unverified PID-kill workaround to the API-24 path. Such a change could introduce runtime incompatibility or kill a reused PID if implemented without process-identity protection. The current source-level stop request and bounded join are retained. Device validation must explicitly verify child-process disappearance on API 24, API 26+, and representative current Android/OEM builds, including an idle stdout and a child that does not cooperate with management SIGINT. If any supported platform leaves the child alive, implement and test a platform-specific escalation using a process-identity-safe mechanism.

### OVN-31 — DNS, IPv4/IPv6 routing and local-failure attribution review

**Status: source review complete for the inspected paths; device-level leak verification remains open.**

- OpenVPN management events populate DNS servers and search domains through the service's TUN configuration. The TUN builder applies DNS servers before installing routes. Invalid DNS addresses are logged and skipped rather than silently substituted.
- IPv4 and IPv6 route sets are maintained separately. IPv6 address and ROUTE6 events are parsed into the IPv6 route set; the builder installs both families. On API 33+, Android's excludeRoute() path is used; API 24–32 uses the bounded RoutePlanner subtraction path.
- The split-routing planner has unit coverage for IPv4 and IPv6 default-route subtraction, disjoint exclusions, and route-limit fail-safe behavior. On route expansion overflow or conversion failure, the pre-existing route sets are retained rather than installing a partially computed legacy plan.
- The profile defaults block unused address families. The optional allow-unset-family behavior explicitly calls allowFamily(AF_INET) and allowFamily(AF_INET6) only when the profile setting permits it. This is source evidence about configuration, not proof that no packets escape on every OEM/network combination.
- Auto Mode's LOCAL_ERROR path records a neutral LOCAL_RUNTIME_ERROR, does not set endpoint-rejection state, and skips the endpoint-specific native-slot wait. The classification test also asserts that LOCAL_ERROR maps to LOCAL_FAILURE, not ENDPOINT_REJECTED.

**Remaining device checks:** capture actual route tables and DNS behavior for IPv4-only, IPv6-only and dual-stack servers; test DNS queries to both IPv4 and IPv6 resolvers; test Wi-Fi-to-cellular handover; and use packet capture outside the tunnel to verify that excluded/unsupported address families behave as intended. No claim of leak-free operation is made from JVM tests or source inspection alone.

### CI verification update — run 1676

The Android CI workflow run 49068766882 completed with conclusion success on commit 177f80ec8e281a2cb3878feae19ae9cd700d91ad on audit/openvpn-module-wiring. Its build-pro job passed Unit tests, Split-routing and SoftEther unit tests, app and SoftEther instrumentation-test compilation, installable Debug APK assembly, ARM64-compatible Debug APK assembly, Pro Release APK assembly, ARM64-compatible signed Release APK assembly, and artifact uploads. A skipped AAB/release-publication step is not a failure.

This CI result supersedes the pending status written in the earlier OVN-25 through OVN-29 entries for this commit. It proves build/test-job success only; it does not replace Android device execution or end-to-end VPN traffic validation.


### OVN-32 — Make the missing TLS server-identity check visible in Auto Mode

**Finding and correction:** the profile parser already marks TLS profiles that have neither a server-role check (`remote-cert-tls server`) nor a server-name/fingerprint check. The manual DetailActivity path displayed a user-visible Toast, but Auto Mode only wrote the warning to Android logcat. That meant a user connecting through Auto Mode could miss a material trust warning.

The Auto Mode connector now writes the same security warning to its in-app Auto Mode log as well as Android logcat. This is intentionally warning-only: VPN Gate profiles commonly omit these directives, so changing it to a hard rejection would break compatibility and is not justified by the current product policy. No certificate validation, CA trust, or OpenVPN profile defaults were weakened by this change.

**Validation scope:** source inspection confirms both manual and Auto Mode paths surface the warning through their respective UI/log mechanisms. CI is required for the new commit; device/UI visibility should still be checked on a real handset.

### OVN-33 — Profile encryption could silently downgrade after a prior write failure

**Status: correction applied on the audit branch; CI verification pending.**

A state flag in ProfileManager.saveProfile() set encryptionBroken = true after an encrypted write failed. Every later save then forced preferEncryption = false and wrote a .vp plaintext profile, even though the user's preferencryption preference remained enabled. A separate fail-open path also existed when encryption was preferred but ProfileEncryption.initMasterCryptAlias() had failed: the old conditional selected plaintext whenever the master key was unavailable.

This contradicted SEC-F16's documented fail-closed policy and could expose stored VPN passwords, certificates and private keys on a later profile update after a transient Keystore failure.

**Change made (commits be882920cbace9df8d71637deec141dd97f1f4d9 and ecb75ba39c2edefc2259fbb39da2239cb61037e8):** removed the process-wide downgrade flag and added an explicit storage-policy guard. If encryption is enabled in preferences but the Keystore is unavailable, saving now throws instead of selecting plaintext. Plaintext storage remains possible only when the user explicitly disables the encryption preference. Added deterministic policy tests for all three combinations (explicit opt-out, available Keystore, and unavailable Keystore).

**Verification boundary:** these tests validate the storage decision, not Android Keystore behavior or encrypted-file crash consistency on a physical device. The save entry point now also invokes the guarded ProfileManager initialization path itself, because temporary profiles are saved directly before OpenVPNService performs its normal profile lookup; this prevents the fail-closed guard from mistaking an uninitialized Keystore for a failed one. A separate follow-up review must verify recovery from interrupted encrypted writes and ensure the previous .cp backup is retained until the new encrypted stream has been completely closed.

### OVN-34 — Encrypted profile replacement could discard the last known-good copy

**Status: correction and JVM regression coverage applied; CI verification pending.**

The previous save sequence renamed the existing encrypted profile to a backup, opened the replacement encrypted output, and deleted the backup immediately after opening the stream—before Java serialization and encrypted-stream close had completed. A write/close failure could therefore leave a partial ciphertext and lose the previous usable profile.

**Change made (commits 3089c8e5326c8a520961c8d1103913e8c4658db8, adbdbc3b8ebb58163453225672cdceca78458d78, 43c25258da7d4dd5b9ace2242d2a9b967fe6bd1f and 337d6622f94f0ddc1ca83d6f4ab0355875627f1f):** retain the old encrypted file until the replacement ObjectOutputStream closes successfully; recover a backup left by process death before starting a new write; restore the backup (or remove incomplete ciphertext when no old profile existed) after write/open failures. Post-commit cleanup and profile notifications are deliberately outside the rollback scope so a notification failure cannot delete a successfully written profile. Added JVM tests for backup restoration, partial-file removal and null-target safety. Recovery failures before a replacement begins do not run rollback against the still-committed current file.

**Verification boundary:** the tests cover filesystem rollback logic, not actual Android EncryptedFile/Keystore crash behavior. Device-level interruption testing remains required.

### OVN-35 — Startup loader did not fall back when the primary encrypted profile was corrupt

**Status: source correction applied; CI verification pending.**

The encrypted save path now retains the previous committed profile as `.cpold` until the new encrypted stream closes. However, the startup loader previously selected `.cp` whenever it existed and never attempted `.cpold` if deserialization or decryption of the primary file failed. A process death during replacement could therefore leave both files present but still make the valid backup unusable on the next launch.

**Change made (commits 21f27db717f500e9e25bb6638a5ae3d6c9e33682, 6ce50e3dd198487b31f7b437d7af00b394edae8e, 1103ed9683e842364a81b18ee5e9f1b1760946a9, 3891abc6e175b83a54ab9aa9b1af5a35709edddb, addec76acac42eabcc43fa19c48819a01cdfcccf and 3a1bd13f74f862b233f87bb900e9999e46ffb1d0):** the loader now attempts the primary encrypted file first and then the backup if primary loading fails. Legacy plaintext `.vp` is considered only when neither encrypted file exists; it is not used to bypass a corrupt encrypted record. The loaded profile is added to the in-memory profile map only after successful deserialization and validation. The fallback decision was extracted into deterministic helpers. JVM tests cover primary-corruption recovery, prohibition on plaintext fallback when encrypted files exist, legacy plaintext loading only when no encrypted candidate exists, keeping a valid current file, restoring a valid backup, and preserving both files when neither candidate validates. Before a subsequent save, the code now validates the current encrypted file before deleting a stale backup; if the current file is corrupt, it validates and restores the backup first. If neither validates, it preserves both files and fails closed.

**Verification boundary:** the first full CI compile exposed a Java checked-exception typing issue in the fallback helper (`Exception` could not be rethrown through the declared signature). This was corrected in commit `036e7dc28cfd2ca0e6a418c37a6c0e61ef70c598` by rethrowing the three declared checked exception types explicitly. A fresh CI run is pending. Android Keystore/device interruption testing remains open.

### OVN-36 — Explicit plaintext opt-out could leave an encrypted backup that shadows the new profile

**Status: correction applied; CI verification pending.**

When the user explicitly disabled profile encryption, a successful plaintext save removed the old `.cp` file but did not remove a stale `.cpold` backup. Since the loader prefers encrypted candidates over legacy `.vp`, that leftover backup could cause the next launch to load an older profile instead of the newly saved plaintext profile.

**Change made (commit 81c7205b1d977269971b26ba5e670bb1f3a917e7):** after a plaintext profile has been fully written and closed, the save path now also removes any obsolete `.cpold` backup. This cleanup is after successful serialization, so a failed plaintext write does not discard the encrypted recovery copy.

**Verification boundary:** source review confirms the cleanup ordering. CI and explicit opt-out migration testing remain pending.

### OVN-37 — Loader must honor an explicit plaintext-storage preference across crash recovery

**Status: correction and JVM regression test applied; CI verification pending.**

OVN-36 cleanup removes a stale encrypted backup after a successful plaintext save. There remains a narrow process-death window after the new `.vp` stream closes but before that cleanup runs. With the old encrypted-first loader order, a leftover `.cpold` could still shadow the newly committed plaintext profile.

**Change made (commits f566de330682a77251a01466052d90a9059b2897 and 0ee5a437fe7b13f34b982eba9b4e9e8b40002a55):** the loader now reads the plaintext profile first when the user has explicitly disabled encryption and a `.vp` file exists. If that file is absent or unreadable, encrypted candidates remain available as recovery sources. When encryption is enabled, the existing encrypted-first order remains, and plaintext is not used to bypass a present-but-invalid encrypted profile. Added a regression test for plaintext preference with a leftover encrypted backup.

**Verification boundary:** source and deterministic JVM policy coverage added; CI verification pending.

### OVN-38 — Transient Android Keystore initialization failure was permanent for the process

**Status: source correction applied; CI verification pending.**

`ProfileManager.checkInstance()` previously initialized the singleton and attempted `ProfileEncryption.initMasterCryptAlias()` only once. If Android Keystore initialization failed transiently during the first access (for example while device credential-protected storage was unavailable), later calls saw a non-null singleton and never retried. Encrypted profiles skipped during the initial load consequently remained absent even after the Keystore became available.

**Change made (commit 6bfac0bff41a4962726afa4377b05a33325b75c6):** subsequent `checkInstance()` calls retry MasterKey initialization while encryption remains unavailable. On the first successful retry, the manager loads only profile entries missing from the in-memory map and loads the temporary profile only if it is absent. This avoids resetting the profile map and discarding already-loaded in-memory state.

**Verification boundary:** source review confirms the retry and missing-entry reload path. CI is pending; a physical-device test that starts before first unlock and retries after unlock is still required.

### OVN-39 — Profile-list loading mutated the SharedPreferences-owned set

**Status: source correction applied; CI verification pending.**

`loadVPNList()` obtained the persisted `vpnlist` set from SharedPreferences and added the temporary-profile sentinel directly to that returned set. Android's SharedPreferences contract says callers must not mutate the returned set; doing so can cause inconsistent persisted state or implementation-dependent behavior.

**Change made (commit 9f5b8b5c75d6fc616d60be0a3bb7b802deb7cf0e):** the loader now copies the stored set into a new `HashSet` before adding the temporary-profile sentinel. The persisted preference value is left untouched.

### OVN-40 — Missing MasterKey could escape profile loading as an unchecked Kotlin null assertion

**Status: source correction applied; CI verification pending.**

The retry path in OVN-38 exposed a prerequisite: when initialization failed, `ProfileEncryption.getEncryptedVpInput()` and `getEncryptedVpOutput()` dereferenced nullable `mMasterKey` with Kotlin's `!!`. During initial profile loading, that could throw an unchecked null-pointer exception before the loader's declared `GeneralSecurityException` handling ran.

**Change made (commit 653bbe3224aeb1583be67ac285131882409598dc):** both encrypted stream factories now obtain the key through `requireMasterKey()`, which throws a declared `GeneralSecurityException` when no key is available. This lets profile loading fail in a controlled way and permits OVN-38's later retry path to run. It does not weaken the fail-closed save policy.

**Verification boundary:** source correction applied; CI and locked-device/unlock retry tests remain pending.

### OVN-41 — JVM regression tests accidentally invoked Android TextUtils

**Status: test correction applied; fresh CI verification pending.**

CI run 1728 compiled the application successfully but reported three failures in `ProfileManagerEncryptionPolicyTest`. Inspection of the uploaded JUnit XML established that the profile recovery logic itself returned profiles, but the assertions called `VpnProfile.getName()`, which invokes Android's `TextUtils.isEmpty()`. The local JVM test environment uses Android stubs and does not mock that method, so those assertions failed with “Method isEmpty in android.text.TextUtils not mocked.”

**Change made (commit 32e05493843d932a9d6ea97ba655ae39a27f0f50):** the three assertions now inspect the serialized model field `mName` directly. This keeps the test focused on recovery selection and avoids calling an Android framework API unrelated to the behavior under test.

**CI result for the previous HEAD:** 1,724 tests completed, 3 failed, 1 skipped; all three failures were this test-harness issue. The corrected test suite still needs a fresh run.

### OVN-42 — Profile persistence and credential-cache concurrency hardening

**Status: source corrections applied; CI verification pending.**

Further source review identified three concurrency/ownership concerns:

- Concurrent calls to static `ProfileManager.saveProfile()` could race on the same profile's version counter and the `.cp`/`.cpold` rename-write-rollback sequence. The method is now synchronized at the class level so save transactions cannot overlap.
- `refreshVPNList()` iterated a set returned directly by SharedPreferences. It now snapshots the set before iteration, matching the defensive-copy correction already applied to initial loading.
- `PasswordCache` used an unsynchronized process-wide singleton. Its getter, setter, and cache retrieval/reset methods are now synchronized, preventing data races while a credential is consumed and reset. The master-key reference is also `@Volatile` so successful Keystore initialization is visible across threads.

**Changes:** `8283c089ced8747cb7564d586eb83d6d12fae471`, `2cc10ef8f48ca212730792ae161e1be5fa24b786`, and `06196df5d7ff7a61dfa6d7cc6f2e4c7fbd3ec624`.

**Remaining boundary:** this serializes credential-cache access but does not change the cache's intentional single-profile scope. No evidence has yet established a need to retain simultaneous credentials for multiple profiles. Device-level stress testing and regression CI remain pending.

### OVN-43 — Imported OpenVPN configuration limits could be bypassed by multibyte text and oversized single lines

**Status: source and regression-test corrections applied; CI verification pending.**

The previous parser counted Java characters as bytes and used `BufferedReader.readLine()` before enforcing the 64 KiB line ceiling. Multibyte UTF-8 input could therefore exceed the advertised byte budgets, and a single extremely long line could be fully allocated before the limit was checked. Inline-block byte accounting had the same character-count issue.

**Changes:** `ConfigParser` now reads lines incrementally with a hard character ceiling, counts total and inline-block budgets using UTF-8 byte length, and counts inline lines toward the global line ceiling. Regression tests cover an overlong line, a multibyte total-config overflow, and a multibyte inline-block overflow. Commits: `b966180113d72195b1006ddda89663da4e1a0538` and `6a91446468b9be266f0d90ab07c26f42d47832f0`.

**Verification boundary:** CI must confirm both parser compilation and the new boundary tests. Device import testing with real-world .ovpn samples remains required.

**OVN-42 follow-up:** the same shared profile map was also exposed as a live `Collection`, iterated by `getProfileByName()`, and copied by `saveProfileList()` without a consistent monitor. `getProfiles()` now returns a synchronized snapshot, `getProfileByName()` and `saveProfileList()` synchronize on the manager, and callers cannot iterate a live `HashMap.values()` view while another operation mutates it. Commit: `83c94637ff69b1d2f7cf06b79d244856b326cd1a`.


### OVN-44 — Parser hardening follow-up: compiler failure, inline-line bypass, and exact newline-byte accounting

**Status: source and regression-test corrections applied; latest CI run pending.**

The first CI run on OVN-43's parser implementation (run 1777, commit `6072fe3`) exposed a Java syntax error: the newline and carriage-return character literals in `readBoundedLine()` contained doubled escape characters. The compiler stopped in `ConfigParser.java` before the unit-test task could run. This was a parser implementation error, not a test assertion failure.

The follow-up review also found two issues that would have remained even after compilation was fixed:

- Inline PEM blocks still used `BufferedReader.readLine()`, bypassing the bounded incremental reader. A very long line inside `<ca>`, `<cert>`, `<key>`, or another inline block could therefore still be fully allocated before a length check.
- The byte budget added one byte per line regardless of the actual line ending. This undercounted CRLF input by one byte per line and overcounted a final unterminated line by one byte.

**Corrections applied:**

- Corrected the Java character literals for LF and CR. Commit: `48e8437c4ba22c09ceca0a219649d60fedc1fd4d`.
- Routed inline-block reads through the same `readBoundedLine()` method, so the per-line ceiling applies inside and outside inline blocks. Commit: `29100ada9e45eca8ee835c71e4670c52bee578bf`.
- Added regression coverage for oversized inline lines and LF, CRLF, and CR line-ending handling; corrected the test literals to represent actual line endings. Commits: `162149e796231992e36abdbde11ceaad0ef827d5` and `60bd813d0fefb45646f1822c968dde769188413c`.
- The reader now records the actual terminator byte count (LF = 1, CR = 1, CRLF = 2, EOF without a terminator = 0). Both the total-config budget and inline-block budget use that exact count. Added boundary tests that would have passed under the previous CRLF undercount but must now be rejected. Commits: `75651b14245ab64cc46336bdc02cacf6402f125d` and `d1bd22194477632a0b9419def827bd41e5bb7831`.

**Verification boundary:** source inspection confirms that both the outer parser and inline-block parser now share the bounded reader and exact line-terminator accounting. The latest CI run must still pass before this correction is marked CI-verified. No physical-device import test has been performed.


### OVN-45 — Direct profile lookup bypassed the profile-map monitor

**Status: source correction applied; CI verification pending.**

A follow-up audit of every direct access to `ProfileManager.profiles` found that the collection-oriented methods (`getProfiles()`, `getProfileByName()`, `saveProfileList()`, `refreshVPNList()`, and the load/mutation paths) use the manager monitor, but the private static `get(String key)` helper read `instance.profiles` without acquiring it. Since `HashMap` is not safe for concurrent read/write access, the earlier synchronized snapshots did not close this lookup race.

**Change made (commit `730a8b180314f14bd841f2a016b8445dccb75f33`):** direct lookup now snapshots the manager reference and reads the map while synchronized on that same manager instance. The temporary-profile and last-connected-profile references are also `volatile` so writes made by connection/profile-loading threads are visible to readers. All direct map reads and writes are now guarded by the manager monitor.

**Verification boundary:** source-level access audit completed; CI is pending. This is synchronization hardening, not a change to profile identity, persistence format, or profile selection behavior.


### OVN-46 — Bounded parser still had quadratic argument construction

**Status: source correction and regression coverage applied; CI verification pending.**

Reviewing the newly enforced 64 Ki-character line ceiling exposed a separate CPU-amplification issue in `ConfigParser.parseline()`: each character was appended with immutable-string concatenation (`currentarg += out`). A valid long argument could therefore cause repeated copying and quadratic work even though the input line itself was bounded.

**Change made:** the per-argument accumulator is now a `StringBuilder`; completed arguments are converted to strings once and the builder is cleared for the next token. Commit: `b3f531d780a42ba776dc5c9f654e1893343d4a06`.

The parser regression suite now also covers:
- acceptance at the exact 64 Ki-character line boundary using a real option/argument (not a comment line);
- rejection above the global 20,000-line limit;
- rejection above the 10,000-line inline-block limit;
- oversized inline lines, LF/CRLF/CR delimiters, UTF-8 byte limits, and exact CRLF byte accounting.

Test commits: `fd62bdfed8655ec995bed057a913e3a6c9b59d3c` and `374f73243cc47f72569525d357fa3550cf351b1c`.

**Verification boundary:** source review confirms the parser no longer performs repeated immutable-string concatenation for token construction. The complete updated test suite still requires CI on the final branch HEAD.


### OVN-47 — Stream encrypted private-key detection instead of materializing key files

**Status: implementation and regression tests committed; CI pending.**

The credential lifecycle review found that `VpnProfile.requireTLSKeyPassword()` read an entire external private-key file into a growing immutable `String` using repeated concatenation. This had two problems: memory usage scaled with the entire key file (including files larger than the profile import limit), and repeated concatenation could cause quadratic copying. The manually managed `FileReader` was also closed only on the normal path.

**Change made:**
- External private-key files are now scanned through a bounded 4 KiB character buffer. The scanner retains only the short overlap required to detect either supported encrypted-key marker across buffer boundaries.
- Embedded key material is scanned through the same helper using a `StringReader`.
- External readers use try-with-resources, including early return and I/O failure paths.
- Marker semantics are unchanged: legacy PEM `Proc-Type: 4,ENCRYPTED` and PKCS#8 `BEGIN ENCRYPTED PRIVATE KEY` remain recognized; ordinary unencrypted private keys remain unclassified as encrypted.

Implementation commit: `61aed29c69cfb039810daa087dde5edb4fa34d49`.

Regression tests cover legacy PEM, a marker split across buffer boundaries, unencrypted PEM, and a multi-megabyte input. Test commit: `d3a59e50e669df03b1427cb416c1aac0223b4d02`.

**Verification boundary:** the change is source-reviewed; CI on the updated branch HEAD is required. No actual encrypted-key import/unlock test on an Android device has been performed.


### OVN-48 — Credential and management-log lifecycle review

**Status: source review completed for the inspected paths; follow-up lifecycle test remains open.**

The current credential-handling paths were traced through `VpnProfile`, `PasswordCache`, and `OpenVpnManagementThread`:

- The transient PKCS#12/private-key and user-authentication passwords are read from `PasswordCache` with reset enabled. The cache methods and singleton replacement are synchronized. The cache is intentionally single-profile scoped: requesting another profile replaces the previous cache instance.
- OpenVPN management `PASSWORD` events do not log their raw arguments. The parser's malformed-command catch also deliberately omits the raw line, because it can contain credential material.
- Both native-process output and management `LOG` messages pass through `sanitizeManagementCommandLog()`; the `MANAGEMENT: CMD` payload is replaced before it enters the application log buffer or minidump log. Existing `OpenVPNThreadStopProcessTest.managementCommandLogPayloadIsRedacted` covers password-command redaction and ordinary log preservation.
- The `Auth-Token:` management event is ignored because OpenVPN handles it internally; it is not copied into the app's password cache.
- Authentication failure handling reports the management-provided failure reason, not the submitted password.

**Residual lifecycle question:** the transient cache is cleared when a password is consumed, or replaced when a different profile UUID is requested. There is no explicit profile-scoped clear operation for the case where a cached password is never consumed (for example, cancellation before OpenVPN issues the corresponding `PASSWORD` request). A safe cleanup change must be tied to the exact session/profile identity so that teardown of an old session cannot erase credentials prepared for a replacement session of the same profile. This is recorded as a follow-up rather than applying an unsafe global clear.

**Verification boundary:** this is source review plus existing JVM redaction coverage. It does not establish that every OEM/native logging path is free of secrets; device logcat and minidump inspection remain required.


### OVN-49 — Bound OpenVPN management-socket input lines

**Status: implementation, boundary tests, and CI verification complete; Android socket-level validation remains open.**

The management reader accumulated socket chunks into `pendingInput` until a newline arrived, with no maximum line size. A malformed or peer-controlled unterminated management/log/info line could therefore grow the Java string without bound. Complete oversized lines were also passed directly to command parsing.

**Change made:**
- Added a 64 Ki-character maximum for each management protocol line.
- Both unterminated partial input and complete lines are checked before command parsing.
- An over-limit line is not logged (avoiding accidental disclosure of its contents); the affected management session is stopped fail-closed.
- Normal CRLF input is accepted by excluding the trailing CR from the measured line length.

Implementation commits: `ebd95941fbe3ec4e4788f314df26cfdacd0419c0` and `a700d04305dc08cf89f9150e1ce5bab8cd879a60`.

Regression tests cover the exact configured boundary, one character over the limit, and invalid negative lengths. Test commit: `4aeb41cfc164751f0113a9517116c309d465f04f`.

**Verification boundary:** CI run 1805 passed on commit 68ec15fa9172e748ce11dced8970dcac57db7b3d with the OVN-49 implementation and boundary predicate tests. The actual socket-level over-limit shutdown path still needs an Android instrumentation/device test.


### OVN-50 — Bound native OpenVPN process stdout lines

**Status: source correction and JVM regression tests committed; initial implementation CI passed, follow-up CRLF fix awaits CI.**

The native process stdout reader previously used BufferedReader.readLine(). Unlike the configuration parser and management socket reader, this path had no line-size ceiling. A native/peer-influenced LOG or INFO record could therefore cause an arbitrarily large Java string to be allocated before sanitization or logging.

**Change made:**
- Replaced the unbounded readLine() call with readBoundedLine() and a 64 Ki-character maximum.
- The helper reads incrementally and checks the ceiling before appending another character, so it does not first materialize an oversized line.
- LF, CRLF, CR, exact-boundary lines, and a final unterminated line are supported.
- An oversized line throws an IOException; the existing stdout I/O failure path cancels stdin delivery and requests process termination. The offending line is not logged.
- Added JVM regression tests for exact-limit input, LF/CRLF/CR, one-character-over input, and EOF without a final newline.

Implementation commit: 7edfa31b3cffd13b655c441cb9bdd9aa8d797490.
Test commit: 260675f04a7b291dc199cc55b37dea3858fd4c08.

**CI finding and correction:** CI run 1805 exposed a compile-time checked-exception omission in the embedded-key branch of OVN-47: the shared streaming scanner declares IOException, but the StringReader call was outside a catch. The embedded branch now catches that exception and preserves the existing fail-closed/non-password-required behavior. Correction commit: c5bdf4f6096a761cdcac0f2691922d2d41053683.

**Verification boundary:** CI run 1805 passed on commit 68ec15fa9172e748ce11dced8970dcac57db7b3d, including the bounded stdout reader and its JVM tests. The process-stop consequence of an oversized stdout line is covered by control-flow inspection, not yet by a real child-process/device test.


### OVN-51 — Split-CRLF management line boundary

**Status: correction and focused regression tests committed; CI verification pending on the latest branch head.**

A boundary condition remained in OVN-49: if a management line contained exactly the configured maximum number of characters and the trailing CR of a CRLF delimiter arrived in a separate socket read, the incomplete-input check counted that CR as content and stopped the session before the LF arrived.

**Correction:**
- Partial management input may temporarily contain exactly one extra character only when that character is a trailing CR.
- Once the next byte/character arrives, the normal complete-line check strips CR only when it is immediately followed by LF; any extra content remains rejected.
- The allowance is narrow: an additional non-CR character, or more than one character beyond the configured limit, is still rejected.
- Added focused JVM tests for exact-limit partial input, split CRLF, non-CR overflow, and overflow followed by CR.

Implementation commit: 8c2a1d892e1e6375aef5f252f8b1f6493563bf0d.
Test commits: 1fbe59ab98f6331a8c4e1c06f1c8a39c01d62bb0 and 1a0d2e1186835d249f2bc0d169947cf54d2a5c6e.

**Verification boundary:** the helper's boundary logic is JVM-tested. The complete management socket receive/stop lifecycle still needs an Android instrumentation test.

### OVN-50 verification update

CI run 1805, run ID 49087875800, completed successfully on commit 68ec15fa9172e748ce11dced8970dcac57db7b3d. The build-pro job completed all 35 steps successfully, including unit tests. This verifies that exact commit only; subsequent OVN-51 changes require their own CI run.


## Audit disposition (2026-12-13)

The source-level OpenVPN module wiring audit is complete for the reviewed code paths and the corrections recorded in OVN-30 through OVN-51. The branch is intentionally not merged into main.

**CI-verified baseline:** run 1805 (run ID 49087875800) passed all 35 build-pro steps on commit 68ec15fa9172e748ce11dced8970dcac57db7b3d. This run includes OVN-49 and OVN-50, but predates the OVN-51 split-CRLF boundary correction.

**Remaining validation is environment-dependent and cannot be honestly closed by source inspection alone:**
- Android instrumentation/device validation of management-socket over-limit shutdown and split-CRLF delivery.
- A real child-process test proving an oversized native stdout line terminates the child promptly on API 24 and current Android releases/OEM variants.
- Device logcat/minidump inspection for credential redaction.
- Cancellation-before-password-consumption testing for profile-scoped credential cache cleanup.
- Packet-capture and network-transition testing for IPv4/IPv6/DNS leak behavior, including Wi-Fi/cellular handoff.
- End-to-end Auto Mode/UI validation for the server-identity warning and local-error attribution.

These are explicitly classified as device/integration acceptance tests, not as uncompleted source audit items. No claim of device validation is made.


## Final verification addendum — 2026-12-13

This addendum supersedes all earlier statements in this report that describe CI for intermediate commits as pending or that identify run 1805 as the newest verification.

**Latest branch verification: PASS**
- Branch: `audit/openvpn-module-wiring`
- Verified HEAD: `dcf21ae702d1aeffa2eb7a441704a3531f065853`
- GitHub Actions run: [49091006939](https://github.com/morteza-taheri/VpnM/actions/runs/49091006939)
- The run's `head_sha` exactly matches the branch HEAD.
- The `build-pro` job completed successfully: **35/35 steps**, zero failed steps.
- This run includes the final OVN-51 split-CRLF boundary correction. Accordingly, the earlier OVN-51 "CI pending" status and the older run-1805-only baseline are superseded. OVN-49/50/51 source and JVM regression changes are included in the latest green build.

**CI disposition for the audit branch:** all committed changes through OVN-51 compile and pass the configured build/test workflow on the exact HEAD above. This does not mean that device-only acceptance tests have passed.

**Mitigation and residual-risk distinctions**
- OVN-13: the Java-side handling now fails the affected session closed when Android socket protection fails; local failure is not treated as a healthy server result. This is the runtime mitigation even though the shipped native binary's original PROTECTFD caller cannot be rebuilt from matching vendored C source in this repository. Reproducible native-source remediation remains a release-maintenance item, not a reason to claim the Java mitigation is absent.
- OVN-02, OVN-04/15, OVN-05/06/07/08, OVN-12, OVN-14, OVN-30/31 and OVN-48 retain policy, provenance, repository-maintenance, adjacent-module, or environment-dependent follow-ups documented in their individual findings. They must not be represented as fully resolved merely because CI is green.
- OVN-12 concerns the separate SSTP DoH resolver and is outside the OpenVPN module correction set. It remains explicitly tracked for the SSTP/networking audit rather than being silently changed as part of this OpenVPN branch.
- Device/instrumentation acceptance remains open for: actual child-process termination on API 24 and current Android/OEM versions; management socket over-limit and split-CRLF lifecycle; credential redaction in device logcat/minidumps; cancellation before cached-password consumption; IPv4/IPv6/DNS packet-capture and Wi-Fi/cellular handover; and Auto Mode warning/error UI behavior.

**Branch integration status**
- Comparing `main` with `audit/openvpn-module-wiring` reports the audit branch as diverged: 208 commits ahead and 2 commits behind at the time of this check.
- No merge, rebase, cherry-pick into `main`, or production-engine replacement was performed. The two newer `main` commits must be reviewed and reconciled before any integration decision.
- The audit branch remains isolated from `main` and `feature/softether-native-engine`.

**Final conclusion:** the source audit and configured CI verification are complete for the reviewed OpenVPN integration paths through OVN-51. Remaining items are explicitly bounded as device acceptance, security-policy decisions, provenance/reproducibility work, repository maintenance, or adjacent SSTP follow-up. No claim of physical-device VPN validation is made.


## CI and branch-state closure addendum — 2026-12-13

This addendum supersedes the previous branch-integration counts and records verification after the documentation-only audit update.

- Audit branch HEAD: `f0cb9f58c04eab82587bff50f904ac119773dfde`.
- The immediately preceding source/code HEAD is `dcf21ae702d1aeffa2eb7a441704a3531f065853`; the only change between that code HEAD and the current audit HEAD was this audit report.
- GitHub Actions run [49093228276](https://github.com/morteza-taheri/VpnM/actions/runs/49093228276), attempt 2, ran on the exact current branch HEAD and completed successfully: build-pro **35/35 steps**, no failed steps.
- Attempt 1 failed while Gradle was resolving the Foojay toolchains resolver plugin from external plugin repositories. The successful retry passed the workflow; the first attempt is not evidence of a source-code regression.
- Latest comparison against `main`: branch is diverged, **209 commits ahead and 2 behind**. The two commits on `main` remain to be reviewed before integration.
- No merge, rebase, cherry-pick, or production-engine replacement was performed. This branch remains isolated from `main` and `feature/softether-native-engine`.

**Final scope statement:** source review and configured CI are complete for the audited OpenVPN wiring and hardening changes through OVN-51. Physical-device/instrumentation acceptance, network packet-capture validation, native binary provenance/reproducibility, and explicitly listed policy/adjacent-module follow-ups remain outside what repository CI can prove. They are not silently marked as passed.


## Physical acceptance report addendum — 2026-12-13

The following results were supplied in the physical acceptance report for the release APK. They are recorded as tester-reported evidence; the repository audit process did not independently operate the device.

**Tested artifact**
- Branch/commit: `audit/openvpn-module-wiring @ 99c5786ace626ad8c4b6060e82a25e9872be4c6c`
- CI: run `49095204061`, build-pro 35/35 successful.
- Package: `vn.unlimit.vpngatepro`, versionCode 166 / versionName 2.4.32.
- Installed APK SHA-256: `3c0929925a3acbcdd5310de07d9d0c74f261d2ecca1c3da63575f21cb169631a`; tester reports exact match with the reference artifact.
- Device: Xiaomi Redmi Note 10 (2201117TG), Android 13 / API 33, arm64-v8a.

### Physical test disposition

| Test | Reported result | Evidence / limitation |
|---|---|---|
| Cold install, hash and launch | PASS | Installed base APK hash matched; no crash/ANR. |
| Manual OpenVPN UDP | PASS | TUN address `10.211.1.9/30`; stable tunnel counters and tunneled egress observed. |
| Manual OpenVPN TCP | FAIL | TCP socket reached ESTABLISHED to `219.100.37.122:443`, but no protocol output for 70+ seconds; `libovpnexec.so` reportedly remained with one thread and 0% CPU. Teardown via UI succeeded. Root cause is unknown. |
| Connect/disconnect/reconnect | PASS (3/3) | Auto Mode reported `TUNNEL_UP` for OpenVPN UDP on all three cycles. |
| Wi-Fi/mobile handover | PARTIAL — leak observed | Automatic reconnect succeeded, but during the gap after old TUN teardown and before replacement tunnel establishment, the carrier public IP `89.198.224.118` was observable. This is a confirmed reported traffic-exposure window, not a harmless reconnect delay. |
| DNS / IPv4 / IPv6 | PARTIAL | Tunnel DNS and IPv4 behavior were observed. No global IPv6 was available on the tested network, so IPv6 leak freedom is unproven. |
| Local profile parser | PARTIAL — local harness | Fourteen local harness assertions reportedly matched, including rejection of a 70 KB line and parser limits. The application has no local .ovpn import UI, so no in-app physical import test was completed. |
| Server identity warning | PASS — warning-only policy | SEC-F5 warning/toast appeared, then connection continued as currently designed. This is not a security gate. |
| Credential/log redaction | PASS — bounded device scan | PID-filtered scan reported zero password/private-key/auth-user-pass matches; server identifier only. Scope is limited to captured logs and tested session. |
| Management socket / native stdout over-limit lifecycle | BLOCKED / NOT TESTED | No local socket/child-process harness was run. Actual native process termination is not established. |
| Physical API 24 | BLOCKED / NOT TESTED | No API 24 device available. |
| 30-minute stability | PARTIAL | Healthy tunnel observed until USB disconnect; full uninterrupted observation not completed. |
| Crash / ANR / tombstone | PASS — observed window | None reported in captured interval. |

### Required follow-up — release blockers

1. **TCP connection hang (high priority):** reproduce on at least two known-good TCP OpenVPN endpoints and compare against the exact same profile on a reference OpenVPN client. Capture sanitized OpenVPN stdout, management events, child PID/thread state, socket state and timestamps. Determine whether the child is blocked before TLS, during TLS, or waiting for management/config input. Do not classify this as a server-only issue until controlled comparisons isolate it.
2. **Network handover traffic exposure (high priority):** specify the product's intended security policy. If no traffic may leave outside the tunnel, keep a fail-closed state during handover (for example, Android Always-on VPN lockdown or an explicitly validated equivalent), rather than relying on fast reconnect. Test both Wi-Fi→cellular and cellular→Wi-Fi with packet capture on the physical interface. Do not claim zero leakage based only on the new tunnel's egress IP after reconnect.
3. **Native stdout termination (high priority):** add a deterministic local child-process harness that emits a line exceeding 64 Ki characters, then assert process exit/termination within a bounded deadline, Java reader completion, management teardown and absence of a replacement-session teardown race. Run on API 24 and API 33+ where possible.
4. **Management socket overflow and split CRLF:** use a local Android instrumentation harness to feed exact-limit, one-over-limit, and split-CRLF frames through the real LocalSocket accept/read/stop lifecycle; assert session shutdown and descriptor cleanup.
5. **IPv6:** repeat on a network with a real global IPv6 route and use packet capture or an independent IPv6 egress endpoint. Test IPv4-only, IPv6-only and dual-stack profile cases.
6. **API 24:** run the install, UDP/TCP, reconnect, DNS/routes, handover and process-termination subset on a physical API 24 ARM64 device.
7. **Stability:** repeat at least 30 minutes without USB/debugger dependency, including idle periods and traffic load.

### Security and interpretation notes

- The observed public carrier IP during handover means the current automatic reconnect behavior does not provide continuous tunnel confinement. Whether this is a defect depends on the explicitly chosen kill-switch policy; absent such a policy, the observed behavior must be disclosed.
- The TCP result is a genuine acceptance failure, but current evidence does not identify whether the fault is profile-, endpoint-, transport-, TLS-, or process-side.
- The local ConfigParser harness establishes parser-boundary behavior only. It does not establish that an APK import UI exists, nor does it validate management socket or native stdout termination.
- A successful UDP tunnel does not validate TCP transport.
- No API 24 result and no global-IPv6 leak result are available.
- No source change, merge, rebase, cherry-pick, or production engine change was made as part of this physical test report.

**Acceptance status:** NOT APPROVED for final OpenVPN module acceptance. UDP and the basic lifecycle passed on one API 33 device, but TCP is failed, handover exposure was observed, and native process termination / management socket lifecycle / IPv6 / API 24 remain unverified.
