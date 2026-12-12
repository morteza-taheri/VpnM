#!/usr/bin/env python3
"""Compile and exercise the exact AndroidWideToUtf8 implementation in the patch."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
patch = ROOT / "SoftEtherEngine/patches/apply_android_api24_compat.py"
source = patch.read_text(encoding="utf-8")
match = re.search(r'android_encoder = r"""(.*?)"""', source, re.S)
if not match:
    raise SystemExit("Could not extract AndroidWideToUtf8 from compatibility patch")

function = match.group(1)
compiler = shutil.which("cc") or shutil.which("clang") or shutil.which("gcc")
if not compiler:
    raise SystemExit("A host C compiler (cc/clang/gcc) is required")

harness = r"""
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <wchar.h>
typedef uint32_t UINT;
""" + function + r"""
static void expect(const wchar_t *src, UINT cap, const char *want, UINT want_len)
{
    char out[16];
    UINT n;
    for (unsigned i = 0; i < sizeof(out); ++i) out[i] = (char)0x55;
    n = AndroidWideToUtf8(out, cap, (wchar_t *)src);
    assert(n == want_len);
    assert(out[n] == '\0');
    assert(n == 0 || __builtin_memcmp(out, want, n) == 0);
}
int main(void)
{
    /* Capacities 1..5 include the trailing NUL and must never be overrun. */
    expect(L"%u", 1, "", 0);
    expect(L"%u", 2, "%", 1);
    expect(L"%u", 3, "%u", 2);
    expect(L"ABC", 4, "ABC", 3);
    expect(L"ABCD", 5, "ABCD", 4);

    /* UTF-8 truncation must stop before a partial multi-byte code point. */
    expect(L"A\u20ac", 4, "A", 1);
    expect(L"A\u20ac", 5, "A\xe2\x82\xac", 4);
    expect(L"\u20ac", 4, "\xe2\x82\xac", 3);

    /* Invalid Unicode scalar values are replaced, not emitted as malformed UTF-8. */
    expect((wchar_t[]){0xD800, 0}, 4, "\xef\xbf\xbd", 3);

    /* SoftEther's size==0 sentinel remains supported. */
    {
        char out[8] = {0};
        assert(AndroidWideToUtf8(out, 0, L"%u") == 2);
        assert(__builtin_memcmp(out, "%u", 3) == 0);
    }
    puts("AndroidWideToUtf8 boundary tests passed");
    return 0;
}
"""
with tempfile.TemporaryDirectory() as tmp:
    c_file = Path(tmp) / "test_android_wide_to_utf8.c"
    exe = Path(tmp) / "test_android_wide_to_utf8"
    c_file.write_text(harness, encoding="utf-8")
    subprocess.run([compiler, "-std=c11", "-Wall", "-Wextra", "-Werror", str(c_file), "-o", str(exe)], check=True)
    subprocess.run([str(exe)], check=True)
