# SoftEther real-server integration probe

This probe is intentionally separate from the production VpnM engine and is built only by the isolated `feature/softether-native-engine` POC.

## What it verifies

The Android instrumentation test uses the pinned official Cedar/Mayaqua runtime and the VpnM account-CFG mapper to:

1. install DNS and outbound-socket callback gates before native initialization;
2. create a password-authenticated SoftEther account CFG using the official Cedar password hash;
3. resolve the configured server hostname through the injected DNS callback;
4. open a real TCP connection to a reachable SoftEther VPN Server;
5. complete the SoftEther session/authentication and wait for the Android VLAN adapter to obtain IPv4 configuration from the hub;
6. stop the session, join native workers, release Cedar/Mayaqua, and only then close callback gates.

The required success markers are `REAL_SERVER_AUTH_DHCP_PASS` and `REAL_SERVER_SESSION_TEARDOWN_PASS`.

## Explicit limits

- This is a protocol/session integration test, not final VPN acceptance.
- The isolated probe Service acknowledges the socket callback; it does not call `VpnService.protect()` or bind a socket to a selected Android `Network`.
- No Android TUN descriptor is established. The test does not prove user-traffic routing, leak prevention, DNS routing for tunneled apps, or throughput.
- The real-server test sets `checkServerCert=true`. For a private test CA, pass its DER certificate through the `ca_der_base64` instrumentation argument; the test installs that trust anchor before connecting. Separate negative TLS probes verify rejection of an untrusted chain and, when a CA is supplied, a hostname mismatch. Never disable certificate verification to make a test server connect.
- Use a disposable test hub and account. Never use a personal or production credential.

## Server requirements

Use a reachable SoftEther VPN Server with:

- a TCP listener reachable from the Android device;
- an existing virtual hub matching `-Hub`;
- a dedicated password-authenticated test user in that hub;
- IPv4 enabled and a working DHCP service for the hub (for example, SecureNAT DHCP or an explicitly configured external DHCP service).

The `-HostName` value is the hostname placed in the SoftEther account. The test's injected DNS callback maps that name directly to `-ServerIPv4`; an external DNS record is not required. The physical underlay must be validated and must be able to reach that numeric IPv4 address and port. The IPv4 address must be reachable from the Android device on the selected TCP listener port. Supply the matching CA DER as `ca_der_base64` to the instrumentation runner when using a private CA; the hostname in the certificate must match `-HostName`.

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
  -CaCertificateDerPath .\certs\vpnm-test-ca.der
```

Provide the test server CA certificate in DER format with `-CaCertificateDerPath`; the script passes it to instrumentation as `ca_der_base64` so TLS certificate and hostname verification remain enabled. The script prompts for the disposable account password without echoing it. It transfers the password over the ADB standard-input stream into the debuggable consumer app's private files directory, never as an `am instrument -e` argument, then deletes the hand-off file after the test (including failure cleanup). The test reads and deletes the file before native initialization. The script installs both APKs, runs only the real-server instrumentation test, and saves instrumentation output plus Logcat to `softether-real-server-api29-results.txt`.

Use `-Api 24` for the API 24 build. The device must meet the selected package's minimum API and use `arm64-v8a`.

A PASS from this probe is evidence of real server authentication and IPv4 session configuration only. TUN integration, actual Android socket protection/network binding, full bidirectional user traffic, reconnect behavior, and long-duration stability remain separate acceptance gates.
