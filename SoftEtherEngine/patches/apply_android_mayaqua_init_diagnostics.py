#!/usr/bin/env python3
"""Inject Android logcat breadcrumbs into the pinned Mayaqua startup path.

This is diagnostic-only and patches the disposable upstream checkout in CI.
"""
from pathlib import Path

root = Path.cwd()
path = root / "src/Mayaqua/Mayaqua.c"
source = path.read_text(encoding="utf-8")

def once(old: str, new: str, label: str) -> None:
    global source
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly one anchor, found {count}")
    source = source.replace(old, new, 1)

once('#include "Mayaqua.h"', '#include "Mayaqua.h"\n#ifdef UNIX_ANDROID\n#include <android/log.h>\n#define SE_INIT_TRACE(s) __android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherInit", "%s", s)\n#else\n#define SE_INIT_TRACE(s) ((void)0)\n#endif', "Android trace macro")
once('void InitMayaqua(bool memcheck, bool debug, int argc, char **argv)\n{\n\twchar_t tmp[MAX_PATH];', 'void InitMayaqua(bool memcheck, bool debug, int argc, char **argv)\n{\n\tSE_INIT_TRACE("InitMayaqua: entered");\n\twchar_t tmp[MAX_PATH];', "function entry")
anchors = [
('InitProcessCallOnce();', 'InitProcessCallOnce();\n\tSE_INIT_TRACE("InitProcessCallOnce complete");'),
('OSInit();', 'OSInit();\n\tSE_INIT_TRACE("OSInit complete");'),
('InitThreading();', 'InitThreading();\n\tSE_INIT_TRACE("InitThreading complete");'),
('InitCryptLibrary();', 'InitCryptLibrary();\n\tSE_INIT_TRACE("InitCryptLibrary complete");'),
('InitNetwork();', 'InitNetwork();\n\tSE_INIT_TRACE("InitNetwork complete");'),
('if (RsaCheckEx() == false)', 'SE_INIT_TRACE("Before RsaCheckEx");\n\tif (RsaCheckEx() == false)'),
('InitHamcore();', 'InitHamcore();\n\tSE_INIT_TRACE("InitHamcore complete");'),
('CheckUnixTempDir();', 'CheckUnixTempDir();\n\tSE_INIT_TRACE("CheckUnixTempDir complete");'),
('InitProbe();', 'InitProbe();\n\tSE_INIT_TRACE("InitProbe complete");'),
('LoadPrivateIPFile();', 'LoadPrivateIPFile();\n\tSE_INIT_TRACE("LoadPrivateIPFile complete");'),
]
for old,new in anchors:
    once(old,new,old)
once('if (RsaCheckEx() == false)\n\t{', 'if (RsaCheckEx() == false)\n\t{', "RSA check guard")
# Mark successful completion immediately before function close, anchored by final call.
once('LoadPrivateIPFile();\n\tSE_INIT_TRACE("LoadPrivateIPFile complete");\n\n}', 'LoadPrivateIPFile();\n\tSE_INIT_TRACE("LoadPrivateIPFile complete");\n\tSE_INIT_TRACE("InitMayaqua: finished");\n\n}', "function completion")
path.write_text(source, encoding="utf-8", newline="\n")
print("Injected Android Mayaqua initialization logcat breadcrumbs.")
