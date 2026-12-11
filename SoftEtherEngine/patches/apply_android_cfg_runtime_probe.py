#!/usr/bin/env python3
"""Add focused runtime diagnostics and an account-load JNI probe.

Only the disposable pinned upstream checkout is modified by this patch.
The upstream CFG parser remains unchanged; diagnostics report the exact input
prefix when it cannot recover the required root folder.
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def replace_once(text: str, old: str, new: str, label: str) -> str:
    count = text.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return text.replace(old, new, 1)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()
    cpp = args.upstream.resolve() / "SoftEtherVPN-Android" / "app" / "src" / "main" / "cpp"
    cfg = cpp / "se_cfg.c"
    jni = cpp / "se_jni.c"
    if not cfg.is_file() or not jni.is_file():
        raise RuntimeError(f"official Android CFG/JNI sources not found under {cpp}")

    source = cfg.read_text(encoding="utf-8")
    source = replace_once(
        source,
        "#include <stdio.h>",
        "#include <stdio.h>\n#ifdef UNIX_ANDROID\n#include <android/log.h>\n#endif",
        "CFG Android log include",
    )
    source = replace_once(
        source,
        """\tconst char *p;

\tif (text == NULL || text[0] == 0)""",
        """\tconst char *p;
\tconst char *line_start;
\tconst char *scan;
\tchar *filtered;
\tUINT filtered_len = 0;

\tif (text == NULL || text[0] == 0)""",
        "CFG comment-filter declarations",
    )
    source = replace_once(
        source,
        """\tp = text;

\t// Skip the UTF-8 BOM which CfgFolderToBufEx writes in the banner
\tif (((UCHAR)p[0] == 0xEF) && ((UCHAR)p[1] == 0xBB) && ((UCHAR)p[2] == 0xBF))
\t{
\t\tp += 3;
\t}

\tb = NewBuf();
\tWriteBuf(b, (void *)p, StrLen(p));""",
        """\tp = text;

\t// Skip the UTF-8 BOM which CfgFolderToBufEx writes in the banner
\tif (((UCHAR)p[0] == 0xEF) && ((UCHAR)p[1] == 0xBB) && ((UCHAR)p[2] == 0xBF))
\t{
\t\tp += 3;
\t}

\t// CfgFolderToBufEx emits a human-readable '#' banner. The generic
\t// CfgReadNextTextBUF parser treats a bare '#' line as end-of-input,
\t// so remove comment and blank lines before passing text to it.
\tfiltered = ZeroMalloc(StrLen(p) + 1);
\twhile (*p != 0)
\t{
\t\tline_start = p;
\t\tscan = p;
\t\twhile (*p != 0 && *p != '\\n')
\t\t{
\t\t\tp++;
\t\t}
\t\tscan = line_start;
\t\twhile (scan < p && (*scan == ' ' || *scan == '\\t' || *scan == '\\r'))
\t\t{
\t\t\tscan++;
\t\t}
\t\tif (scan < p && *scan != '#')
\t\t{
\t\t\tUINT line_len = (UINT)(p - line_start);
\t\t\tmemcpy(filtered + filtered_len, line_start, line_len);
\t\t\tfiltered_len += line_len;
\t\t\tif (*p == '\\n')
\t\t\t{
\t\t\t\tfiltered[filtered_len++] = '\\n';
\t\t\t}
\t\t}
\t\tif (*p == '\\n')
\t\t{
\t\t\tp++;
\t\t}
\t}
\tb = NewBuf();
\tWriteBuf(b, filtered, filtered_len);
\tFree(filtered);""",
        "CFG banner/comment filtering",
    )
    source = replace_once(
        source,
        """root = CfgBufTextToFolder(b);

\tFreeBuf(b);""",
        """root = CfgBufTextToFolder(b);
#ifdef UNIX_ANDROID
\tif (root == NULL)
\t{
\t\t__android_log_print(ANDROID_LOG_ERROR, "VpnMSoftEtherCFG",
\t\t\t"CfgBufTextToFolder returned NULL; input_len=%u; prefix=[%.*s]",
\t\t\tStrLen(text), 512, text);
\t}
\telse
\t{
\t\t__android_log_print(ANDROID_LOG_INFO, "VpnMSoftEtherCFG",
\t\t\t"CFG parsed root=[%s]", root->Name);
\t}
#endif

\tFreeBuf(b);""",
        "CFG parser diagnostic",
    )
    cfg.write_text(source, encoding="utf-8", newline="")

    source = jni.read_text(encoding="utf-8")
    anchor = """JNIEXPORT jstring JNICALL
Java_org_softether_android_SeNative_nativeCfgCompose"""
    addition = """JNIEXPORT jboolean JNICALL
Java_org_softether_android_SeNative_nativeCfgLoadAccount(JNIEnv *env, jobject thiz, jstring cfg_j)
{
\tchar *text = SeGetStr(env, cfg_j);
\tACCOUNT *account = NULL;
\tSE_NETCFG netcfg;
\tbool loaded = SeCfgLoadAccount(text, &account, &netcfg);

\tif (account != NULL)
\t{
\t\tCiFreeAccount(account);
\t}

\tFree(text);
\treturn loaded ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_org_softether_android_SeNative_nativeCfgCompose"""
    source = replace_once(source, anchor, addition, "native account-load JNI insertion")
    jni.write_text(source, encoding="utf-8", newline="")
    print("Added Android CFG parse diagnostics and SeCfgLoadAccount JNI probe.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
