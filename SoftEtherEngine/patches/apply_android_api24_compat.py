#!/usr/bin/env python3
"""Apply VpnM's isolated Android API 24 UTF-8 compatibility patch to a pinned SoftEther checkout.

This script edits the Android UTF-8 path in Internat.c/Internat.h and corrects the
OpenSSL symbol-check library order in src/Mayaqua/CMakeLists.txt.
It must be run from the official SoftEther repository root.
"""
from pathlib import Path

ROOT = Path.cwd()


def replace_once(path: Path, old: str, new: str, label: str) -> None:
    source = path.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected one {label} marker, found {count}")
    path.write_text(source.replace(old, new), encoding="utf-8", newline="\n")


c = ROOT / "src/Mayaqua/Internat.c"
h = ROOT / "src/Mayaqua/Internat.h"

replace_once(
    c,
    "#ifdef OS_UNIX\n#include <iconv.h>\n#endif",
    "#if defined(OS_UNIX) && !defined(__ANDROID__)\n#include <iconv.h>\n#endif",
    "iconv include guard",
)

replace_once(
    c,
    "extern LOCK *token_lock;\nstatic char charset[MAX_SIZE] = \"EUCJP\";\n"
    "static LOCK *iconv_lock = NULL;\nvoid *iconv_cache_wide_to_str = 0;\n"
    "void *iconv_cache_str_to_wide = 0;",
    "extern LOCK *token_lock;\n#ifndef __ANDROID__\n"
    "static char charset[MAX_SIZE] = \"EUCJP\";\n"
    "static LOCK *iconv_lock = NULL;\nvoid *iconv_cache_wide_to_str = 0;\n"
    "void *iconv_cache_str_to_wide = 0;\n#endif",
    "iconv globals guard",
)

replace_once(
    c,
    "void InitInternational()\n{\n#ifdef\tOS_UNIX\n\tvoid *d;",
    "void InitInternational()\n{\n#ifdef\tOS_UNIX\n#ifndef __ANDROID__\n\tvoid *d;",
    "Android iconv initialization guard start",
)
replace_once(
    c,
    "\ticonv_cache_str_to_wide = IconvStrToWideInternal();\n#endif\t// OS_UNIX",
    "\ticonv_cache_str_to_wide = IconvStrToWideInternal();\n"
    "#endif\t// !__ANDROID__\n#endif\t// OS_UNIX",
    "Android iconv initialization guard end",
)

android_decoder_original = "#ifdef\t__ANDROID__\nUINT AndroidUtf8ToWide(wchar_t *dst, UINT size, char *src)\n{\n\tUINT i = 0, o = 0;\n\t// Validate arguments\n\tif (src == NULL)\n\t{\n\t\treturn 0;\n\t}\n\twhile (src[i] != 0 && (dst == NULL || o + 1 < size))\n\t{\n\t\tUCHAR b;\n\t\twchar_t c;\n\t\tUINT cp, extra, j;\n\n\t\tb = (UCHAR)src[i];\n\n\t\tif (b < 0x80)\n\t\t{\n\t\t\tif (dst != NULL)\n\t\t\t{\n\t\t\t\tdst[o] = b;\n\t\t\t}\n\t\t\to++;\n\t\t\ti++;\n\t\t\tcontinue;\n\t\t}\n\n\t\tif ((b & 0xE0) == 0xC0)\n\t\t{\n\t\t\tcp = b & 0x1F;\n\t\t\textra = 1;\n\t\t}\n\t\telse if ((b & 0xF0) == 0xE0)\n\t\t{\n\t\t\tcp = b & 0x0F;\n\t\t\textra = 2;\n\t\t}\n\t\telse if ((b & 0xF8) == 0xF0)\n\t\t{\n\t\t\tcp = b & 0x07;\n\t\t\textra = 3;\n\t\t}\n\t\telse\n\t\t{\n\t\t\tif (dst != NULL)\n\t\t\t{\n\t\t\t\tdst[o] = 0xFFFD;\n\t\t\t}\n\t\t\to++;\n\t\t\ti++;\n\t\t\tcontinue;\n\t\t}\n\n\t\tfor (j = 1;j <= extra;j++)\n\t\t{\n\t\t\tUCHAR cc;\n\t\t\tcc = (UCHAR)src[i + j];\n\t\t\tif ((cc & 0xC0) != 0x80)\n\t\t\t{\n\t\t\t\tbreak;\n\t\t\t}\n\t\t\tcp = (cp << 6) | (cc & 0x3F);\n\t\t}\n\n\t\tif (j <= extra)\n\t\t{\n\t\t\tif (dst != NULL)\n\t\t\t{\n\t\t\t\tdst[o] = 0xFFFD;\n\t\t\t}\n\t\t\to++;\n\t\t\ti++;\n\t\t\tcontinue;\n\t\t}\n\n\t\tif (dst != NULL)\n\t\t{\n\t\t\tdst[o] = (wchar_t)cp;\n\t\t}\n\t\to++;\n\t\ti += extra + 1;\n\t}\n\tif (dst != NULL)\n\t{\n\t\tdst[o] = 0;\n\t}\n\treturn o;\n}\n#endif\t// __ANDROID__"
android_decoder = r"""UINT AndroidUtf8ToWide(wchar_t *dst, UINT size, char *src)
{
	UINT i = 0, o = 0;

	if (src == NULL)
	{
		return 0;
	}

	while (src[i] != 0)
	{
		UCHAR b0 = (UCHAR)src[i];
		UINT cp = 0xFFFD;
		UINT consumed = 1;

		if (b0 < 0x80)
		{
			cp = b0;
		}
		else if (b0 >= 0xC2 && b0 <= 0xDF &&
			src[i + 1] != 0 &&
			(((UCHAR)src[i + 1] & 0xC0) == 0x80))
		{
			cp = ((UINT)(b0 & 0x1F) << 6) |
				((UINT)((UCHAR)src[i + 1] & 0x3F));
			consumed = 2;
		}
		else if (b0 >= 0xE0 && b0 <= 0xEF &&
			src[i + 1] != 0 && src[i + 2] != 0)
		{
			UCHAR b1 = (UCHAR)src[i + 1];
			UCHAR b2 = (UCHAR)src[i + 2];

			if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 &&
				!(b0 == 0xE0 && b1 < 0xA0) &&
				!(b0 == 0xED && b1 >= 0xA0))
			{
				cp = ((UINT)(b0 & 0x0F) << 12) |
					((UINT)(b1 & 0x3F) << 6) |
					((UINT)(b2 & 0x3F));
				consumed = 3;
			}
		}
		else if (b0 >= 0xF0 && b0 <= 0xF4 &&
			src[i + 1] != 0 && src[i + 2] != 0 && src[i + 3] != 0)
		{
			UCHAR b1 = (UCHAR)src[i + 1];
			UCHAR b2 = (UCHAR)src[i + 2];
			UCHAR b3 = (UCHAR)src[i + 3];

			if ((b1 & 0xC0) == 0x80 && (b2 & 0xC0) == 0x80 &&
				(b3 & 0xC0) == 0x80 &&
				!(b0 == 0xF0 && b1 < 0x90) &&
				!(b0 == 0xF4 && b1 > 0x8F))
			{
				cp = ((UINT)(b0 & 0x07) << 18) |
					((UINT)(b1 & 0x3F) << 12) |
					((UINT)(b2 & 0x3F) << 6) |
					((UINT)(b3 & 0x3F));
				consumed = 4;
			}
		}

		// size includes the terminating NUL. A NULL destination is the
		// size-query path used by UnixCalcStrToUni and is intentionally unbounded.
		if (dst != NULL)
		{
			if (size == 0 || o >= size - 1)
			{
				break;
			}
			dst[o] = (wchar_t)cp;
		}

		o++;
		i += consumed;
	}

	if (dst != NULL && size > 0)
	{
		dst[o] = 0;
	}

	return o;
}"""
android_encoder = r"""
// Convert Android's UTF-32 wchar_t values to UTF-8 without Bionic iconv().
// Bionic only exposes iconv() from API 28, while VpnM supports API 24.
// Invalid Unicode scalar values become U+FFFD; truncation never emits a
// partial UTF-8 sequence. The destination is NUL-terminated when size > 0.
static UINT AndroidWideToUtf8(char *dst, UINT size, wchar_t *src)
{
	UINT i = 0, o = 0;

	if (dst == NULL || src == NULL)
	{
		return 0;
	}

	// SoftEther's string helpers define size == 0 as an unbounded destination.
	// Format(..., 0, ...) relies on that contract (notably CfgAddDeclare).
	// Keep the same sentinel used by StrCpy/StrCat rather than treating it as
	// a zero-capacity buffer, which would silently omit CFG declaration lines.
	if (size == 0)
	{
		size = 0x7fffffff;
	}

	// Small buffers are valid: size includes the trailing NUL byte.
	// For example, size == 3 can hold two ASCII bytes plus '\\0'.
	// The per-code-point capacity check below reserves the terminator and
	// prevents partial UTF-8 sequences, so no arbitrary minimum is needed.
	while (src[i] != 0)
	{
		UINT cp = (UINT)src[i];
		UINT n;

		if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF))
		{
			cp = 0xFFFD;
		}

		if (cp <= 0x7F)
		{
			n = 1;
		}
		else if (cp <= 0x7FF)
		{
			n = 2;
		}
		else if (cp <= 0xFFFF)
		{
			n = 3;
		}
		else
		{
			n = 4;
		}

		// Reserve one byte for the terminating NUL.
		if (n >= size - o)
		{
			break;
		}

		if (n == 1)
		{
			dst[o++] = (char)cp;
		}
		else if (n == 2)
		{
			dst[o++] = (char)(0xC0 | (cp >> 6));
			dst[o++] = (char)(0x80 | (cp & 0x3F));
		}
		else if (n == 3)
		{
			dst[o++] = (char)(0xE0 | (cp >> 12));
			dst[o++] = (char)(0x80 | ((cp >> 6) & 0x3F));
			dst[o++] = (char)(0x80 | (cp & 0x3F));
		}
		else
		{
			dst[o++] = (char)(0xF0 | (cp >> 18));
			dst[o++] = (char)(0x80 | ((cp >> 12) & 0x3F));
			dst[o++] = (char)(0x80 | ((cp >> 6) & 0x3F));
			dst[o++] = (char)(0x80 | (cp & 0x3F));
		}

		i++;
	}

	dst[o] = 0;
	return o;
}
"""
android_decoder_block = "#ifdef\\t__ANDROID__\\n" + android_decoder + "\\n#endif\\t// __ANDROID__"
replace_once(
    c,
    android_decoder_original,
    android_decoder_block,
    "Android UTF-8 decoder",
)
replace_once(
    c,
    android_decoder_block,
    android_decoder_block + "\\n" + android_encoder + "\\n",
    "Android UTF-8 encoder insertion point",
)

replace_once(
    c,
    "#ifdef\t__ANDROID__\n\treturn AndroidUtf8ToWide(s, size, str);\n"
    "#endif\t// __ANDROID__",
    "#ifdef\t__ANDROID__\n\treturn AndroidUtf8ToWide(s, size, str);\n#else",
    "Android UTF-8 decoder branch",
)
replace_once(
    c,
    "\treturn UniStrLen(s);\n}\n\n// Calculate the size when the Unicode converted to string",
    "\treturn UniStrLen(s);\n#endif\t// __ANDROID__\n}\n\n"
    "// Calculate the size when the Unicode converted to string",
    "Android UTF-8 decoder branch end",
)

replace_once(
    c,
    "\t// Convert a wchar_t string to sequence of 2-bytes first\n\ttmp = WideToUtf16(s);",
    "#ifdef\t__ANDROID__\n\treturn AndroidWideToUtf8(str, size, s);\n#else\n"
    "\t// Convert a wchar_t string to sequence of 2-bytes first\n\ttmp = WideToUtf16(s);",
    "Android UTF-8 encoder branch",
)
replace_once(
    c,
    "\treturn StrLen(str);\n}\n\n// Converted the whcar_t to char",
    "\treturn StrLen(str);\n#endif\t// __ANDROID__\n}\n\n"
    "#ifndef __ANDROID__\n// Converted the whcar_t to char",
    "Android UTF-8 encoder branch end",
)
replace_once(
    c,
    "\treturn 0;\n}\n\n// Get the character set that is currently used from the environment variable",
    "\treturn 0;\n}\n#endif\t// !__ANDROID__\n\n"
    "// Get the character set that is currently used from the environment variable",
    "iconv helper guard end",
)

replace_once(
    h,
    "void *IconvWideToStr();\nvoid *IconvStrToWide();\nint IconvFree(void *d);\n"
    "void *IconvWideToStrInternal();\nvoid *IconvStrToWideInternal();\n"
    "int IconvFreeInternal(void *d);",
    "#ifndef __ANDROID__\n"
    "void *IconvWideToStr();\nvoid *IconvStrToWide();\nint IconvFree(void *d);\n"
    "void *IconvWideToStrInternal();\nvoid *IconvStrToWideInternal();\n"
    "int IconvFreeInternal(void *d);\n#endif\t// !__ANDROID__",
    "iconv declarations guard",
)


cmake = ROOT / "src/Mayaqua/CMakeLists.txt"
replace_once(
    cmake,
    'set(CMAKE_REQUIRED_LIBRARIES OpenSSL::Crypto)\n'
    'set(CMAKE_REQUIRED_LIBRARIES OpenSSL::SSL)\n'
    '\n'
    'check_symbol_exists(EVP_PKEY_get_raw_public_key "openssl/evp.h" HAVE_EVP_PKEY_GET_RAW_PUBLIC_KEY)\n'
    'check_symbol_exists(SSL_CTX_set_num_tickets "openssl/ssl.h" HAVE_SSL_CTX_SET_NUM_TICKETS)',
    'set(CMAKE_REQUIRED_LIBRARIES OpenSSL::Crypto)\n'
    'check_symbol_exists(EVP_PKEY_get_raw_public_key "openssl/evp.h" HAVE_EVP_PKEY_GET_RAW_PUBLIC_KEY)\n'
    'set(CMAKE_REQUIRED_LIBRARIES OpenSSL::SSL)\n'
    'check_symbol_exists(SSL_CTX_set_num_tickets "openssl/ssl.h" HAVE_SSL_CTX_SET_NUM_TICKETS)',
    "OpenSSL symbol-check library ordering",
)


def validate_preprocessor_balance(path: Path) -> None:
    # Upstream SoftEther uses both spaces and tabs between '#' and the
    # directive (for example, "#ifdef\tOS_WIN32"). Parse the directive token
    # independently of that whitespace; startswith("#ifdef ") misses tabs and
    # incorrectly reports a later, perfectly valid #else/#endif as orphaned.
    import re

    stack = []
    directive_re = re.compile(r"^#\\s*(if|ifdef|ifndef|elif|else|endif)\\b(.*)$")
    for line_number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        match = directive_re.match(line.lstrip())
        if match is None:
            continue
        directive, tail = match.groups()
        if directive in ("if", "ifdef", "ifndef"):
            stack.append((line_number, directive + tail))
        elif directive == "endif":
            if not stack:
                raise SystemExit(f"{path}:{line_number}: unmatched #endif")
            stack.pop()
        elif not stack:
            raise SystemExit(f"{path}:{line_number}: #{directive} without matching #if")
    if stack:
        line_number, directive = stack[-1]
        raise SystemExit(f"{path}:{line_number}: unclosed conditional directive: #{directive}")


validate_preprocessor_balance(c)
validate_preprocessor_balance(h)

print("Applied Android API 24 UTF-8 and OpenSSL CMake probe compatibility patches")
