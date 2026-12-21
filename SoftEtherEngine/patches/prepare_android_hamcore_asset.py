#!/usr/bin/env python3
"""Build hamcorebuilder for the host and generate the AAR's hamcore.se2 asset."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import pathlib
import subprocess
import sys


def run(command: list[str]) -> None:
    subprocess.run(command, check=True)


def find_builder(build_dir: pathlib.Path) -> pathlib.Path:
    candidates = (
        build_dir / "src" / "hamcorebuilder" / "hamcorebuilder",
        build_dir / "src" / "hamcorebuilder" / "hamcorebuilder.exe",
        build_dir / "src" / "hamcorebuilder" / "RelWithDebInfo" / "hamcorebuilder.exe",
    )
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    raise RuntimeError(
        "host hamcorebuilder executable was not produced; checked: "
        + ", ".join(str(path) for path in candidates)
    )


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--source", type=pathlib.Path, required=True,
                        help="prepared disposable upstream source tree")
    parser.add_argument("--build-dir", type=pathlib.Path, required=True,
                        help="host CMake build directory")
    parser.add_argument("--output", type=pathlib.Path, required=True,
                        help="hamcore.se2 destination inside the runtime AAR assets")
    parser.add_argument("--manifest-output", type=pathlib.Path, required=True,
                        help="build-provenance manifest destination outside packaged assets")
    parser.add_argument("--cmake", default=os.environ.get("CMAKE_EXECUTABLE", "cmake"))
    parser.add_argument("--generator", default="Ninja")
    parser.add_argument("--parallel", type=int, default=2)
    args = parser.parse_args()

    source = args.source.resolve()
    build_dir = args.build_dir.resolve()
    output = args.output.resolve()
    manifest_output = args.manifest_output.resolve()
    prepared_manifest = source / "vpnm-softether-prepared.json"
    hamcore_source = source / "src" / "bin" / "hamcore"
    if not prepared_manifest.is_file():
        raise RuntimeError(f"prepared upstream manifest is missing: {prepared_manifest}")
    if not hamcore_source.is_dir():
        raise RuntimeError(f"upstream hamcore source directory is missing: {hamcore_source}")
    metadata = json.loads(prepared_manifest.read_text(encoding="utf-8"))
    commit = metadata.get("upstream_commit")
    if not isinstance(commit, str) or len(commit) != 40:
        raise RuntimeError("prepared source manifest has no valid upstream commit")

    run([
        args.cmake, "-S", str(source), "-B", str(build_dir),
        "-G", args.generator,
        "-DCMAKE_BUILD_TYPE=RelWithDebInfo",
        "-DOQS_ENABLE=OFF",
    ])
    run([
        args.cmake, "--build", str(build_dir),
        "--target", "hamcorebuilder",
        "--parallel", str(max(1, args.parallel)),
    ])

    builder = find_builder(build_dir)
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_name(output.name + ".tmp")
    try:
        if temporary.exists():
            temporary.unlink()
        run([str(builder), str(temporary), str(hamcore_source)])
        if not temporary.is_file() or temporary.stat().st_size == 0:
            raise RuntimeError("hamcorebuilder returned success but produced an empty asset")
        os.replace(temporary, output)
    finally:
        if temporary.exists():
            temporary.unlink()

    asset_manifest = {
        "upstream_commit": commit,
        "builder": "hamcorebuilder",
        "sha256": sha256(output),
        "size_bytes": output.stat().st_size,
    }
    manifest_output.parent.mkdir(parents=True, exist_ok=True)
    manifest_output.write_text(
        json.dumps(asset_manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(asset_manifest, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
