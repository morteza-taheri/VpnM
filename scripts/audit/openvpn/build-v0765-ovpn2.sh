#!/usr/bin/env bash
set -Eeuo pipefail

# Isolated OpenVPN 2 reconstruction only. Never writes to vpnLib/src/main/jniLibs.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
UPSTREAM="$ROOT/third_party/openvpn-upstream-v0.7.65"
EXPECTED_UPSTREAM="ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d"
EXPECTED_NDK="30.0.14904198-beta1"
EXPECTED_CMAKE="3.31.6"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
JOBS="${JOBS:-2}"
OUT="$ROOT/build/audits/openvpn-v0.7.65"
CPP="$UPSTREAM/main/src/main/cpp"

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "Required command not found: $1"; }

[[ -n "$NDK" && -d "$NDK" ]] || die "Set ANDROID_NDK_HOME or ANDROID_NDK_ROOT to the NDK directory."
[[ -d "$CPP" ]] || die "Upstream source missing. Clone with: git submodule update --init --recursive third_party/openvpn-upstream-v0.7.65"

need git
need cmake
need ninja
need java
need sha256sum
need uname
need python3

actual_upstream="$(git -C "$UPSTREAM" rev-parse HEAD)"
[[ "$actual_upstream" == "$EXPECTED_UPSTREAM" ]] || die "Upstream checkout is $actual_upstream, expected $EXPECTED_UPSTREAM."

# Pin compiler date macros to the immutable upstream commit timestamp. This prevents
# OpenSSL's embedded "built on" string from changing with the CI runner's calendar date.
SOURCE_DATE_EPOCH="$(git -C "$UPSTREAM" show -s --format=%ct HEAD)"
export SOURCE_DATE_EPOCH

check_submodule() {
    local path="$1" expected="$2" actual
    [[ -d "$UPSTREAM/$path" ]] || die "Missing nested submodule: $path (initialize recursively)."
    actual="$(git -C "$UPSTREAM/$path" rev-parse HEAD)"
    [[ "$actual" == "$expected" ]] || die "$path is $actual, expected $expected."
}
check_submodule "main/src/main/cpp/openvpn" "566ebc9f23259f5d55a8cc763c761073090f0595"
check_submodule "main/src/main/cpp/openvpn3" "c4f61851e119dbe4cd57521a7ff4b0e5805fa65e"
check_submodule "main/src/main/cpp/openssl" "19a1b558a09892381199b2d1484fe1c0ba6d76cf"
check_submodule "main/src/main/cpp/mbedtls" "b1c8e41ae3b36a9a88e0cbee10ed38a577b54726"
check_submodule "main/src/main/cpp/asio" "8806a6803cde7054c3049d3666d3ec36786568c5"
check_submodule "main/src/main/cpp/lz4" "5ff839680134437dbf4678f3d0c7b371d84f4964"
check_submodule "main/src/main/cpp/fmt" "1be298e1bd68957e4cd352e1f676f00e07dcfb57"

ndk_version="$(sed -n 's/^Pkg.Revision = //p' "$NDK/source.properties" | head -n 1)"
[[ "$ndk_version" == "$EXPECTED_NDK" ]] || die "NDK is $ndk_version, expected $EXPECTED_NDK."
cmake_version="$(cmake --version | sed -n '1s/^cmake version //p')"
[[ "$cmake_version" == "$EXPECTED_CMAKE" ]] || die "CMake is $cmake_version, expected $EXPECTED_CMAKE."
ninja_version="$(ninja --version)"
[[ -n "$ninja_version" ]] || die "Could not determine the Ninja version."

HOST_TAG="linux-x86_64"
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
READELF="$TOOLBIN/llvm-readelf"
NM="$TOOLBIN/llvm-nm"
CLANG="$TOOLBIN/clang"
STRIP="$TOOLBIN/llvm-strip"
[[ -x "$READELF" && -x "$NM" && -x "$CLANG" && -x "$STRIP" ]] || die "Expected Linux x86_64 LLVM tools not found under $TOOLBIN."

mkdir -p "$OUT"
{
    echo "VpnM baseline: 319c667e6101c0808b013646e32ccd8c42c03c6f"
    echo "Upstream: $actual_upstream"
    echo "SOURCE_DATE_EPOCH: $SOURCE_DATE_EPOCH"
    echo "SOURCE_DATE_UTC: $(LC_ALL=C date -u -d "@$SOURCE_DATE_EPOCH" '+%Y-%m-%dT%H:%M:%SZ')"
    echo "NDK: $ndk_version"
    echo "CMake: $cmake_version"
    echo "Ninja: $ninja_version"
    echo "JDK:"
    java -version 2>&1
    echo "Clang:"
    "$CLANG" --version
    echo "Host:"
    uname -a
    echo "Nested submodules:"
    git -C "$UPSTREAM" submodule status --recursive
} > "$OUT/toolchain-and-source.txt"

for ABI in arm64-v8a armeabi-v7a x86 x86_64; do
    BUILD="$OUT/build/$ABI"
    rm -rf "$BUILD" "$OUT/artifacts/$ABI"
    # Upstream CMake uses this path marker to omit OpenVPN3/SWIG and speed-test targets.
    # This is intentional: VpnM's baseline packages the OpenVPN2 process footprint only.
    LIB_OUT="$BUILD/build/intermediates/cmake/skeleton/audit/obj/$ABI"
    BIN_OUT="$BUILD/bin/$ABI"
    ARCH_OUT="$BUILD/lib/$ABI"
    mkdir -p "$LIB_OUT" "$BIN_OUT" "$ARCH_OUT" "$OUT/artifacts/$ABI"

    cmake -S "$CPP" -B "$BUILD" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_NDK="$NDK" \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM=android-24 \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_CXX_STANDARD=23 \
        -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
        -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$LIB_OUT" \
        -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$BIN_OUT" \
        -DCMAKE_ARCHIVE_OUTPUT_DIRECTORY="$ARCH_OUT" \
        -DOPENVPN2MBED=OFF \
        -DOPENVPN3OSSL=ON \
        > "$BUILD/configure.log" 2>&1

    cmake --build "$BUILD" --parallel "$JOBS" --target openvpn libovpnexec.so ovpnutil \
        > "$BUILD/build.log" 2>&1

    [[ -s "$BUILD/compile_commands.json" ]] || die "compile_commands.json missing for $ABI"
    cp "$BUILD/compile_commands.json" "$OUT/artifacts/$ABI/compile_commands.json"
    ninja -C "$BUILD" -t commands openvpn > "$OUT/artifacts/$ABI/openvpn-ninja-commands.txt"

    for file in libopenvpn.so libovpnutil.so; do
        [[ -s "$LIB_OUT/$file" ]] || die "Expected output missing: $ABI/$file"
        cp "$LIB_OUT/$file" "$OUT/artifacts/$ABI/$file"
    done
    for file in libovpnexec.so "pie_openvpn.$ABI"; do
        [[ -s "$BIN_OUT/$file" ]] || die "Expected executable missing: $ABI/$file"
        cp "$BIN_OUT/$file" "$OUT/artifacts/$ABI/$file"
    done
    # The upstream CMake post-build rule writes this generated asset under the source tree.
    rm -rf "$UPSTREAM/main/build/ovpnassets"

    {
        echo "ABI=$ABI"
        echo "CMakeCache:"
        grep -E '^(CMAKE_|ANDROID_)' "$BUILD/CMakeCache.txt" || true
        for file in "$OUT/artifacts/$ABI/"*; do
            echo
            echo "===== $(basename "$file") ====="
            sha256sum "$file"
            "$READELF" -h -S -l -d -n "$file" 2>&1 || true
            "$READELF" -p .comment "$file" 2>&1 || true
            "$NM" -D --defined-only "$file" 2>&1 || true
        done
    } > "$BUILD/elf-and-hash-report.txt"
    cp "$BUILD/elf-and-hash-report.txt" "$OUT/artifacts/$ABI/elf-and-hash-report.txt"

    BASELINE_DIR="$ROOT/vpnLib/src/main/jniLibs/$ABI"
    BASELINE_REPORT="$OUT/baseline/$ABI/elf-and-hash-report.txt"
    mkdir -p "$(dirname "$BASELINE_REPORT")"
    {
        echo "VpnM baseline commit: 319c667e6101c0808b013646e32ccd8c42c03c6f"
        echo "ABI=$ABI"
        for file in libopenvpn.so libovpnexec.so libovpnutil.so; do
            [[ -s "$BASELINE_DIR/$file" ]] || die "Baseline binary missing: $ABI/$file"
            echo
            echo "===== $file ====="
            sha256sum "$BASELINE_DIR/$file"
            "$READELF" -h -S -l -d -n "$BASELINE_DIR/$file" 2>&1 || true
            "$READELF" -p .comment "$BASELINE_DIR/$file" 2>&1 || true
            "$NM" -D --defined-only "$BASELINE_DIR/$file" 2>&1 || true
        done
    } > "$BASELINE_REPORT"

    {
        echo "ABI=$ABI"
        for file in libopenvpn.so libovpnexec.so libovpnutil.so; do
            if cmp -s "$BASELINE_DIR/$file" "$OUT/artifacts/$ABI/$file"; then
                echo "$file: BYTE_IDENTICAL"
            else
                echo "$file: DIFFERENT (metadata/symbol comparison required)"
            fi
        done
    } > "$OUT/artifacts/$ABI/baseline-comparison.txt"

    # Keep original unstripped outputs above as immutable evidence. Create separate
    # packaging candidates and inspect them independently; never write to jniLibs.
    STRIPPED_DIR="$OUT/stripped/$ABI"
    mkdir -p "$STRIPPED_DIR"
    for file in libopenvpn.so libovpnexec.so libovpnutil.so "pie_openvpn.$ABI"; do
        cp "$OUT/artifacts/$ABI/$file" "$STRIPPED_DIR/$file"
        "$STRIP" --strip-unneeded "$STRIPPED_DIR/$file"
    done
    {
        echo "ABI=$ABI"
        echo "llvm-strip: $("$STRIP" --version | head -n 1)"
        for file in "$STRIPPED_DIR/"*; do
            echo
            echo "===== $(basename "$file") ====="
            stat -c 'SIZE_BYTES=%s' "$file"
            sha256sum "$file"
            "$READELF" -h -S -l -d -n "$file" 2>&1 || true
            "$NM" -D --defined-only "$file" 2>&1 || true
        done
    } > "$STRIPPED_DIR/elf-and-hash-report.txt"

    {
        echo "ABI=$ABI"
        TMP_COMPARE="$(mktemp -d)"
        trap 'rm -rf "$TMP_COMPARE"' EXIT
        for file in libopenvpn.so libovpnexec.so libovpnutil.so; do
            baseline="$BASELINE_DIR/$file"
            candidate="$STRIPPED_DIR/$file"
            echo
            echo "===== $file ====="
            echo "baseline_size=$(stat -c %s "$baseline")"
            echo "stripped_size=$(stat -c %s "$candidate")"

            # Compare exported symbol identity, not addresses: addresses legitimately
            # move when linker layout/build flags differ.
            "$NM" -D --defined-only "$baseline" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$TMP_COMPARE/base.symbols"
            "$NM" -D --defined-only "$candidate" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$TMP_COMPARE/candidate.symbols"
            if diff -u "$TMP_COMPARE/base.symbols" "$TMP_COMPARE/candidate.symbols" > "$TMP_COMPARE/symbols.diff"; then
                echo "DYNAMIC_SYMBOL_IDENTITY=PASS"
            else
                echo "DYNAMIC_SYMBOL_IDENTITY=FAIL"
                cat "$TMP_COMPARE/symbols.diff"
            fi

            # Compare ABI identity and runtime dependency contract.
            {
                "$READELF" -h "$baseline" | grep -E 'Class:|Data:|Type:|Machine:'
                "$READELF" -d "$baseline" | grep -E '\(NEEDED\)|\(SONAME\)' | sed -E 's/^[[:space:]]*//'
            } > "$TMP_COMPARE/base.elf"
            {
                "$READELF" -h "$candidate" | grep -E 'Class:|Data:|Type:|Machine:'
                "$READELF" -d "$candidate" | grep -E '\(NEEDED\)|\(SONAME\)' | sed -E 's/^[[:space:]]*//'
            } > "$TMP_COMPARE/candidate.elf"
            if diff -u "$TMP_COMPARE/base.elf" "$TMP_COMPARE/candidate.elf" > "$TMP_COMPARE/elf.diff"; then
                echo "ELF_ABI_AND_DEPENDENCIES=PASS"
            else
                echo "ELF_ABI_AND_DEPENDENCIES=FAIL"
                cat "$TMP_COMPARE/elf.diff"
            fi

            if cmp -s "$baseline" "$candidate"; then
                echo "BYTE_IDENTITY=PASS"
            else
                echo "BYTE_IDENTITY=NO (expected for rebuilt candidate)"
            fi
        done
        rm -rf "$TMP_COMPARE"
        trap - EXIT
    } > "$STRIPPED_DIR/baseline-comparison.txt"

done

# Controlled size-only experiment: MinSizeRel (-Os) for all four ABIs.
# Each ABI has an isolated build/output tree. These are evidence-only candidates;
# they are never copied into application JNI directories.
for PROBE_ABI in arm64-v8a armeabi-v7a x86 x86_64; do
    PROBE_BUILD="$OUT/size-probe-build/$PROBE_ABI"
    PROBE_LIB_OUT="$PROBE_BUILD/build/intermediates/cmake/skeleton/audit-minsize/obj/$PROBE_ABI"
    PROBE_BIN_OUT="$PROBE_BUILD/bin/$PROBE_ABI"
    PROBE_ARCH_OUT="$PROBE_BUILD/lib/$PROBE_ABI"
    PROBE_OUT="$OUT/size-probe/$PROBE_ABI"
    rm -rf "$PROBE_BUILD" "$PROBE_OUT"
    mkdir -p "$PROBE_LIB_OUT" "$PROBE_BIN_OUT" "$PROBE_ARCH_OUT" "$PROBE_OUT"

    # Normalize DW_AT_comp_dir so the absolute CMake build-tree path is not
    # embedded in DWARF. Without this, the primary and independent build
    # directories differ in path length, changing .debug_str and the inline
    # DW_FORM_string comp_dir of assembly compile units in .debug_info.
    cmake -S "$CPP" -B "$PROBE_BUILD" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_NDK="$NDK" \
        -DANDROID_ABI="$PROBE_ABI" \
        -DANDROID_PLATFORM=android-24 \
        -DCMAKE_BUILD_TYPE=MinSizeRel \
        -DCMAKE_CXX_STANDARD=23 \
        -DCMAKE_C_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_CXX_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_ASM_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
        -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$PROBE_LIB_OUT" \
        -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$PROBE_BIN_OUT" \
        -DCMAKE_ARCHIVE_OUTPUT_DIRECTORY="$PROBE_ARCH_OUT" \
        -DOPENVPN2MBED=OFF \
        -DOPENVPN3OSSL=ON \
        > "$PROBE_BUILD/configure.log" 2>&1

    cmake --build "$PROBE_BUILD" --parallel "$JOBS" --target openvpn \
        > "$PROBE_BUILD/build.log" 2>&1

    [[ -s "$PROBE_LIB_OUT/libopenvpn.so" ]] || die "MinSizeRel output missing for $PROBE_ABI."
    cp "$PROBE_LIB_OUT/libopenvpn.so" "$PROBE_OUT/libopenvpn-minsizerel.so"
    cp "$PROBE_BUILD/compile_commands.json" "$PROBE_OUT/compile_commands.json"
    ninja -C "$PROBE_BUILD" -t commands openvpn > "$PROBE_OUT/openvpn-ninja-commands.txt"
    cp "$PROBE_LIB_OUT/libopenvpn.so" "$PROBE_OUT/libopenvpn-minsizerel-stripped.so"
    "$STRIP" --strip-unneeded "$PROBE_OUT/libopenvpn-minsizerel-stripped.so"

    # Remove source-tree generated assets before the second configure/build so the
    # independent tree cannot reuse generated inputs from the primary build.
    rm -rf "$UPSTREAM/main/build/ovpnassets"

    # Independent clean rebuild in a distinct CMake build/output tree. This is
    # deliberately a second configure+compile, not an incremental rebuild.
    REPRO_BUILD="$OUT/size-probe-repro-build/$PROBE_ABI"
    REPRO_LIB_OUT="$REPRO_BUILD/build/intermediates/cmake/skeleton/audit-minsize-repro/obj/$PROBE_ABI"
    REPRO_BIN_OUT="$REPRO_BUILD/bin/$PROBE_ABI"
    REPRO_ARCH_OUT="$REPRO_BUILD/lib/$PROBE_ABI"
    REPRO_OUT="$OUT/size-probe-repro/$PROBE_ABI"
    rm -rf "$REPRO_BUILD" "$REPRO_OUT"
    mkdir -p "$REPRO_LIB_OUT" "$REPRO_BIN_OUT" "$REPRO_ARCH_OUT" "$REPRO_OUT"

    cmake -S "$CPP" -B "$REPRO_BUILD" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_NDK="$NDK" \
        -DANDROID_ABI="$PROBE_ABI" \
        -DANDROID_PLATFORM=android-24 \
        -DCMAKE_BUILD_TYPE=MinSizeRel \
        -DCMAKE_CXX_STANDARD=23 \
        -DCMAKE_C_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_CXX_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_ASM_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
        -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
        -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$REPRO_LIB_OUT" \
        -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$REPRO_BIN_OUT" \
        -DCMAKE_ARCHIVE_OUTPUT_DIRECTORY="$REPRO_ARCH_OUT" \
        -DOPENVPN2MBED=OFF \
        -DOPENVPN3OSSL=ON \
        > "$REPRO_BUILD/configure.log" 2>&1
    cmake --build "$REPRO_BUILD" --parallel "$JOBS" --target openvpn \
        > "$REPRO_BUILD/build.log" 2>&1
    [[ -s "$REPRO_LIB_OUT/libopenvpn.so" ]] || die "Independent MinSizeRel output missing for $PROBE_ABI."
    cp "$REPRO_LIB_OUT/libopenvpn.so" "$REPRO_OUT/libopenvpn-minsizerel-repro.so"
    cp "$REPRO_LIB_OUT/libopenvpn.so" "$REPRO_OUT/libopenvpn-minsizerel-repro-stripped.so"
    "$STRIP" --strip-unneeded "$REPRO_OUT/libopenvpn-minsizerel-repro-stripped.so"
    # Preserve both candidates before asserting identity so a mismatch remains diagnosable.
    cp "$PROBE_OUT/libopenvpn-minsizerel.so" "$REPRO_OUT/libopenvpn-minsizerel-primary.so"
    cp "$PROBE_OUT/libopenvpn-minsizerel-stripped.so" "$REPRO_OUT/libopenvpn-minsizerel-primary-stripped.so"
    sha_primary_unstripped="$(sha256sum "$PROBE_OUT/libopenvpn-minsizerel.so" | awk '{print $1}')"
    sha_repro_unstripped="$(sha256sum "$REPRO_OUT/libopenvpn-minsizerel-repro.so" | awk '{print $1}')"
    sha_primary_stripped="$(sha256sum "$PROBE_OUT/libopenvpn-minsizerel-stripped.so" | awk '{print $1}')"
    sha_repro_stripped="$(sha256sum "$REPRO_OUT/libopenvpn-minsizerel-repro-stripped.so" | awk '{print $1}')"
    {
        echo "ABI=$PROBE_ABI"
        echo "Primary_unstripped_sha256=$sha_primary_unstripped"
        echo "Independent_unstripped_sha256=$sha_repro_unstripped"
        echo "Primary_stripped_sha256=$sha_primary_stripped"
        echo "Independent_stripped_sha256=$sha_repro_stripped"
        echo "Primary_unstripped_size=$(stat -c %s "$PROBE_OUT/libopenvpn-minsizerel.so")"
        echo "Independent_unstripped_size=$(stat -c %s "$REPRO_OUT/libopenvpn-minsizerel-repro.so")"
        echo "Primary_stripped_size=$(stat -c %s "$PROBE_OUT/libopenvpn-minsizerel-stripped.so")"
        echo "Independent_stripped_size=$(stat -c %s "$REPRO_OUT/libopenvpn-minsizerel-repro-stripped.so")"
        echo "First_unstripped_byte_differences:"
        cmp -l "$PROBE_OUT/libopenvpn-minsizerel.so" "$REPRO_OUT/libopenvpn-minsizerel-repro.so" | head -n 40 || true
        echo "First_stripped_byte_differences:"
        cmp -l "$PROBE_OUT/libopenvpn-minsizerel-stripped.so" "$REPRO_OUT/libopenvpn-minsizerel-repro-stripped.so" | head -n 40 || true
        echo "Primary_build_id:"
        "$READELF" -n "$PROBE_OUT/libopenvpn-minsizerel.so" | grep -A1 "Build ID" || true
        echo "Independent_build_id:"
        "$READELF" -n "$REPRO_OUT/libopenvpn-minsizerel-repro.so" | grep -A1 "Build ID" || true
    } > "$REPRO_OUT/reproducibility-diagnostic.txt"
    [[ "$sha_primary_unstripped" == "$sha_repro_unstripped" ]] || die "Independent unstripped MinSizeRel build is not reproducible for $PROBE_ABI; see reproducibility-diagnostic.txt."
    [[ "$sha_primary_stripped" == "$sha_repro_stripped" ]] || die "Independent stripped MinSizeRel build is not reproducible for $PROBE_ABI; see reproducibility-diagnostic.txt."
    {
        echo "ABI=$PROBE_ABI"
        echo "SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH"
        echo "Primary_unstripped_sha256=$sha_primary_unstripped"
        echo "Independent_unstripped_sha256=$sha_repro_unstripped"
        echo "Unstripped_byte_identity=PASS"
        echo "Primary_stripped_sha256=$sha_primary_stripped"
        echo "Independent_stripped_sha256=$sha_repro_stripped"
        echo "Stripped_byte_identity=PASS"
        echo "Unstripped_bytes=$(stat -c %s "$PROBE_OUT/libopenvpn-minsizerel.so")"
        echo "Stripped_bytes=$(stat -c %s "$PROBE_OUT/libopenvpn-minsizerel-stripped.so")"
    } > "$REPRO_OUT/reproducibility-report.txt"
    rm -rf "$UPSTREAM/main/build/ovpnassets"

    RELEASE="$OUT/stripped/$PROBE_ABI/libopenvpn.so"
    CANDIDATE="$PROBE_OUT/libopenvpn-minsizerel-stripped.so"
    [[ -s "$RELEASE" ]] || die "Stripped Release reference missing for $PROBE_ABI."

    read -r compile_total compile_effective_os compile_effective_o0_lzo compile_unexpected < <(python3 - "$PROBE_OUT/compile_commands.json" "$PROBE_ABI" <<'PY'
import json, re, shlex, sys
abi = sys.argv[2]
with open(sys.argv[1], encoding="utf-8") as f:
    entries = json.load(f)
counts = {"-Os": 0, "-O0": 0}
unexpected = []
for entry in entries:
    command = entry.get("command") or shlex.join(entry["arguments"])
    tokens = shlex.split(command)
    levels = [token for token in tokens if re.fullmatch(r"-O(?:0|1|2|3|s|z|fast)", token)]
    effective = levels[-1] if levels else "MISSING"
    source = entry.get("file", "")
    if effective in counts:
        counts[effective] += 1
    if effective == "-O0" and abi == "armeabi-v7a" and "/lzo/src/" in source:
        continue  # Explicit upstream lzo.cmake exception for 32-bit ARM.
    if effective != "-Os":
        unexpected.append((source, effective, levels))
print(len(entries), counts["-Os"], counts["-O0"], len(unexpected))
if unexpected:
    for item in unexpected[:20]:
        print("UNEXPECTED:", item, file=sys.stderr)
    sys.exit(2)
PY
)
    compile_os_ninja="$(grep -c -- '-Os' "$PROBE_OUT/openvpn-ninja-commands.txt" || true)"
    compile_o3_ninja="$(grep -c -- '-O3' "$PROBE_OUT/openvpn-ninja-commands.txt" || true)"
    [[ "$compile_total" -gt 0 ]] || die "Empty compile database for $PROBE_ABI."
    if [[ "$PROBE_ABI" == "armeabi-v7a" ]]; then
        [[ "$compile_effective_o0_lzo" -gt 0 ]] || die "Expected upstream LZO -O0 exception missing for $PROBE_ABI."
    else
        [[ "$compile_effective_o0_lzo" -eq 0 ]] || die "Unexpected effective -O0 entries for $PROBE_ABI."
    fi
    [[ "$compile_effective_os" -gt 0 && "$compile_unexpected" -eq 0 ]] || die "Unexpected effective optimization flags for $PROBE_ABI."
    [[ "$compile_o3_ninja" -eq 0 ]] || die "Unexpected -O3 compile commands in MinSizeRel for $PROBE_ABI."

    TMP_COMPARE="$(mktemp -d)"
    "$NM" -D --defined-only "$RELEASE" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$TMP_COMPARE/release.symbols"
    "$NM" -D --defined-only "$CANDIDATE" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$TMP_COMPARE/minsize.symbols"
    if diff -u "$TMP_COMPARE/release.symbols" "$TMP_COMPARE/minsize.symbols" > "$TMP_COMPARE/symbols.diff"; then
        symbol_status="IDENTICAL"
    else
        symbol_status="DIFFERENT"
    fi

    {
        "$READELF" -h "$RELEASE" | grep -E 'Class:|Data:|Type:|Machine:'
        "$READELF" -d "$RELEASE" | grep -E '\(NEEDED\)|\(SONAME\)' | sed -E 's/^[[:space:]]*//'
    } > "$TMP_COMPARE/release.elf"
    {
        "$READELF" -h "$CANDIDATE" | grep -E 'Class:|Data:|Type:|Machine:'
        "$READELF" -d "$CANDIDATE" | grep -E '\(NEEDED\)|\(SONAME\)' | sed -E 's/^[[:space:]]*//'
    } > "$TMP_COMPARE/minsize.elf"
    if diff -u "$TMP_COMPARE/release.elf" "$TMP_COMPARE/minsize.elf" > "$TMP_COMPARE/elf.diff"; then
        elf_status="IDENTICAL"
    else
        elf_status="DIFFERENT"
    fi

    {
        echo "Experiment=MinSizeRel"
        echo "Expected_optimization=Clang -Os"
        echo "ABI=$PROBE_ABI"
        echo "Compile_database_entries=$compile_total"
        echo "Compile_database_entries_effective_Os=$compile_effective_os/$compile_total"
        echo "Compile_database_entries_effective_O0_LZO_exception=$compile_effective_o0_lzo"
        echo "Compile_database_entries_unexpected_effective_optimization=$compile_unexpected"
        echo "Ninja_commands_containing_Os=$compile_os_ninja"
        echo "Ninja_commands_containing_O3=$compile_o3_ninja"
        echo "Release_unstripped_bytes=$(stat -c %s "$OUT/artifacts/$PROBE_ABI/libopenvpn.so")"
        echo "MinSizeRel_unstripped_bytes=$(stat -c %s "$PROBE_OUT/libopenvpn-minsizerel.so")"
        echo "Release_stripped_bytes=$(stat -c %s "$RELEASE")"
        echo "MinSizeRel_stripped_bytes=$(stat -c %s "$CANDIDATE")"
        echo "Release_sha256=$(sha256sum "$RELEASE" | awk '{print $1}')"
        echo "MinSizeRel_sha256=$(sha256sum "$CANDIDATE" | awk '{print $1}')"
        echo "Dynamic_symbols=$symbol_status"
        echo "ELF_header_and_dependencies=$elf_status"
        echo
        echo "===== MinSizeRel ELF details ====="
        "$READELF" -h -S -l -d -n "$CANDIDATE"
        if [[ "$symbol_status" == "DIFFERENT" ]]; then
            echo
            echo "===== Dynamic symbol differences ====="
            cat "$TMP_COMPARE/symbols.diff"
        fi
        if [[ "$elf_status" == "DIFFERENT" ]]; then
            echo
            echo "===== ELF identity/dependency differences ====="
            cat "$TMP_COMPARE/elf.diff"
        fi
    } > "$PROBE_OUT/size-probe-report.txt" 2>&1
    rm -rf "$TMP_COMPARE"
done

# Fail closed if any ABI's MinSizeRel evidence is missing. This also prevents
# a successful CI status from masking a partially executed probe matrix.
{
    echo "MinSizeRel ABI matrix"
    for ABI in arm64-v8a armeabi-v7a x86 x86_64; do
        REPORT="$OUT/size-probe/$ABI/size-probe-report.txt"
        [[ -s "$REPORT" ]] || die "MinSizeRel report missing for $ABI."
        grep -q "^Compile_database_entries_effective_Os=.*" "$REPORT" || die "Missing effective -Os verification for $ABI."
        grep -q "^Compile_database_entries_unexpected_effective_optimization=0$" "$REPORT" || die "Unexpected effective optimization flag for $ABI."
        grep -q "^Dynamic_symbols=IDENTICAL$" "$REPORT" || die "Dynamic symbol identity failed for $ABI."
        grep -q "^ELF_header_and_dependencies=IDENTICAL$" "$REPORT" || die "ELF identity/dependency check failed for $ABI."
        if [[ "$ABI" == "armeabi-v7a" ]]; then
            grep -q "^Compile_database_entries_effective_O0_LZO_exception=[1-9][0-9]*$" "$REPORT" || die "Expected documented upstream LZO -O0 exception missing for $ABI."
        else
            grep -q "^Compile_database_entries_effective_O0_LZO_exception=0$" "$REPORT" || die "Unexpected LZO -O0 exception for $ABI."
        fi
        echo "$ABI: PASS"
    done
} > "$OUT/size-probe/matrix-summary.txt"

echo "PASS: isolated OpenVPN 2 Release and MinSizeRel outputs created for four ABIs under $OUT"
echo "No production jniLibs directory was modified."
