#!/usr/bin/env python3
"""Remove TLS session-key logging from the Android SoftEther build."""
from pathlib import Path
import argparse

CALLBACK = """// Log SSL keys
void keylog_cb_func(const SSL* ssl, const char* line)
{
	Debug("SSL_KEYLOG_BEGIN\\n");
	Debug(line);
	Debug("\\nSSL_KEYLOG_END\\n");
}
"""
REGISTRATION = "\tSSL_CTX_set_keylog_callback(ctx, &keylog_cb_func);"

def replace_once(path: Path, old: str, new: str, label: str) -> None:
    source = path.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected exactly one {label}, found {count}")
    path.write_text(source.replace(old, new), encoding="utf-8", newline="\\n")

def apply(root: Path) -> None:
    network = root / "src/Mayaqua/Network.c"
    if not network.is_file():
        raise SystemExit(f"Missing pinned upstream source file: {network}")
    replace_once(network, CALLBACK,
                 "/* VpnM Android hardening: TLS traffic-secret logging is disabled. */\\n",
                 "TLS key-log callback definition")
    replace_once(network, REGISTRATION,
                 "\t/* VpnM Android hardening: do not register an SSL key-log callback. */",
                 "TLS key-log callback registration")

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", type=Path, default=Path.cwd())
    args = parser.parse_args()
    apply(args.upstream.resolve())
    print("Disabled SoftEther TLS key logging in the Android source checkout.")
