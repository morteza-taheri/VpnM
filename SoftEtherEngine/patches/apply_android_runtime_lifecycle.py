#!/usr/bin/env python3
"""Make split Mayaqua/Cedar initialization safely releasable at every boundary.

Applied only to the disposable pinned upstream checkout used by CI.
"""
from __future__ import annotations

import argparse
import pathlib
import sys


def replace_once(source: str, old: str, new: str, label: str) -> str:
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected exactly one anchor, found {count}")
    return source.replace(old, new, 1)


def patch_source(source: str) -> str:
    source = replace_once(
        source,
        "static CEDAR *cedar = NULL;",
        "static CEDAR *cedar = NULL;\n"
        "static bool g_mayaqua_initialized = false;\n"
        "static bool g_cedar_initialized = false;",
        "runtime initialization state",
    )
    source = replace_once(
        source,
        """\t(void)env; (void)thiz;
\tif (cedar != NULL) return;
\tDebug("init-step: begin Mayaqua");""",
        """\t(void)env; (void)thiz;
\tif (g_mayaqua_initialized) return;
\tDebug("init-step: begin Mayaqua");""",
        "Mayaqua idempotent initialization guard",
    )
    source = replace_once(
        source,
        """\tInitMayaqua(false, false, 1, argv);
#endif
\tDebug("init-step: Mayaqua complete");""",
        """\tInitMayaqua(false, false, 1, argv);
#endif
\tg_mayaqua_initialized = true;
\tDebug("init-step: Mayaqua complete");""",
        "Mayaqua initialized state",
    )
    source = replace_once(
        source,
        """\t(void)env; (void)thiz;
\tDebug("init-step: begin Cedar");
\tInitCedar();
\tDebug("init-step: Cedar complete");""",
        """\t(void)env; (void)thiz;
\tif (!g_mayaqua_initialized || g_cedar_initialized) return;
\tDebug("init-step: begin Cedar");
\tInitCedar();
\tg_cedar_initialized = true;
\tDebug("init-step: Cedar complete");""",
        "Cedar initialization guard and state",
    )
    source = replace_once(
        source,
        """\t(void)env; (void)thiz;
\tDebug("init-step: begin NewCedar");
\tcedar = NewCedar(NULL, NULL);
\tDebug("init-step: NewCedar complete");""",
        """\t(void)env; (void)thiz;
\tif (!g_cedar_initialized || cedar != NULL) return;
\tDebug("init-step: begin NewCedar");
\tcedar = NewCedar(NULL, NULL);
\tDebug("init-step: NewCedar complete");""",
        "NewCedar initialization guard",
    )
    source = replace_once(
        source,
        """\tif (cedar == NULL)
\t{
\t\treturn;
\t}

\tReleaseCedar(cedar);
\tcedar = NULL;

\tFreeCedar();
\tFreeMayaqua();""",
        """\tif (cedar != NULL)
\t{
\t\tReleaseCedar(cedar);
\t\tcedar = NULL;
\t}

\t// InitMayaqua and InitCedar are separate JNI calls. A failure between
\t// them must still unwind every successfully initialized subsystem.
\tif (g_cedar_initialized)
\t{
\t\tFreeCedar();
\t\tg_cedar_initialized = false;
\t}
\tif (g_mayaqua_initialized)
\t{
\t\tFreeMayaqua();
\t\tg_mayaqua_initialized = false;
\t}""",
        "partial initialization teardown",
    )
    return source


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--upstream", required=True, type=pathlib.Path)
    args = parser.parse_args()
    jni = (args.upstream.resolve() / "SoftEtherVPN-Android" /
           "app" / "src" / "main" / "cpp" / "se_jni.c")
    if not jni.is_file():
        raise RuntimeError(f"official Android JNI source not found: {jni}")
    source = jni.read_text(encoding="utf-8")
    jni.write_text(patch_source(source), encoding="utf-8", newline="")
    print("Applied idempotent partial Mayaqua/Cedar initialization cleanup.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
