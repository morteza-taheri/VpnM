#!/usr/bin/env python3
"""Compile and run the platform-neutral socket-protector lifecycle tests."""

from __future__ import annotations

import os
import pathlib
import subprocess
import tempfile


ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = pathlib.Path(__file__).with_name("socket_protector_lifecycle_test.c")
GATE = ROOT / "SoftEtherEngine" / "android" / "vpnm_socket_protector.c"


def main() -> int:
    cc = os.environ.get("CC", "cc")
    with tempfile.TemporaryDirectory(prefix="vpnm-socket-protector-") as temp:
        binary = pathlib.Path(temp) / "socket_protector_test"
        command = [
            cc,
            "-std=c11",
            "-Wall",
            "-Wextra",
            "-Werror",
            "-pthread",
            str(GATE),
            str(SOURCE),
            "-o",
            str(binary),
        ]
        subprocess.run(command, check=True)
        subprocess.run([str(binary)], check=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
