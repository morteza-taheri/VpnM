# OpenVPN native reproducibility forensics — 152-byte unstripped delta

Date: 2026-12-15  
Branch: `audit/openvpn-native-reproducible-build`  
Audit run analysed (CI #34): [49480535584](https://github.com/morteza-taheri/VpnM/actions/runs/49480535584)  
Fix commit: [`3f8bf253c157462cfaeda9aadbdd7510343b855f`](https://github.com/morteza-taheri/VpnM/commit/3f8bf253c157462cfaeda9aadbdd7510343b855f)  
Final four-ABI audit run: [49495976910](https://github.com/morteza-taheri/VpnM/actions/runs/49495976910)  
Final Android CI run: [49495976908](https://github.com/morteza-taheri/VpnM/actions/runs/49495976908)

Upstream pins (unchanged): `schwabe/ics-openvpn` tag `v0.7.65`, commit `ee574f6ff65703e09c1a1f6c2d9243d7940f3f8d`; OpenVPN 2 submodule `566ebc9f23259f5d55a8cc763c761073090f0595`; OpenSSL `19a1b558a09892381199b2d1484fe1c0ba6d76cf`.

## 1. Executive summary

The 152-byte size difference between the two unstripped `arm64-v8a` OpenVPN 2 MinSizeRel outputs in CI #34 is fully explained by **the absolute CMake build-directory path embedded as `DW_AT_comp_dir` in DWARF**.

- Primary build directory: `/home/runner/work/VpnM/VpnM/build/audits/openvpn-v0.7.65/size-probe-build/arm64-v8a`
- Independent build directory: `/home/runner/work/VpnM/VpnM/build/audits/openvpn-v0.7.65/size-probe-repro-build/arm64-v8a`

The independent path is 6 characters longer (`repro-`).

That single input difference causes:

1. `.debug_str` to grow by 6 bytes (the shared `DW_AT_comp_dir` string).
2. `.debug_info` to grow by 150 bytes because 25 OpenSSL assembly compile units (`.S`) emit `DW_AT_comp_dir` inline as `DW_FORM_string`; 25 × 6 = 150 bytes.
3. LLD's merged `.debug_str` layout to order the string table differently, shifting `DW_FORM_strp` offsets throughout `.debug_info`, shifting CU offsets in `.debug_aranges`, and shifting 127 `$d` local symbol values in `.symtab` (all non-alloc metadata).
4. Net file growth: 150 + 6 = 156 bytes, minus 4 bytes of section-alignment padding before `.symtab` = **152 bytes**.

Every loadable/allocated section (`.text`, `.rodata`, `.data`, `.data.rel.ro`, `.got*`, `.plt`, `.dynsym`, `.dynstr`, `.rela.*`, `.eh_frame*`, etc.) is byte-for-byte identical, as are the program headers, dynamic tags, and the stripped binaries (`33fc73f2…218d`). The difference is confined to non-loadable debug/symbol metadata and has no runtime effect.

The fix normalizes the DWARF compile directory with `-fdebug-compilation-dir=.` for C, C++, and ASM in both the primary and independent MinSizeRel configure invocations, while explicitly preserving CMake's MinSizeRel defaults (`-Os -DNDEBUG`). The final CI run proves `SHA256(Build A) == SHA256(Build B)` for **both unstripped and stripped** `libopenvpn.so` on **all four ABIs** (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`), and Android CI remains green.

## 2. Verified artifact and hashes

### CI #34 artifact

| Item | Value |
|---|---|
| Workflow run | `49480535584` |
| Artifact name | `openvpn-v0765-ovpn2-native-audit` |
| Artifact ID | `16850602639` |
| Archive size | `83,991,129` bytes |
| Declared digest | `sha256:7d8137e8aa4ebaa71af027332c774d1cfbd610c6aba1c651047a785ece653322` |
| Computed SHA-256 of downloaded archive | `7d8137e8aa4ebaa71af027332c774d1cfbd610c6aba1c651047a785ece653322` — **MATCH** |
| Extracted files | 82 files (including `toolchain-and-source.txt`, build/configure logs, and both unstripped/stripped binaries) |

Relevant extracted files:

- `size-probe-repro/arm64-v8a/reproducibility-diagnostic.txt`
- `size-probe-repro/arm64-v8a/libopenvpn-minsizerel-primary.so` (27,020,352 bytes, SHA-256 `f45f43820739f1999b87c2b4dd7a4cfbef606ad4b90a409a42727cd18a7143e2`)
- `size-probe-repro/arm64-v8a/libopenvpn-minsizerel-repro.so` (27,020,504 bytes, SHA-256 `c2b403dfbc9bb880d8708b0693170f0db4c80899d71fd245d3454efaa1888000`)
- `size-probe-repro/arm64-v8a/libopenvpn-minsizerel-primary-stripped.so` (6,450,768 bytes, SHA-256 `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d`)
- `size-probe-repro/arm64-v8a/libopenvpn-minsizerel-repro-stripped.so` (6,450,768 bytes, SHA-256 `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d`)
- `size-probe-build/arm64-v8a/configure.log`, `size-probe-build/arm64-v8a/build.log`
- `size-probe-repro-build/arm64-v8a/configure.log`, `size-probe-repro-build/arm64-v8a/build.log`
- `size-probe/arm64-v8a/compile_commands.json`, `size-probe/arm64-v8a/openvpn-ninja-commands.txt`
- `toolchain-and-source.txt`

Toolchain/source recorded in the artifact:

- `SOURCE_DATE_EPOCH=1788595955` (`2026-09-05T08:12:35Z`)
- NDK `30.0.14904198-beta1`, CMake `3.31.6`, Ninja `1.12.1`
- Clang `Android (14475230, …) clang version 21.0.0` / LLD 21.0.0
- All pinned nested submodules match the source lock.

### Final artifact (after fix)

| Item | Value |
|---|---|
| Workflow run | `49495976910` (commit `3f8bf253…`) |
| Artifact ID | `16858306870` |
| Archive size | `183,001,612` bytes |
| Declared digest | `sha256:6159e8247b22ffc73ef14946a21e675858138d9a11cc245b6e2de46b87ff03b9` |
| Computed SHA-256 of downloaded archive | `6159e8247b22ffc73ef14946a21e675858138d9a11cc245b6e2de46b87ff03b9` — **MATCH** |

## 3. Exact cause of the 152-byte difference

### 3.1 Build-log and input comparison

- The only configure-log differences are the build directory and output directory paths (`size-probe-build/.../audit-minsize/...` vs `size-probe-repro-build/.../audit-minsize-repro/...`).
- Both build logs contain the same 1,192 build commands as a multiset; only parallel scheduling order differs. The linker command and object order are identical. Parallel build order is therefore ruled out.
- Both builds use the same compiler, linker, flags, sources, and `SOURCE_DATE_EPOCH`.
- `.comment` is byte-identical; both binaries have **no Build ID** (`-Wl,--build-id=none`), so `Primary_build_id:` / `Independent_build_id:` are legitimately blank. There is no `.gnu_debuglink`.

### 3.2 Where the difference lives

Direct ELF section comparison (aligned by section, not raw file offset):

| Section | Type / flags | Primary offset | Primary size | Repro offset | Repro size | Size Δ | Content |
|---|---|---:|---:|---:|---:|---:|---|
| `.debug_info` | PROGBITS, non-alloc | `0xc9e345` | 7,565,715 | `0xc9e345` | 7,565,865 | **+150** | differs |
| `.debug_str` | PROGBITS, `SHF_MERGE\|SHF_STRINGS`, non-alloc | `0x1481138` | 776,259 | `0x14811ce` | 776,265 | **+6** | differs |
| `.debug_aranges` | PROGBITS, non-alloc | `0x1839673` | 1,200 | `0x183970f` | 1,200 | 0 | differs (31 bytes) |
| `.symtab` | SYMTAB, non-alloc | `0x1839b28` | 1,095,768 | `0x1839bc0` | 1,095,768 | 0 | differs (127 entries) |
| `.debug_ranges` | PROGBITS, non-alloc | `0x13d54d8` | 703,584 | `0x13d556e` | 703,584 | 0 | identical (shifted +150) |
| `.debug_line` | PROGBITS, non-alloc | `0x153e97b` | 3,124,472 | `0x153ea17` | 3,124,472 | 0 | identical (shifted +156) |
| `.shstrtab` | STRTAB, non-alloc | `0x1945380` | 348 | `0x1945418` | 348 | 0 | identical (shifted +152) |
| `.strtab` | STRTAB, non-alloc | `0x19454dc` | 519,905 | `0x1945574` | 519,905 | 0 | identical (shifted +152) |

All other 26 sections (including every `SHF_ALLOC` section) are identical in content, size, and offset. Section-header table offset (`e_shoff`) moves from `0x19c43c0` to `0x19c4458` (+152).

### 3.3 First differing offsets and section mapping

`cmp -l` (1-based byte positions) and ELF mapping:

| 1-based offset | Hex (0-based) | Section | Meaning |
|---:|---:|---|---|
| 41–42 | `0x28`–`0x29` | ELF header | `e_shoff` (8-byte LE at `0x28`) changes from `0x19c43c0` to `0x19c4458` (+152) |
| 13230944 | `0xc9e35f` | `.debug_info + 0x1a` | First `.debug_info` diff: CU0 `DW_AT_comp_dir` `DW_FORM_strp` offset changes from `0xb7827` to `0x8e08e` because `.debug_str` layout changed |
| (in `.debug_str`) | section base `0x1481138` / `0x14811ce` | `.debug_str` | The only differing string content is the comp_dir path: `…/size-probe-build/arm64-v8a` vs `…/size-probe-repro-build/arm64-v8a` (+6 bytes) |

The diagnostic's first 40 differing bytes are all in the ELF header `e_shoff` or in `.debug_info` string-pointer fields (not loadable code/data).

### 3.4 Mechanism, with evidence

1. **`.debug_str` content delta = comp_dir string only.**
   - Both `.debug_str` sections contain 37,130 NUL-terminated strings.
   - After normalizing `size-probe-repro-build` → `size-probe-build`, the string multisets are **identical** (`sorted(strings_primary) == sorted(strings_repro_normalized)`).
   - The single semantic content difference is the `DW_AT_comp_dir` path string (`+6` bytes). `.debug_str` also reorders because LLD's merged string table layout depends on the string content/hash; that reordering changes `.debug_str` offsets and therefore `DW_FORM_strp` values in `.debug_info`, explaining the many same-size byte differences.

2. **`.debug_info` size delta = 25 assembly compile units × 6 bytes.**
   - Both `.debug_info` sections contain 993 compile units.
   - Exactly 25 CUs differ in size, each by **+6 bytes**; all 25 are OpenSSL assembly (`.S`) sources, e.g. `aesv8-armx-64.S`, `bsaes-armv8.S`, `vpaes-armv8.S`, `arm64cpuid.S`, `chacha-armv8.S`, `ecp_nistz256-armv8.S`, `md5-aarch64.S`, `ghashv8-armx-64.S`, `aes-gcm-armv8_64.S`, `poly1305-armv8.S`, `sha1/256/512-armv8.S`, `keccak1600-armv8.S`, `sm3/sm4-armv8.S`, etc.
   - For these `.S` CUs, Clang emits `DW_AT_comp_dir` inline as `DW_FORM_string` (raw bytes inside `.debug_info`), not as a `.debug_str` reference. The 6-byte-longer path therefore adds 6 bytes to each of the 25 CUs: `25 × 6 = 150` bytes.
   - C/C++ CUs use `DW_FORM_strp` and keep the same size; only their string offsets change.

3. **`.debug_aranges` / `.symtab` differences are downstream index shifts.**
   - `.debug_aranges` has 31 differing bytes: CU offsets into `.debug_info` after the growing CUs shift.
   - `.symtab` has 45,657 entries in both; 127 entries differ. All 127 are `STT_NOTYPE` symbols named `$d` with `st_shndx=26` (`.debug_info`) whose `st_value` is a `.debug_info` CU offset that shifted. Names, types, and section indices are otherwise identical.

4. **Why the net file delta is 152, not 156.**
   - `.debug_info` +150 and `.debug_str` +6 shift subsequent sections by +156.
   - Alignment before `.symtab` (8-byte alignment): primary `.debug_aranges` ends at `0x1839b23`, `.symtab` starts at `0x1839b28` (5 padding bytes); repro ends at `0x1839bbf`, `.symtab` starts at `0x1839bc0` (1 padding byte).
   - `156 − 4 = 152` bytes net, matching `27,020,504 − 27,020,352 = 152` and `e_shoff` delta `0x98 = 152`.

### 3.5 Explicitly ruled out

| Hypothesis | Verdict | Evidence |
|---|---|---|
| Timestamp / date | Ruled out | `SOURCE_DATE_EPOCH` pinned; `.comment` identical |
| Compiler/linker version | Ruled out | Same NDK 30.0.14904198-beta1 / Clang+LLD 21.0.0 |
| Build ID / note metadata | Ruled out | Build ID disabled (`--build-id=none`); `.note.android.ident` identical |
| Parallel build / link order | Ruled out | Link command/object order identical; loadable sections identical; build log differs only in scheduling order |
| Loader/ELF layout/padding only | Ruled out | Content delta is real DWARF data (`.debug_info` +150, `.debug_str` +6); padding accounts for only 4 bytes |
| Source-code change | Ruled out | Same pinned upstream/submodule commits; only build-tree path differs |
| Runtime/loadable code change | Ruled out | All `SHF_ALLOC` sections, program headers, dynamic tags and stripped binaries are byte-identical |

## 4. ELF and section evidence

- ELF class/machine: `ELF64`, `AArch64` for both.
- Program headers (`llvm-readelf -l`): identical.
- Dynamic section (`llvm-readelf -d`): identical.
- `.note.android.ident`: identical; no `.note.gnu.build-id`; no `.gnu_debuglink`.
- `.comment`: identical (Clang 21.0.0 / LLD 21.0.0 / Android toolchain entries).
- `.dynsym`, `.gnu.version*`, `.gnu.hash`, `.dynstr`, `.rela.dyn`, `.rela.plt`, `.rodata`, `.eh_frame_hdr`, `.eh_frame`, `.text`, `.plt`, `.data.rel.ro`, `.fini_array`, `.init_array`, `.dynamic`, `.got`, `.got.plt`, `.data`, `.bss`: **all identical**.
- `.debug_loc` (6,154,790 bytes) and `.debug_abbrev` (627,201 bytes) are identical in content and size.
- `.debug_ranges` (703,584 bytes) and `.debug_line` (3,124,472 bytes) are identical in content; only their file offsets shift because earlier non-alloc sections grew.
- Stripped outputs: identical size 6,450,768 and identical SHA-256 `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d`.

## 5. Impact scope

The 152-byte difference affects **only non-loadable debug/symbol metadata**:

- `SHF_ALLOC` sections (runtime image: code, read-only data, writable data, GOT/PLT, dynamic symbols/relocations, unwind tables) are byte-identical.
- Program headers and dynamic tags are identical.
- Stripped output is byte-identical.
- The difference cannot change OpenVPN runtime behavior, ABI, exports, or dependencies.

However, because the audit's reproducibility contract checks both unstripped and stripped outputs, the unstripped mismatch was a real failure and is fixed rather than waived.

## 6. Fix applied

Script changed: `scripts/audit/openvpn/build-v0765-ovpn2.sh` (audit-only branch; no change to `main`, `vpnLib/src/main/jniLibs`, runtime engine, SoftEther, or upstream pins).

Both MinSizeRel probe configure invocations (primary and independent clean rebuild) now pass:

```cmake
-DCMAKE_C_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
-DCMAKE_CXX_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
-DCMAKE_ASM_FLAGS_MINSIZEREL="-Os -DNDEBUG -fdebug-compilation-dir=." \
```

Why these flags:

- `-fdebug-compilation-dir=.` makes Clang emit `DW_AT_comp_dir` as `.` for C, C++, and `.S` compile units, so the differing absolute build-tree paths are no longer embedded in DWARF. It is a debug-information-only option; it does not alter code generation.
- `-Os -DNDEBUG` are CMake's default MinSizeRel flags. Because passing `-DCMAKE_<LANG>_FLAGS_MINSIZEREL=...` on the configure command line overrides CMake's default cache initialization, they must be repeated explicitly to preserve the exact MinSizeRel optimization/NDEBUG contract.

History / validation:

- Intermediate commit `94e21e44` added `-fdebug-compilation-dir=.` without repeating `-Os -DNDEBUG`. Its CI run [49493723721](https://github.com/morteza-taheri/VpnM/actions/runs/49493723721) built arm64-v8a reproducibly (hashes matched) but failed the script's own optimization guard with `ERROR: Unexpected effective optimization flags for arm64-v8a` because `-Os` was dropped. That commit was superseded.
- Final commit [`3f8bf253`](https://github.com/morteza-taheri/VpnM/commit/3f8bf253c157462cfaeda9aadbdd7510343b855f) preserves `-Os -DNDEBUG` and was validated by CI run [49495976910](https://github.com/morteza-taheri/VpnM/actions/runs/49495976910).
- Local pre-CI validation with an isolated small C+ASM shared library compiled in two differently named build directories: without the flag the two `.so` files had different SHA-256; with `-fdebug-compilation-dir=.` they were byte-identical.
- The script's existing effective-optimization verification still passed on the final run for all ABIs (`-Os` for all non-exception entries; the documented upstream LZO `-O0` exception on `armeabi-v7a` remains 67/1182 entries).

## 7. Four-ABI results

Final run: [49495976910](https://github.com/morteza-taheri/VpnM/actions/runs/49495976910), commit `3f8bf253c157462cfaeda9aadbdd7510343b855f`, artifact `16858306870`.

| ABI | Unstripped primary SHA-256 | Unstripped independent SHA-256 | Unstripped size | Stripped primary SHA-256 | Stripped independent SHA-256 | Stripped size | Result |
|---|---|---|---|---:|---|---|---:|---|
| `arm64-v8a` | `b20339a342539ce2b0934fff11cc87cd4aa094f0a992ef79f61a54f80532636a` | `b20339a342539ce2b0934fff11cc87cd4aa094f0a992ef79f61a54f80532636a` | 26,453,960 | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` | 6,450,768 | **PASS** |
| `armeabi-v7a` | `033b993c68472f5d401aad48cbee84f86ec8656d827d919b3565e152de05c079` | `033b993c68472f5d401aad48cbee84f86ec8656d827d919b3565e152de05c079` | 19,628,680 | `b8b711b529bd9a77b595814f321639e1617ccc21742dd59e6cac47f6df6a24d3` | `b8b711b529bd9a77b595814f321639e1617ccc21742dd59e6cac47f6df6a24d3` | 4,248,656 | **PASS** |
| `x86` | `f6c25cc8b5020feae17b3aef0cd126508180d3e89495cbc3bb7296aa021961f9` | `f6c25cc8b5020feae17b3aef0cd126508180d3e89495cbc3bb7296aa021961f9` | 19,618,168 | `0644c2b819030484bd0193cbb95ec584a05a59290c45a4225eb228f2cd9fce09` | `0644c2b819030484bd0193cbb95ec584a05a59290c45a4225eb228f2cd9fce09` | 5,691,788 | **PASS** |
| `x86_64` | `63b7acc64d11118c466c7dbc1ea9b8e78e547b315bc030a5bcc244e1dafc16e0` | `63b7acc64d11118c466c7dbc1ea9b8e78e547b315bc030a5bcc244e1dafc16e0` | 26,532,784 | `e40699d0c2d7dd5fe73ee5c5f04997b152a8e8dccc73c699fc82d716d2366db4` | `e40699d0c2d7dd5fe73ee5c5f04997b152a8e8dccc73c699fc82d716d2366db4` | 7,193,976 | **PASS** |

Independent checks performed on the downloaded final artifact:

- `sha256sum` of all 16 files reproduced the table above.
- `cmp` returned identical for every primary/independent pair (8/8 pairs: 4 ABIs × stripped/unstripped).
- `size-probe/matrix-summary.txt`:
  ```
  MinSizeRel ABI matrix
  arm64-v8a: PASS
  armeabi-v7a: PASS
  x86: PASS
  x86_64: PASS
  ```
- Compile-database checks: all entries carry `-fdebug-compilation-dir=.`; effective optimization counts: `arm64-v8a` 1195/1195 `-Os`; `armeabi-v7a` 1115 `-Os` + 67 documented LZO `-O0`; `x86` 1182/1182 `-Os`; `x86_64` 1203/1203 `-Os`.
- ELF machine/class per ABI: AArch64 ELF64, ARM ELF32, Intel 80386 ELF32, x86-64 ELF64.

Note: the `arm64-v8a` stripped hash in the fixed run is still `33fc73f2…218d`, identical to CI #34's stripped hash. This confirms the debug-path normalization changed only DWARF metadata, not the executable payload. The unstripped files are smaller than CI #34 because normalizing `DW_AT_comp_dir` to `.` also shrinks debug line/string tables (e.g., `.debug_line` 3,124,472 → 2,560,212 bytes); code and stripped output are unchanged.

## 8. All compared SHA-256 values

CI #34 (`arm64-v8a`, before fix):

| File | Size | SHA-256 |
|---|---:|---|
| `libopenvpn-minsizerel-primary.so` | 27,020,352 | `f45f43820739f1999b87c2b4dd7a4cfbef606ad4b90a409a42727cd18a7143e2` |
| `libopenvpn-minsizerel-repro.so` | 27,020,504 | `c2b403dfbc9bb880d8708b0693170f0db4c80899d71fd245d3454efaa1888000` |
| `libopenvpn-minsizerel-primary-stripped.so` | 6,450,768 | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` |
| `libopenvpn-minsizerel-repro-stripped.so` | 6,450,768 | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` |

Final run (`3f8bf253`, all four ABIs): values are listed in section 7 (16 file hashes). Artifact archive hashes:

- CI #34 artifact: `7d8137e8aa4ebaa71af027332c774d1cfbd610c6aba1c651047a785ece653322`
- Final artifact: `6159e8247b22ffc73ef14946a21e675858138d9a11cc245b6e2de46b87ff03b9`

## 9. CI results

### OpenVPN native audit

- Run: [49495976910](https://github.com/morteza-taheri/VpnM/actions/runs/49495976910) — **success**
- Commit: `3f8bf253c157462cfaeda9aadbdd7510343b855f`
- Job `152373974774` ("Build OpenVPN 2 for four Android ABIs"): all steps completed successfully, including "Build and inspect isolated OpenVPN 2 outputs" and "Upload build outputs and evidence".
- Final log line: `PASS: isolated OpenVPN 2 Release and MinSizeRel outputs created for four ABIs under /home/runner/work/VpnM/VpnM/build/audits/openvpn-v0.7.65`
- Matrix summary: all four ABIs `PASS`.
- Artifact: `16858306870`, digest `sha256:6159e8247b22ffc73ef14946a21e675858138d9a11cc245b6e2de46b87ff03b9`.

### Android CI

- Run: [49495976908](https://github.com/morteza-taheri/VpnM/actions/runs/49495976908) — **success**
- Commit: `3f8bf253c157462cfaeda9aadbdd7510343b855f`
- Job `152373974937` ("build-pro"): **success**
- Required steps verified in the run:
  - `Unit tests` — success
  - `Split-routing and SoftEther unit tests` — success
  - `Compile app Android instrumentation tests` — success
  - `Compile SoftEther Android instrumentation tests` — success
  - `Assemble installable Pro Debug APK` — success
  - `Build ARM64-compatible Pro Debug APK for Android 8+` — success
  - `Assemble Pro Release APK` — success
  - `Build signed ARM64-compatible Pro Release APK` — success
- Non-applicable release/publish steps were skipped by the workflow conditions (no failure).

## 10. Remaining items and limitations

- **Scope of PASS:** the byte-identity assertion applies to the isolated OpenVPN 2 MinSizeRel `libopenvpn.so` probe outputs (`libopenvpn-minsizerel*.so`) across the four ABIs, in both unstripped and stripped form. Other native outputs (`libovpnexec.so`, `libovpnutil.so`, and the Release `libopenvpn.so`) are built/inspected by the script but are not part of the independent-rebuild byte-identity assertion; they are not claimed reproducible here.
- **No production promotion:** this branch remains audit-only. `main`, `vpnLib/src/main/jniLibs`, the production OpenVPN engine, SoftEther, and upstream pins were not modified. No merge, rebase, or cherry-pick was performed.
- **Runtime qualification remains separate:** byte-identical native output does not replace JNI loading, TCP/UDP/TLS, VPN protect/TUN routing, reconnect/lifecycle, or API-level device acceptance testing.
- **Build-ID fields:** both binaries intentionally have no Build ID because the upstream link uses `--build-id=none`; blank `Primary_build_id`/`Independent_build_id` fields are expected, not missing evidence.
- **Artifact access:** the GitHub artifact API required authentication; the archive was downloaded with the configured GitHub credential and its SHA-256 was verified against the API digest before analysis.
