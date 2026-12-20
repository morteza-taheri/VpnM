#!/usr/bin/env python3
"""Verify the pinned Android upstream tree contains no TLS key-log callback."""
from pathlib import Path
import argparse
import sys

FORBIDDEN = (
    "SSL_CTX_set_keylog_callback",
    "keylog_cb_func",
    "SSL_KEYLOG_BEGIN",
    "SSL_KEYLOG_END",
)

def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", type=Path, required=True)
    args = parser.parse_args()
    root = args.upstream.resolve()
    source_root = root / "src"
    if not source_root.is_dir():
        raise SystemExit(f"Missing upstream source directory: {source_root}")
    violations = []
    scanned = 0
    for path in source_root.rglob("*"):
        if not path.is_file() or path.suffix.lower() not in {".c", ".h", ".cc", ".cpp", ".hpp"}:
            continue
        try:
            content = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        scanned += 1
        for token in FORBIDDEN:
            if token in content:
                violations.append(f"{path.relative_to(root)} contains {token}")
    if violations:
        print("\n".join(violations), file=sys.stderr)
        return 1
    print(f"TLS key-log source audit passed ({scanned} C/C++ source files scanned).")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
