#!/usr/bin/env bash
set -Eeuo pipefail

# Read-only APK audit. It inspects the packaged OpenVPN 2 executable/JNI
# chain; it never modifies application sources or native payloads.
if [[ $# -ne 2 ]]; then
  echo "Usage: $0 <apk-path> <comma-separated-abis>" >&2
  exit 2
fi
APK="$1"
ABI_CSV="$2"
[[ -s "$APK" ]] || { echo "APK not found or empty: $APK" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "python3 is required for APK ZIP inspection" >&2; exit 1; }
command -v sha256sum >/dev/null 2>&1 || { echo "sha256sum is required" >&2; exit 1; }
READELF="${READELF:-$(command -v llvm-readelf || command -v readelf || true)}"
NM="${NM:-$(command -v llvm-nm || command -v nm || true)}"
[[ -n "$READELF" && -x "$READELF" ]] || { echo "llvm-readelf/readelf not found" >&2; exit 1; }
[[ -n "$NM" && -x "$NM" ]] || { echo "llvm-nm/nm not found" >&2; exit 1; }

IFS=',' read -r -a ABIS <<< "$ABI_CSV"
(("${#ABIS[@]}" > 0)) || { echo "No ABIs supplied" >&2; exit 2; }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }
pass() { echo "PASS: $*"; }

machine_for_abi() {
  case "$1" in
    arm64-v8a) echo "AArch64" ;;
    armeabi-v7a) echo "ARM" ;;
    x86) echo "Intel 80386" ;;
    x86_64) echo "Advanced Micro Devices X86-64" ;;
    *) fail "Unsupported ABI: $1" ;;
  esac
}

check_elf() {
  local file="$1" abi="$2" role="$3" expected actual header program dynamic symbols
  expected="$(machine_for_abi "$abi")"
  header="$("$READELF" -h "$file" 2>&1)" || fail "$role is not a readable ELF for $abi"
  grep -Eq 'Type:[[:space:]]+DYN' <<< "$header" || fail "$role is not ET_DYN for $abi"
  grep -Fq "$expected" <<< "$header" ||
    fail "$role machine does not match $abi (expected $expected)"
  pass "$role ELF class/machine/type: $abi"

  if [[ "$role" == "libovpnexec.so" || "$role" == "pie_openvpn asset" ]]; then
    program="$("$READELF" -l "$file" 2>&1)" || fail "Cannot read program headers: $role"
    grep -q 'INTERP' <<< "$program" || fail "$role has no PT_INTERP (expected Android PIE executable)"
    dynamic="$("$READELF" -d "$file" 2>&1)" || fail "Cannot read dynamic section: $role"
    grep -Fq 'Shared library: [libopenvpn.so]' <<< "$dynamic" ||
      fail "$role does not declare DT_NEEDED libopenvpn.so"
    pass "$role is PIE and depends on libopenvpn.so"
  fi
}

zip_list="$(python3 - "$APK" <<'PY'
import sys
import zipfile
try:
    with zipfile.ZipFile(sys.argv[1]) as apk:
        for name in apk.namelist():
            print(name)
except Exception as exc:
    print(f"Cannot list APK: {exc}", file=sys.stderr)
    sys.exit(1)
PY
)" || fail "Cannot list APK: $APK"

extract_apk_entry() {
  local entry="$1" output="$2"
  python3 - "$APK" "$entry" "$output" <<'PY'
import sys
import zipfile
apk_path, entry, output = sys.argv[1:]
try:
    with zipfile.ZipFile(apk_path) as archive:
        with archive.open(entry) as source, open(output, "wb") as target:
            while True:
                chunk = source.read(1024 * 1024)
                if not chunk:
                    break
                target.write(chunk)
except Exception as exc:
    print(f"Cannot extract {entry}: {exc}", file=sys.stderr)
    sys.exit(1)
PY
}
for abi in "${ABIS[@]}"; do
  machine_for_abi "$abi" >/dev/null
  for lib in libopenvpn.so libovpnexec.so libovpnutil.so; do
    entry="lib/$abi/$lib"
    grep -Fxq "$entry" <<< "$zip_list" || fail "Missing APK entry: $entry"
    extract_apk_entry "$entry" "$tmp/$abi-$lib" || fail "Cannot extract APK entry: $entry"
    [[ -s "$tmp/$abi-$lib" ]] || fail "Empty APK entry: $entry"
    check_elf "$tmp/$abi-$lib" "$abi" "$lib"
    baseline="vpnLib/src/main/jniLibs/$abi/$lib"
    [[ -s "$baseline" ]] || fail "Tracked production baseline is missing: $baseline"
    cmp -s "$baseline" "$tmp/$abi-$lib" ||
      fail "APK payload differs from the tracked production baseline: $entry"
    pass "$entry matches the tracked production binary byte-for-byte"
    printf '%s  %s\n' "$(sha256sum "$tmp/$abi-$lib" | awk '{print $1}')" "$entry"
  done

  assets_entry="assets/pie_openvpn.$abi"
  grep -Fxq "$assets_entry" <<< "$zip_list" || fail "Missing legacy executable asset: $assets_entry"
  extract_apk_entry "$assets_entry" "$tmp/$abi-pie_openvpn" || fail "Cannot extract APK asset: $assets_entry"
  [[ -s "$tmp/$abi-pie_openvpn" ]] || fail "Empty APK asset: $assets_entry"
  check_elf "$tmp/$abi-pie_openvpn" "$abi" "pie_openvpn asset"
  baseline_asset="vpnLib/src/main/assets/pie_openvpn.$abi"
  [[ -s "$baseline_asset" ]] || fail "Tracked legacy executable asset is missing: $baseline_asset"
  cmp -s "$baseline_asset" "$tmp/$abi-pie_openvpn" ||
    fail "APK legacy executable asset differs from the tracked baseline: $assets_entry"
  pass "$assets_entry matches the tracked production asset byte-for-byte"
  printf '%s  %s\n' "$(sha256sum "$tmp/$abi-pie_openvpn" | awk '{print $1}')" "$assets_entry"

  # The JNI bridge must export the exact symbols declared by NativeUtils.
  symbols="$("$NM" -D --defined-only "$tmp/$abi-libovpnutil.so" 2>&1)" ||
    fail "Cannot inspect libovpnutil exports for $abi"
  for symbol in \
    Java_de_blinkt_openvpn_core_NativeUtils_getJNIAPI \
    Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN2GitVersion \
    Java_de_blinkt_openvpn_core_NativeUtils_getOpenVPN3GitVersion; do
    grep -Fq "$symbol" <<< "$symbols" || fail "Missing JNI export $symbol in $abi/libovpnutil.so"
  done
  pass "NativeUtils JNI exports present: $abi"

done

# Ensure the source-level loader agrees with the packaged JNI library name.
NATIVE_UTILS="vpnLib/src/main/java/de/blinkt/openvpn/core/NativeUtils.java"
[[ -f "$NATIVE_UTILS" ]] || fail "Cannot find $NATIVE_UTILS (run from repository root)"
grep -Fq 'System.loadLibrary("ovpnutil")' "$NATIVE_UTILS" ||
  fail "NativeUtils no longer loads the packaged ovpnutil library"
pass "NativeUtils loader matches libovpnutil.so"

# Guard the source-level selection contract that the APK checks above rely on.
VPN_LAUNCH="vpnLib/src/main/java/de/blinkt/openvpn/core/VPNLaunchHelper.java"
OPENVPN_SERVICE="vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java"
APP_GRADLE="app/build.gradle"
grep -Fq 'Build.VERSION.SDK_INT >= Build.VERSION_CODES.P' "$VPN_LAUNCH" ||
  fail "VPNLaunchHelper no longer uses the Android P+ nativeLibraryDir path"
grep -Fq 'new File(context.getApplicationInfo().nativeLibraryDir, "libovpnexec.so")' "$VPN_LAUNCH" ||
  fail "VPNLaunchHelper no longer selects libovpnexec.so from nativeLibraryDir"
grep -Fq 'MINIPIEVPN + "." + abi' "$VPN_LAUNCH" ||
  fail "VPNLaunchHelper no longer selects the ABI-specific legacy executable asset"
grep -Fq 'VPNLaunchHelper.buildOpenvpnArgv(this)' "$OPENVPN_SERVICE" ||
  fail "OpenVPNService no longer obtains its OpenVPN 2 argv from VPNLaunchHelper"
grep -Fq 'new OpenVPNThread(this, argv, nativeLibraryDirectory, tmpDir)' "$OPENVPN_SERVICE" ||
  fail "OpenVPNService no longer launches the audited OpenVPN 2 process runner"
grep -Fq 'useLegacyPackaging = true' "$APP_GRADLE" ||
  fail "APK native-library packaging no longer uses the expected extraction-compatible mode"
pass "OpenVPN 2 source-to-APK launch and extraction contract"

echo "APK: $APK"
echo "ABIs audited: $ABI_CSV"
echo "PASS: OpenVPN 2 APK native packaging and JNI linkage checks completed."
