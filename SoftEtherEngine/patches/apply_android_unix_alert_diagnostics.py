#!/usr/bin/env python3
"""Route SoftEther's UnixAlert messages to Android Logcat in the isolated Android build."""
from pathlib import Path

path = Path.cwd() / "src/Mayaqua/Unix.c"
source = path.read_text(encoding="utf-8")

include_anchor = '#include "Unix.h"'
include_block = '''#include "Unix.h"

#ifdef UNIX_ANDROID
#include <android/log.h>
#endif'''
if source.count(include_anchor) != 1:
    raise SystemExit("Unix.h include anchor is not unique")
if "#include <android/log.h>" not in source:
    source = source.replace(include_anchor, include_block, 1)

function_anchor = '''\tprintf(tag, caption, msg);
}'''
function_replacement = '''#ifdef UNIX_ANDROID
\t// Keep SoftEther's existing stdout behavior while making native alerts
\t// visible in Android diagnostics. Alert text is truncated to avoid
\t// unbounded log entries; do not change the upstream exit/error semantics.
\t__android_log_print(ANDROID_LOG_ERROR, "VpnMSoftEtherAlert",
\t\t"caption=%.160s message=%.768s", caption, msg);
#endif
\tprintf(tag, caption, msg);
}'''
if source.count(function_anchor) != 1:
    raise SystemExit("UnixAlert printf anchor is not unique")
if "VpnMSoftEtherAlert" not in source:
    source = source.replace(function_anchor, function_replacement, 1)

path.write_text(source, encoding="utf-8", newline="\n")
print("Injected Android Logcat reporting for SoftEther UnixAlert.")
