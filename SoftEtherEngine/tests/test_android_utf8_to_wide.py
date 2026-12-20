#!/usr/bin/env python3
"""Compile and exercise the exact AndroidUtf8ToWide implementation in the patch."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
patch = ROOT / "SoftEtherEngine/patches/apply_android_api24_compat.py"
source = patch.read_text(encoding="utf-8")
match = re.search(r'android_decoder = r"""(.*?)"""', source, re.S)
if not match:
    raise SystemExit("Could not extract AndroidUtf8ToWide from compatibility patch")

function = match.group(1)
compiler = shutil.which("cc") or shutil.which("clang") or shutil.which("gcc")
if not compiler:
    raise SystemExit("A host C compiler (cc/clang/gcc) is required")

harness = r"""
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <wchar.h>

typedef unsigned char UCHAR;
typedef unsigned int UINT;
""" + function + r"""
static void expect(const char *input, const uint32_t *expected, UINT expected_count)
{
    wchar_t wide[32];
    UINT count = AndroidUtf8ToWide(wide, sizeof(wide), (char *)input);
    assert(count == expected_count);
    for (UINT i = 0; i < count; ++i)
        assert((uint32_t)wide[i] == expected[i]);
    assert(wide[count] == 0);
}

int main(void)
{
    static const uint32_t ascii[] = { 'V', 'p', 'n', 'M' };
    static const uint32_t latin[] = { 0x00E9 };
    static const uint32_t japanese[] = { 0x65E5, 0x672C };
    static const uint32_t supplementary[] = { 0x1F512 };
    static const char overlong[] = { (char)0xC0, (char)0xAF, 0 };
    static const char surrogate[] = { (char)0xED, (char)0xA0, (char)0x80, 0 };
    static const char out_of_range[] = { (char)0xF4, (char)0x90, (char)0x80, (char)0x80, 0 };
    static const char truncated[] = { (char)0xE2, (char)0x82, 0 };
    static const uint32_t two_replacements[] = { 0xFFFD, 0xFFFD };
    static const uint32_t three_replacements[] = { 0xFFFD, 0xFFFD, 0xFFFD };
    static const uint32_t four_replacements[] = { 0xFFFD, 0xFFFD, 0xFFFD, 0xFFFD };
    wchar_t tiny[2] = { 0x5555, 0x5555 };
    wchar_t one[1] = { 0x5555 };
    wchar_t zero_capacity[1] = { 0x5555 };

    _Static_assert(sizeof(wchar_t) == sizeof(uint32_t), "Android wchar_t must be UTF-32");

    expect("VpnM", ascii, 4);
    expect("\xC3\xA9", latin, 1);
    expect("\xE6\x97\xA5\xE6\x9C\xAC", japanese, 2);
    expect("\xF0\x9F\x94\x92", supplementary, 1);
    expect(overlong, two_replacements, 2);
    expect(surrogate, three_replacements, 3);
    expect(out_of_range, four_replacements, 4);
    expect(truncated, two_replacements, 2);

    assert(AndroidUtf8ToWide(tiny, sizeof(tiny), "AB") == 1);
    assert(tiny[0] == L'A' && tiny[1] == 0);
    /* size is bytes, not wchar_t elements: one wchar slot cannot hold data plus NUL. */
    assert(AndroidUtf8ToWide(tiny, sizeof(wchar_t), "A") == 0);
    assert(tiny[0] == 0);
    assert(AndroidUtf8ToWide(one, sizeof(one), "A") == 0);
    assert(one[0] == 0);

    /* NULL destination is the unbounded size-query path used by SoftEther. */
    assert(AndroidUtf8ToWide(NULL, 0, "abc") == 3);

    /* A non-NULL zero-capacity destination is not treated as an unbounded buffer. */
    assert(AndroidUtf8ToWide(zero_capacity, 0, "A") == 0);
    assert(zero_capacity[0] == 0x5555);
    assert(AndroidUtf8ToWide(tiny, sizeof(tiny), NULL) == 0);

    puts("AndroidUtf8ToWide validation and boundary tests passed");
    return 0;
}
"""
with tempfile.TemporaryDirectory() as tmp:
    c_file = Path(tmp) / "test_android_utf8_to_wide.c"
    exe = Path(tmp) / "test_android_utf8_to_wide"
    c_file.write_text(harness, encoding="utf-8")
    subprocess.run([compiler, "-std=c11", "-Wall", "-Wextra", "-Werror", str(c_file), "-o", str(exe)], check=True)
    subprocess.run([str(exe)], check=True)
