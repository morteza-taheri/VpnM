# OpenVPN native reproducibility findings — CI run 34

Date: 2026-12-15
Branch: `audit/openvpn-native-reproducible-build`
Commit tested: `3d30320c155b8604e0ad6083b7a91c5feeea8567`
Workflow run: [49480535584](https://github.com/morteza-taheri/VpnM/actions/runs/49480535584)
Artifact: [openvpn-v0765-ovpn2-native-audit](https://github.com/morteza-taheri/VpnM/actions/runs/49480535584/artifacts/16850602639)
Artifact ID: `16850602639`
Artifact SHA-256: `7d8137e8aa4ebaa71af027332c774d1cfbd610c6aba1c651047a785ece653322`

## Result

The isolated OpenVPN 2 MinSizeRel primary build and the independent clean rebuild both compiled and linked successfully for `arm64-v8a`. The workflow failed only at the byte-identity assertion for the unstripped shared library.

The diagnostic evidence reports:

| Property | Primary build | Independent build |
|---|---:|---:|
| Unstripped size | 27,020,352 bytes | 27,020,504 bytes |
| Unstripped SHA-256 | `f45f43820739f1999b87c2b4dd7a4cfbef606ad4b90a409a42727cd18a7143e2` | `c2b403dfbc9bb880d8708b0693170f0db4c80899d71fd245d3454efaa1888000` |
| Stripped size | 6,450,768 bytes | 6,450,768 bytes |
| Stripped SHA-256 | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` | `33fc73f2a9e67c2dd27e15ccea55c24d6f855ff0f515abf7d0c71166adf6218d` |

Thus, the stripped outputs are byte-for-byte identical for this ABI and this run. The unstripped outputs are not identical; the independent output is 152 bytes larger. The diagnostic's initial byte differences include ELF header section-table-offset bytes and later offsets in the file. The available diagnostic does not yet establish the precise section or build input responsible.

The diagnostic did not report a Build ID for either unstripped output. Do not infer a matching Build ID from the blank fields.

## Interpretation and limits

- This run establishes stripped-binary reproducibility for `arm64-v8a` only.
- It does **not** establish unstripped reproducibility.
- It does **not** establish stripped reproducibility for `armeabi-v7a`, `x86`, or `x86_64`; the current script stops at the first failing ABI.
- Do not describe the four-ABI experiment as fully reproducible.
- Both builds completed; this is not a compiler or linker failure.
- No production JNI library, runtime engine, or APK packaging input was changed.
- Android CI run `49480535531` completed successfully, including unit tests, split-routing/SoftEther tests, and Debug/Release APK builds.

## Next diagnostic work

1. Compare ELF section tables and section contents for the two unstripped ARM64 outputs, with particular attention to debug sections and section offsets.
2. Determine whether the 152-byte size delta is confined to non-loadable debug/metadata sections. Do not assume this until ELF section comparison confirms it.
3. If all loadable sections and the stripped outputs are identical, report the result precisely as reproducible stripped/runtime payloads but non-identical unstripped debug artifacts; keep the build's acceptance policy explicit.
4. Adjust the CI check only after deciding whether the deliverable's reproducibility requirement applies to stripped distributable libraries, unstripped debug artifacts, or both.
5. Re-run the complete four-ABI matrix and collect evidence for every ABI.

## Safety boundary

This remains an audit-only branch. Do not merge to `main`, modify `vpnLib/src/main/jniLibs`, or replace production native libraries based on this experiment. Runtime qualification (JNI loading, profile parsing, TCP/TLS, UDP, VPN protect/TUN routing, reconnect/stop lifecycle, and API-level coverage) remains a separate required gate.
