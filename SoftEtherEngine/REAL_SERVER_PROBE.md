# SoftEther real-server integration probe

This probe is intentionally separate from the production VpnM engine and is built only by the isolated `feature/softether-native-engine` POC.

## What it verifies

The Android instrumentation test uses the pinned official Cedar/Mayaqua runtime and the VpnM account-CFG mapper to:

1. install DNS and outbound-socket callback gates before native initialization;
2. create a SoftEther account CFG using either official Cedar password hashing or the official anonymous-auth CFG path;
3. resolve the configured server hostname through the injected DNS callback;
4. open a real TCP connection to a reachable SoftEther VPN Server;
5. complete the SoftEther session/authentication and wait for the Android VLAN adapter to obtain IPv4 configuration from the hub;
6. stop the session, join native workers, release Cedar/Mayaqua, and only then close callback gates.

The required success markers are `REAL_SERVER_AUTH_DHCP_PASS` and `REAL_SERVER_SESSION_TEARDOWN_PASS`.

## Explicit limits

- This is a protocol/session integration test, not final VPN acceptance.
- The isolated probe Service acknowledges the socket callback; it does not call `VpnService.protect()` or bind a socket to a selected Android `Network`.
- No Android TUN descriptor is established. The test does not prove user-traffic routing, leak prevention, DNS routing for tunneled apps, or throughput.
- The real-server test always sets `checkServerCert=true` and supports two mutually exclusive trust sources: `custom-ca` (default), which injects a supplied DER CA; and `platform`, which deliberately supplies no custom CA and relies only on the effective Android default trust anchors harvested from `TrustManagerFactory`. The platform mode must use a server certificate chain trusted by the Android app's effective trust configuration and a hostname that matches the certificate SAN. Separate negative TLS probes verify rejection of an untrusted chain and, when a CA is supplied, a hostname mismatch. Never disable certificate verification to make a test server connect.
- Use a disposable test hub and account. Never use a personal or production credential.

## Server requirements

Use a reachable SoftEther VPN Server with:

- a TCP listener reachable from the Android device;
- an existing virtual hub matching `-Hub`;
- an account permitted by the hub policy: a disposable password-authenticated test user for password mode, or an anonymous-enabled hub/user policy for anonymous mode;
- IPv4 enabled and a working DHCP service for the hub (for example, SecureNAT DHCP or an explicitly configured external DHCP service).

The `-HostName` value is the hostname placed in the SoftEther account and is also retained as TLS SNI and certificate identity. The test's injected DNS callback maps that name directly to `-ServerIPv4`; an external DNS record is not required. The physical underlay must be validated and must be able to reach that numeric IPv4 address and port. The IPv4 address must be reachable from the Android device on the selected TCP listener port. For `custom-ca`, supply the matching CA DER with `-CaCertificateDerPath`; the certificate SAN must match `-HostName`. For `platform`, omit `-CaCertificateDerPath` entirely. Supplying a custom CA in platform mode is rejected so it cannot hide a missing Android trust anchor.

## Run on a physical Android device

Download the API 24 or API 29 artifacts from the successful **SoftEther official JNI library build-inclusion POC** workflow run. Extract the consumer APK and its Android-test APK into an `API24` or `API29` directory under the bundle root. Accepted filenames are:

- `softether-consumer-api29.apk` and `softether-consumer-api29-androidTest.apk`, or
- `consumer-debug.apk` and `consumer-debug-androidTest.apk`.

Connect and authorize one ARM64 Android device. Run from the repository root:

```powershell
.\SoftEtherEngine\tools\run_real_server_probe.ps1 `
  -Api 29 `
  -HostName vpnm-probe.example.test `
  -ServerIPv4 192.0.2.10 `
  -Port 5555 `
  -Hub VPNMTEST `
  -Username vpnm-probe `
  -TlsTrustSource custom-ca `
  -CaCertificateDerPath .\certs\vpnm-test-ca.der
```

For a server whose certificate chain is trusted by Android's effective default trust manager, run the same probe without a custom CA:

```powershell
.\SoftEtherEngine\tools\run_real_server_probe.ps1 `
  -Api 29 `
  -HostName vpnm-public.example.com `
  -ServerIPv4 203.0.113.10 `
  -Port 5555 `
  -Hub VPNMTEST `
  -Username vpnm-probe `
  -TlsTrustSource platform
```

The script passes the selected trust source to instrumentation. In `custom-ca` mode it passes `ca_der_base64`; in `platform` mode it refuses any custom CA and sends no CA argument. Both modes keep certificate-chain and hostname validation enabled. The script prompts for the disposable account password without echoing it. It transfers the password over the ADB standard-input stream into the debuggable consumer app's private files directory, never as an `am instrument -e` argument, then deletes the hand-off file after the test (including failure cleanup). The test reads and deletes the file before native initialization. The script installs both APKs, runs only the real-server instrumentation test, and saves instrumentation output plus Logcat to `softether-real-server-api29-results.txt`.

Use `-Api 24` for the API 24 build. The device must meet the selected package's minimum API and use `arm64-v8a`.

A PASS from this probe is evidence of real server authentication and IPv4 session configuration only. TUN integration, actual Android socket protection/network binding, full bidirectional user traffic, reconnect behavior, and long-duration stability remain separate acceptance gates.

## Negative TLS acceptance probe

The same PowerShell runner can execute both certificate-rejection tests against a SoftEther server using a private CA that is not present in the Android platform trust store. The server certificate SAN must intentionally **not** match `-HostName`. Use a single-certificate listener (or configure its SNI behavior so the same private-CA certificate is returned for the deliberately wrong SNI); otherwise an SNI-based virtual host could return a different chain and make the hostname-mismatch case ambiguous:

```powershell
.\SoftEtherEngine\tools\run_real_server_probe.ps1 `
  -Probe negative-tls `
  -Api 29 `
  -HostName wrong-name.example.net `
  -ServerIPv4 198.51.100.10 `
  -Port 5555 `
  -Hub VPNMTEST `
  -Username vpnm-probe `
  -TlsTrustSource custom-ca `
  -CaCertificateDerPath .\certs\vpnm-private-ca.der
```

The runner invokes the complete `SoftEtherInvalidCertificateTest` class and requires both rejection and teardown markers:
- no custom CA installed: untrusted-chain error `85`;
- private CA installed: trusted chain with hostname mismatch error `149`;
- native session teardown completed in both cases.

Use a disposable test account. The private CA must not already be in Android's effective platform trust store; otherwise the first negative test is not a valid untrusted-chain test. The sample IPv4 address is documentation-only and must be replaced with the actual reachable server address.



## Input-contract clarification from the instrumentation source review — 2026-12-21

The real-server test's instrumentation arguments are not interchangeable:

| Argument | Required meaning |
|---|---|
| `host` | DNS hostname stored in the SoftEther account CFG; also TLS SNI and certificate hostname identity |
| `dns_ipv4` | Numeric IPv4 literal injected by the test DNS callback as the actual connection destination |
| `port` | Reachable TCP listener port on that server |
| `hub` | Exact virtual hub name |
| `username` | Account username; VPN Gate's anonymous profile uses `vpn` |
| `auth_method` | `password` (default) or `anonymous` |\n| `password_file` | Required only for password mode; exactly `vpnm-real-server-password.tmp`, transferred through ADB stdin into app-private storage, not an instrumentation argument |
| `tls_trust_source` | `custom-ca` or `platform`; certificate and hostname verification stay enabled |
| `ca_der_base64` | Required only for `custom-ca`; forbidden in `platform` mode |

Do not put the numeric IP into `host` merely because the server is reached by IP. The hostname must match the server certificate SAN; the callback maps that hostname to `dns_ipv4`. Conversely, do not put a DNS name into `dns_ipv4`.

A previous instrumentation result reporting **Missing instrumentation argument: host** is a preflight/configuration failure. The test throws while reading required arguments, before native initialization, TCP connection, TLS, authentication, or DHCP. It therefore says nothing about whether the selected server is reachable or whether its credentials are correct.

Use the checked-in `SoftEtherEngine/tools/run_real_server_probe.ps1` runner rather than manually assembling `am instrument -e` arguments. It validates the selected API/ABI, installs the matching APK pair, supplies the required arguments, and checks the authentication/DHCP and teardown markers. In password mode it prompts for a disposable password without echoing it and transfers it through ADB stdin; in anonymous mode it does not request or stage a password. Review its uninstall behavior before running; it removes only the selected API probe package and its instrumentation package.

For the existing three local server instances, test one at a time only after confirming each is running and reachable from the phone over its configured TCP listener. For each instance, use its own exact hostname/TLS identity, numeric reachable IPv4, port, hub, disposable user, and matching CA trust input. A different server is useful only if its configuration is independently known; randomly switching public servers will not repair a missing or malformed instrumentation argument.

This real-server probe is separate from the local TUN RXQ test. The RXQ test uses only a local UDP receiver and the Android TUN descriptor; no VPN server, hub, account, or server credential is read by it.


## Anonymous authentication mode for VPN Gate public relays

The real-server probe now supports both `-AuthMethod password` (the backward-compatible default) and `-AuthMethod anonymous`. In anonymous mode it calls the existing official-CFG-backed `SeNative.buildAnonymousAccountCfg`, requires the supplied username, sets `AuthType=0`, verifies that both password fields remain `0`, and does not prompt for, stage, or pass a password file. TLS certificate and hostname verification remain enabled in both modes. The negative-TLS runner remains password-authenticated until its separate test fixture is generalized.

Example for the user-supplied VPN Gate relay (endpoint details are supplied by the operator and must be rechecked immediately before execution):

```powershell
.\SoftEtherEngine\tools\run_real_server_probe.ps1 `
  -Probe real-server `
  -Api 29 `
  -HostName public-vpn-227.opengw.net `
  -ServerIPv4 219.100.37.185 `
  -Port 443 `
  -Hub VPNGATE `
  -Username vpn `
  -AuthMethod anonymous `
  -TlsTrustSource platform
```

The supplied DDNS name is only a candidate TLS identity. Before interpreting the result as an authentication test, confirm that the server certificate SAN contains the chosen `-HostName` and that its chain is trusted by the Android app's effective platform trust configuration. The alternative reported machine hostname `public-vpn-12-09.vpngate.v4.open.ad.jp` may be used as `-HostName` only if that exact name matches the certificate SAN. The numeric `-ServerIPv4` remains the injected TCP destination and must not replace the TLS hostname. If platform trust or hostname verification fails, preserve the failure as a TLS rejection; do not switch off `CheckServerCert`, accept all certificates, or silently add an unverified certificate.

This public relay is not under VpnM's administrative control. Its advertised TCP reachability and the operator's existing desktop-client session do not prove that the Android device can reach it from its current underlay, that its public certificate is platform-trusted, or that its anonymous hub policy will issue DHCP to this client. The probe also remains a session/DHCP test only, not a production TUN or socket-protection acceptance test.


### Clarification: VPN Gate profile's displayed password field

The operator reports that the desktop connection profile displays both username `vpn` and password `vpn` while its selected authentication type is still `Anonymous Authentication`. Preserve that observation in test notes, but do not reinterpret the authentication type as password-based. The official SoftEther VPN Client manual states that Anonymous Authentication requires the username and no other authentication information; the password field is required for Standard Password Authentication / RADIUS / NT Domain instead. Accordingly, the anonymous CFG path (`AuthType=0`) sends no password credential. The literal `vpn` in a UI/export password field is not used by this anonymous-auth probe. If an observed server response demonstrates that this relay actually requires password authentication, that must be tested as a separate `AuthType=1` case, not silently mixed into Anonymous Authentication.
