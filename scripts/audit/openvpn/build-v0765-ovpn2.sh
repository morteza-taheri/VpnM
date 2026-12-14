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

actual_upstream="$(git -C "$UPSTREAM" rev-parse HEAD)"
[[ "$actual_upstream" == "$EXPECTED_UPSTREAM" ]] || die "Upstream checkout is $actual_upstream, expected $EXPECTED_UPSTREAM."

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

# Controlled size-only experiment: arm64-v8a MinSizeRel (-Os).
# This is evidence only; it is not the Release candidate and is never copied
# into the application JNI directory.
PROBE_ABI="arm64-v8a"
PROBE_BUILD="$OUT/size-probe-build/$PROBE_ABI"
PROBE_LIB_OUT="$PROBE_BUILD/build/intermediates/cmake/skeleton/audit-minsize/obj/$PROBE_ABI"
PROBE_BIN_OUT="$PROBE_BUILD/bin/$PROBE_ABI"
PROBE_ARCH_OUT="$PROBE_BUILD/lib/$PROBE_ABI"
mkdir -p "$PROBE_LIB_OUT" "$PROBE_BIN_OUT" "$PROBE_ARCH_OUT" "$OUT/size-probe/$PROBE_ABI"

cmake -S "$CPP" -B "$PROBE_BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_NDK="$NDK" \
    -DANDROID_ABI="$PROBE_ABI" \
    -DANDROID_PLATFORM=android-24 \
    -DCMAKE_BUILD_TYPE=MinSizeRel \
    -DCMAKE_CXX_STANDARD=23 \
    -DCMAKE_EXPORT_COMPILE_COMMANDS=ON \
    -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$PROBE_LIB_OUT" \
    -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$PROBE_BIN_OUT" \
    -DCMAKE_ARCHIVE_OUTPUT_DIRECTORY="$PROBE_ARCH_OUT" \
    -DOPENVPN2MBED=OFF \
    -DOPENVPN3OSSL=ON \
    > "$PROBE_BUILD/configure.log" 2>&1

cmake --build "$PROBE_BUILD" --parallel "$JOBS" --target openvpn \
    > "$PROBE_BUILD/build.log" 2>&1

[[ -s "$PROBE_LIB_OUT/libopenvpn.so" ]] || die "MinSizeRel probe output missing."
cp "$PROBE_LIB_OUT/libopenvpn.so" "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel.so"
cp "$PROBE_BUILD/compile_commands.json" "$OUT/size-probe/$PROBE_ABI/compile_commands.json"
ninja -C "$PROBE_BUILD" -t commands openvpn > "$OUT/size-probe/$PROBE_ABI/openvpn-ninja-commands.txt"
cp "$PROBE_LIB_OUT/libopenvpn.so" "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so"
"$STRIP" --strip-unneeded "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so"

{
    echo "Experiment=MinSizeRel"
    echo "Expected optimization=Clang -Os"
    echo "ABI=$PROBE_ABI"
    echo "Release_unstripped_bytes=$(stat -c %s "$OUT/artifacts/$PROBE_ABI/libopenvpn.so")"
    echo "MinSizeRel_unstripped_bytes=$(stat -c %s "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel.so")"
    echo "Release_stripped_bytes=$(stat -c %s "$OUT/stripped/$PROBE_ABI/libopenvpn.so")"
    echo "MinSizeRel_stripped_bytes=$(stat -c %s "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so")"
    echo "Release_sha256=$(sha256sum "$OUT/stripped/$PROBE_ABI/libopenvpn.so" | awk '{print $1}')"
    echo "MinSizeRel_sha256=$(sha256sum "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so" | awk '{print $1}')"
    echo "Dynamic symbol identity:"
    "$NM" -D --defined-only "$OUT/stripped/$PROBE_ABI/libopenvpn.so" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$PROBE_BUILD/release.symbols"
    "$NM" -D --defined-only "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so" 2>/dev/null | awk 'NF >= 3 {print $(NF-1), $NF}' | sort -u > "$PROBE_BUILD/minsize.symbols"
    if cmp -s "$PROBE_BUILD/release.symbols" "$PROBE_BUILD/minsize.symbols"; then
        echo "Dynamic_symbols=IDENTICAL"
    else
        echo "Dynamic_symbols=DIFFERENT"
        diff -u "$PROBE_BUILD/release.symbols" "$PROBE_BUILD/minsize.symbols" || true
    fi
    "$READELF" -h -S -l -d "$OUT/size-probe/$PROBE_ABI/libopenvpn-minsizerel-stripped.so"
} > "$OUT/size-probe/$PROBE_ABI/size-probe-report.txt" 2>&1

echo "PASS: isolated OpenVPN 2 outputs created under $OUT/artifacts"
echo "No production jniLibs directory was modified."
