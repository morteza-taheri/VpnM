#!/usr/bin/env python3
"""Keep generated Android CFG text free of the upstream copyright banner.

The official Android CFG bridge immediately parses the text it just generated.
Disabling the optional banner keeps the document deterministic and avoids
depending on comment handling in the CFG text reader. CI patches only its
disposable upstream checkout.
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()

    path = (args.upstream.resolve() / "SoftEtherVPN-Android" /
            "app" / "src" / "main" / "cpp" / "se_cfg.c")
    if not path.is_file():
        raise RuntimeError(f"official Android CFG bridge not found: {path}")

    source = path.read_text(encoding="utf-8")
    old = "CfgFolderToBufEx(root, true, false)"
    new = "CfgFolderToBufEx(root, true, true)"
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"expected one CFG serializer call, found {count}")

    path.write_text(source.replace(old, new, 1), encoding="utf-8", newline="")
    print("Patched Android CFG serializer: omit optional copyright banner.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
