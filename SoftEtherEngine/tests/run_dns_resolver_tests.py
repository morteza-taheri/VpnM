#!/usr/bin/env python3
"""Compile and run the platform-neutral DNS callback-gate lifecycle tests."""

from __future__ import annotations

import os
import pathlib
import subprocess
import tempfile


ROOT = pathlib.Path(__file__).resolve().parents[2]
SOURCE = pathlib.Path(__file__).with_name("dns_resolver_lifecycle_test.c")
GATE = ROOT / "SoftEtherEngine" / "android" / "vpnm_dns_resolver.c"


def main() -> int:
    cc = os.environ.get("CC", "cc")
    with tempfile.TemporaryDirectory(prefix="vpnm-dns-gate-") as temp:
        binary = pathlib.Path(temp) / "dns_resolver_test"
        command = [
            cc, "-std=c11", "-Wall", "-Wextra", "-Werror", "-pthread",
            str(GATE), str(SOURCE), "-o", str(binary),
        ]
        subprocess.run(command, check=True)
        subprocess.run([str(binary)], check=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
