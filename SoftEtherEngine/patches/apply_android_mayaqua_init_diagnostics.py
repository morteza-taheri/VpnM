#!/usr/bin/env python3
"""Inject Android logcat breadcrumbs into the pinned Mayaqua startup path.

Only the disposable upstream checkout in CI is modified.
"""
from pathlib import Path

path = Path.cwd() / "src/Mayaqua/Mayaqua.c"
source = path.read_text(encoding="utf-8")

def replace_in_function(body: str, old: str, new: str, label: str) -> str:
    count = body.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly one anchor in InitMayaqua, found {count}")
    return body.replace(old, new, 1)

include = '#include "Mayaqua.h"'
if source.count(include) != 1:
    raise SystemExit("Mayaqua include anchor is not unique")
source = source.replace(
    include,
    include + '''
#ifdef UNIX_ANDROID
#include <android/log.h>
#define SE_INIT_TRACE(s) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherInit", "%s", s)
#else
#define SE_INIT_TRACE(s) ((void)0)
#endif''',
    1,
)

start = source.find("void InitMayaqua(bool memcheck, bool debug, int argc, char **argv)")
end = source.find("// Release of Mayaqua library", start)
if start < 0 or end < 0:
    raise SystemExit("Could not isolate InitMayaqua function")
head, body, tail = source[:start], source[start:end], source[end:]

body = replace_in_function(
    body,
    "{\n\twchar_t tmp[MAX_PATH];",
    "{\n\tSE_INIT_TRACE(\"InitMayaqua: entered\");\n\twchar_t tmp[MAX_PATH];",
    "function entry",
)
anchors = [
    ("\n\tInitProcessCallOnce();", "\n\tInitProcessCallOnce();\n\tSE_INIT_TRACE(\"InitProcessCallOnce complete\");"),
    ("\n\tOSInit();", "\n\tOSInit();\n\tSE_INIT_TRACE(\"OSInit complete\");"),
    ("\n\tInitThreading();", "\n\tInitThreading();\n\tSE_INIT_TRACE(\"InitThreading complete\");"),
    ("\n\tSE_INIT_TRACE(\"InitThreading complete\");\n\tInitStringLibrary();", "\n\tSE_INIT_TRACE(\"InitThreading complete\");\n\tSE_INIT_TRACE(\"Before InitStringLibrary\");\n\tInitStringLibrary();\n\tSE_INIT_TRACE(\"After InitStringLibrary\");"),
    ("\n\tSetLocale(NULL);", "\n\tSE_INIT_TRACE(\"Before SetLocale\");\n\tSetLocale(NULL);\n\tSE_INIT_TRACE(\"After SetLocale\");"),
    ("\n\tInitCryptLibrary();", "\n\tSE_INIT_TRACE(\"Before InitCryptLibrary\");\n\tInitCryptLibrary();\n\tSE_INIT_TRACE(\"After InitCryptLibrary\");"),
    ("\n\tInitNetwork();", "\n\tInitNetwork();\n\tSE_INIT_TRACE(\"InitNetwork complete\");"),
    ("\n\tif (RsaCheckEx() == false)", "\n\tSE_INIT_TRACE(\"Before RsaCheckEx\");\n\tif (RsaCheckEx() == false)"),
    ("\n\tInitHamcore();", "\n\tInitHamcore();\n\tSE_INIT_TRACE(\"InitHamcore complete\");"),
    ("\n\tCheckUnixTempDir();", "\n\tCheckUnixTempDir();\n\tSE_INIT_TRACE(\"CheckUnixTempDir complete\");"),
    ("\n\tInitProbe();", "\n\tInitProbe();\n\tSE_INIT_TRACE(\"InitProbe complete\");"),
    ("\n\tLoadPrivateIPFile();", "\n\tLoadPrivateIPFile();\n\tSE_INIT_TRACE(\"LoadPrivateIPFile complete\");"),
]
for old, new in anchors:
    body = replace_in_function(body, old, new, old.strip())
body = replace_in_function(
    body,
    "\n\tSE_INIT_TRACE(\"LoadPrivateIPFile complete\");\n\n}",
    "\n\tSE_INIT_TRACE(\"LoadPrivateIPFile complete\");\n\tSE_INIT_TRACE(\"InitMayaqua: finished\");\n\n}",
    "function completion",
)
path.write_text(head + body + tail, encoding="utf-8", newline="\n")
print("Injected Android Mayaqua initialization logcat breadcrumbs.")
