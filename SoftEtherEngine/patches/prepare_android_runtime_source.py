#!/usr/bin/env python3
"""Prepare a disposable, patched copy of the pinned official SoftEther source.

The tracked Git submodule is provenance-only and is never modified. All VpnM
Android compatibility, lifecycle, socket, DNS and DHCP patches are applied to
a fresh build-directory copy. The result is consumed by the VpnM-owned CMake
entry point at android/official-runtime/CMakeLists.txt.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import re
import shutil
import subprocess
import sys
from typing import Sequence


PATCH_STEPS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("apply_android_api24_compat.py", ()),
    ("apply_android_tls_keylog_disable.py", ("--upstream", ".")),
    ("apply_android_socket_protector.py", ("--upstream", ".", "--vpnm-root", "{vpnm_root}")),
    ("apply_android_session_teardown.py", ("--upstream", ".")),
    ("apply_android_tun_fd_validation.py", ("--upstream", ".")),
    ("apply_android_packet_pump.py", ("--upstream", ".", "--vpnm-root", "{vpnm_root}")),
    ("apply_android_cfg_no_banner.py", ("--upstream", ".")),
    ("apply_android_cfg_runtime_probe.py", ("--upstream", ".")),
    ("apply_android_runtime_lifecycle.py", ("--upstream", ".")),
    ("apply_android_connect_cancellation.py", ("--upstream", ".")),
    ("apply_android_unix_alert_diagnostics.py", ()),
    ("apply_android_mayaqua_init_diagnostics.py", ()),
    ("apply_android_string_library_diagnostics.py", ()),
    ("apply_android_crypto_provider_diagnostics.py", ()),
    ("apply_android_dhcp_fix.py", ("--upstream", ".")),
    ("apply_android_dhcp_diagnostics.py", ("--upstream", ".")),
    ("apply_android_native_cleanup_diagnostics.py", ("--upstream", ".")),
)


def pinned_commit(vpnm_root: pathlib.Path) -> str:
    lock = vpnm_root / "SoftEtherEngine" / "UPSTREAM.lock"
    if not lock.is_file():
        raise RuntimeError(f"upstream lock file is missing: {lock}")
    text = lock.read_text(encoding="utf-8")
    section = text.split("[upstream]", 1)[1].split("[stable_comparison]", 1)[0]
    match = re.search(r"(?m)^commit:\s*([0-9a-f]{40})\s*$", section)
    if not match:
        raise RuntimeError("UPSTREAM.lock does not contain one valid upstream commit")
    return match.group(1)


def source_commit(source: pathlib.Path) -> str:
    result = subprocess.run(
        ["git", "-C", str(source), "rev-parse", "HEAD"],
        check=True,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return result.stdout.strip()


def source_status(source: pathlib.Path) -> str:
    result = subprocess.run(
        ["git", "-C", str(source), "status", "--porcelain", "--untracked-files=all"],
        check=True,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return result.stdout.strip()


def run_patch(
    python: str,
    vpnm_root: pathlib.Path,
    source_copy: pathlib.Path,
    filename: str,
    arguments: Sequence[str],
) -> None:
    script = vpnm_root / "SoftEtherEngine" / "patches" / filename
    if not script.is_file():
        raise RuntimeError(f"required VpnM patcher is missing: {script}")
    args = [arg.format(vpnm_root=str(vpnm_root)) for arg in arguments]
    subprocess.run(
        [python, str(script), *args],
        cwd=source_copy,
        check=True,
    )


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def prepare(source: pathlib.Path, output: pathlib.Path, vpnm_root: pathlib.Path, python: str) -> dict:
    source = source.resolve()
    output = output.resolve()
    vpnm_root = vpnm_root.resolve()

    expected = pinned_commit(vpnm_root)
    actual = source_commit(source)
    if actual != expected:
        raise RuntimeError(
            f"upstream pin mismatch: expected {expected}, found {actual}; "
            "refusing to patch an unreviewed source revision"
        )
    dirty = source_status(source)
    if dirty:
        raise RuntimeError(
            "tracked upstream submodule is not clean; refusing to copy unreviewed local changes:\n"
            + dirty
        )

    required = (
        source / "src" / "Cedar" / "CMakeLists.txt",
        source / "src" / "libhamcore" / "CMakeLists.txt",
        source / "SoftEtherVPN-Android" / "CMakeLists.txt",
        source / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp" / "se_jni.c",
        source / "src" / "bin" / "hamcore",
        source / "AUTHORS.TXT",
    )
    missing = [str(path) for path in required if not path.exists()]
    if missing:
        raise RuntimeError("pinned upstream checkout is incomplete: " + ", ".join(missing))

    if output == source or source in output.parents or output in source.parents:
        raise RuntimeError("source and generated output directories must be separate")

    if output.exists():
        shutil.rmtree(output)
    output.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(
        source,
        output,
        ignore=shutil.ignore_patterns(".git", ".gradle", ".idea", "build", ".cxx", "local.properties"),
    )

    for filename, arguments in PATCH_STEPS:
        run_patch(python, vpnm_root, output, filename, arguments)

    # Upstream's root CMakeLists.txt copies AUTHORS.TXT into the source hamcore
    # directory during configure. Materialize the exact same file now so both
    # host and Android CMake configurations remain read-only with respect to
    # the prepared source tree.
    shutil.copyfile(output / "AUTHORS.TXT", output / "src" / "bin" / "hamcore" / "authors.txt")

    tls_verifier = vpnm_root / "SoftEtherEngine" / "tests" / "verify_android_tls_keylog_absent.py"
    if not tls_verifier.is_file():
        raise RuntimeError(f"required TLS key-log verifier is missing: {tls_verifier}")
    subprocess.run(
        [python, str(tls_verifier), "--upstream", "."],
        cwd=output,
        check=True,
    )

    android_cpp = output / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp"
    required_generated = (
        output / "src" / "Mayaqua" / "vpnm_socket_protector.c",
        output / "src" / "Mayaqua" / "vpnm_dns_resolver.c",
        output / "src" / "Cedar" / "VLanAndroidPacketPump.h",
        android_cpp / "vpnm_socket_protector_jni.c",
        android_cpp / "vpnm_dns_resolver_jni.c",
    )
    missing = [str(path) for path in required_generated if not path.is_file()]
    if missing:
        raise RuntimeError("VpnM patch pipeline did not produce required files: " + ", ".join(missing))

    jni = android_cpp / "se_jni.c"
    network = output / "src" / "Mayaqua" / "Network.c"
    vlandroid = output / "src" / "Cedar" / "VLanAndroid.c"
    if "VpnmPacketPumpDrain" not in vlandroid.read_text(encoding="utf-8"):
        raise RuntimeError("VpnM packet-pump adapter was not injected into VLanAndroid.c")
    manifest = {
        "upstream_commit": expected,
        "source_submodule": "SoftEtherEngine/upstream",
        "source_clean": True,
        "patch_sha256": {
            name: sha256(vpnm_root / "SoftEtherEngine" / "patches" / name)
            for name, _ in PATCH_STEPS
        },
        "patch_order": [name for name, _ in PATCH_STEPS],
        "sha256": {
            "se_jni.c": sha256(jni),
            "Network.c": sha256(network),
            "IPC.c": sha256(output / "src" / "Cedar" / "IPC.c"),
            "VLanAndroid.c": sha256(vlandroid),
            "VLanAndroidPacketPump.h": sha256(output / "src" / "Cedar" / "VLanAndroidPacketPump.h"),
        },
    }
    (output / "vpnm-softether-prepared.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=pathlib.Path, required=True,
                        help="tracked SoftEtherEngine/upstream submodule")
    parser.add_argument("--output", type=pathlib.Path, required=True,
                        help="disposable generated source directory under the Gradle build directory")
    parser.add_argument("--vpnm-root", type=pathlib.Path, required=True)
    parser.add_argument("--python", default=sys.executable)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    expected = pinned_commit(args.vpnm_root.resolve())
    actual = source_commit(args.source.resolve())
    if actual != expected:
        raise RuntimeError(f"upstream pin mismatch: expected {expected}, found {actual}")
    dirty = source_status(args.source.resolve())
    if dirty:
        raise RuntimeError("tracked upstream submodule is not clean:\n" + dirty)
    if args.dry_run:
        for name, _ in PATCH_STEPS:
            if not (args.vpnm_root / "SoftEtherEngine" / "patches" / name).is_file():
                raise RuntimeError(f"required VpnM patcher is missing: {name}")
        print(f"Validated pinned SoftEther source {actual}; {len(PATCH_STEPS)} patch steps are available.")
        return 0

    result = prepare(args.source, args.output, args.vpnm_root, args.python)
    print(json.dumps(result, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
