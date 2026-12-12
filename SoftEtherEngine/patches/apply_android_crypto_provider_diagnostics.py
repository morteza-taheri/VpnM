#!/usr/bin/env python3
"""Add Android OpenSSL-provider diagnostics and truly skip OQS provider loading.

Only the disposable pinned upstream checkout in CI is modified.
"""
from pathlib import Path

path = Path.cwd() / "src/Mayaqua/Encrypt.c"
source = path.read_text(encoding="utf-8")

include = '#include "Encrypt.h"'
if source.count(include) != 1:
    raise SystemExit("Encrypt.h include anchor is not unique")
source = source.replace(
    include,
    include + """
#ifdef UNIX_ANDROID
#include <android/log.h>
#define SE_CRYPTO_TRACE(s) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherCrypto", "%s", s)
#define SE_CRYPTO_TRACE_PTR(s, p) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherCrypto", "%s: %p", s, (void *)(p))
#else
#define SE_CRYPTO_TRACE(s) ((void)0)
#define SE_CRYPTO_TRACE_PTR(s, p) ((void)0)
#endif
""",
    1,
)

replacements = [
    (
        '\tossl_provider_default = OSSL_PROVIDER_load(NULL, "legacy");',
        '\tSE_CRYPTO_TRACE("Before OSSL_PROVIDER_load legacy");\n'
        '\tossl_provider_default = OSSL_PROVIDER_load(NULL, "legacy");\n'
        '\tSE_CRYPTO_TRACE_PTR("legacy provider result", ossl_provider_default);',
        "legacy provider load",
    ),
    (
        '\tossl_provider_legacy = OSSL_PROVIDER_load(NULL, "default");',
        '\tSE_CRYPTO_TRACE("Before OSSL_PROVIDER_load default");\n'
        '\tossl_provider_legacy = OSSL_PROVIDER_load(NULL, "default");\n'
        '\tSE_CRYPTO_TRACE_PTR("default provider result", ossl_provider_legacy);',
        "default provider load",
    ),
]

for old, new, label in replacements:
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected one anchor, found {count}")
    source = source.replace(old, new, 1)

old_oqs = """\tchar *oqs_provider_name = "oqsprovider";
\t#ifndef SKIP_OQS_PROVIDER
\t\t// Registers "oqsprovider" as a provider -- necessary because oqsprovider is built in now.
\t\tOSSL_PROVIDER_add_builtin(NULL, oqs_provider_name, oqs_provider_init); 
\t#endif
\tossl_provider_oqsprovider = OSSL_PROVIDER_load(NULL, oqs_provider_name);"""
new_oqs = """#ifdef SKIP_OQS_PROVIDER
\t// The Android POC deliberately excludes OQS: do not register OR load it.
\tossl_provider_oqsprovider = NULL;
\tSE_CRYPTO_TRACE("OQS provider registration and loading skipped by SKIP_OQS_PROVIDER");
#else
\tchar *oqs_provider_name = "oqsprovider";
\t// Registers "oqsprovider" as a provider -- necessary because oqsprovider is built in now.
\tOSSL_PROVIDER_add_builtin(NULL, oqs_provider_name, oqs_provider_init);
\tSE_CRYPTO_TRACE("Before OSSL_PROVIDER_load oqsprovider");
\tossl_provider_oqsprovider = OSSL_PROVIDER_load(NULL, oqs_provider_name);
\tSE_CRYPTO_TRACE_PTR("oqsprovider result", ossl_provider_oqsprovider);
#endif"""
if source.count(old_oqs) != 1:
    raise SystemExit(f"OQS provider block: expected one anchor, found {source.count(old_oqs)}")
source = source.replace(old_oqs, new_oqs, 1)

path.write_text(source, encoding="utf-8", newline="\n")
print("Added Android OpenSSL provider traces and made SKIP_OQS_PROVIDER skip provider loading.")
