#!/usr/bin/env python3
"""Contract test for fail-closed removal of upstream TLS key logging."""
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PATCH = ROOT / "SoftEtherEngine/patches/apply_android_tls_keylog_disable.py"

SOURCE = r"""
// Log SSL keys
void keylog_cb_func(const SSL* ssl, const char* line)
{
	Debug("SSL_KEYLOG_BEGIN\\n");
	Debug(line);
	Debug("\\nSSL_KEYLOG_END\\n");
}

// Create the SSL_CTX
struct ssl_ctx_st *NewSSLCtx(bool server_mode)
{
	SSL_CTX_set_keylog_callback(ctx, &keylog_cb_func);
	return ctx;
}
"""

with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    target = root / "src/Mayaqua/Network.c"
    target.parent.mkdir(parents=True)
    target.write_text(SOURCE, encoding="utf-8")
    subprocess.run([sys.executable, str(PATCH), "--upstream", str(root)], check=True)
    result = target.read_text(encoding="utf-8")
    assert "keylog_cb_func" not in result
    assert "SSL_CTX_set_keylog_callback" not in result
    assert "TLS traffic-secret logging is disabled" in result
    assert "do not register an SSL key-log callback" in result

    failed = subprocess.run([sys.executable, str(PATCH), "--upstream", str(root)],
                            capture_output=True, text=True)
    assert failed.returncode != 0
    assert "expected exactly one" in failed.stderr

print("Android TLS key-log removal contract passed.")
