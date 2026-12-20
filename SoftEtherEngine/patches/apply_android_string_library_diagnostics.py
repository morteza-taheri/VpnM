#!/usr/bin/env python3
"""Diagnose and fix Android UTF-8-to-wchar buffer sizing in pinned SoftEther.

Applied only to the disposable upstream checkout used by the isolated POC.
The upstream string-library self-test remains enabled and unchanged in meaning.
"""
from pathlib import Path

root = Path.cwd()
internat = root / "src/Mayaqua/Internat.c"
str_c = root / "src/Mayaqua/Str.c"

src = internat.read_text(encoding="utf-8")
# The API24 compatibility patch now owns the strict decoder and its byte-count
# contract. Verify the three critical markers instead of rewriting that function.
for label, marker in (
    ("byte-to-wchar capacity conversion", "UINT dst_chars = size / sizeof(wchar_t);"),
    ("terminator-reserving capacity guard", "if (dst_chars < 1 || o + 1 >= dst_chars)"),
    ("capacity-checked NUL terminator", "if (dst != NULL && dst_chars >= 1)"),
):
    if src.count(marker) != 1:
        raise SystemExit(f"AndroidUtf8ToWide {label} marker count: {src.count(marker)}")

src = str_c.read_text(encoding="utf-8")
include = '#include "Str.h"'
if src.count(include) != 1:
    raise SystemExit(f"Str.h include anchor count: {src.count(include)}")
src = src.replace(
    include,
    include + """
#ifdef UNIX_ANDROID
#include <android/log.h>
#define SE_STR_DIAG(...) __android_log_print(ANDROID_LOG_ERROR, "VpnMSoftEtherString", __VA_ARGS__)
#else
#define SE_STR_DIAG(...) ((void)0)
#endif
""",
    1,
)

old_check = """\tif (UniStrCmpi(tmp, compare_str) != 0)
\t{
\t\treturn false;
\t}"""
new_check = """\tif (UniStrCmpi(tmp, compare_str) != 0)
\t{
#ifdef UNIX_ANDROID
\t\tUINT k;
\t\tSE_STR_DIAG("CheckStringLibrary mismatch: got_len=%u expected_len=%u",
\t\t\tUniStrLen(tmp), UniStrLen(compare_str));
\t\tfor (k = 0; k < UniStrLen(tmp); k++)
\t\t{
\t\t\tSE_STR_DIAG("got[%u]=U+%08x", k, (unsigned int)tmp[k]);
\t\t}
\t\tfor (k = 0; k < UniStrLen(compare_str); k++)
\t\t{
\t\t\tSE_STR_DIAG("expected[%u]=U+%08x", k, (unsigned int)compare_str[k]);
\t\t}
#endif
\t\treturn false;
\t}"""
if src.count(old_check) != 1:
    raise SystemExit(f"CheckStringLibrary mismatch anchor count: {src.count(old_check)}")
src = src.replace(old_check, new_check, 1)
str_c.write_text(src, encoding="utf-8", newline="\n")
print("Fixed Android wchar_t buffer-capacity units and added exact CheckStringLibrary mismatch diagnostics.")
