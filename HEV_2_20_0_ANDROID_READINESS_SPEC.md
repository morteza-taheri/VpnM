# Hev 2.20.0 Android JNI readiness implementation specification

**Status:** design/specification only; not an applied upstream patch.

Pinned upstream source:
- `src/hev-jni.c`
- `src/hev-main.c`
- `android/hev/htproxy/TProxyService.java`

## Verified current behavior

In upstream 2.20.0, `native_start_service()` sets `is_running=1` before `pthread_create()`. `thread_handler()` discards the return value of `hev_socks5_tunnel_main()` and clears `is_running` only when that call returns. The Java API exposes only `TProxyIsRunning()`. This flag is a worker-liveness indicator, not a tunnel-readiness indicator.

The core startup sequence in `hev-main.c` is:
1. Parse config in `hev_socks5_tunnel_main_from_file()`.
2. Initialize logger/task system and lwIP.
3. Call `hev_socks5_tunnel_init(tun_fd)`.
4. Enter `hev_socks5_tunnel_run()`.

The earliest defensible READY boundary is after step 3 succeeds and immediately before step 4.

## JNI API contract

Keep `TProxyIsRunning()` unchanged for compatibility. Add:

```java
public static native int TProxyGetState();
public static native int TProxyGetLastError();
```

State values:
- `0 STOPPED`
- `1 STARTING`
- `2 READY`
- `3 STOPPING`
- `4 FAILED`

`TProxyGetLastError()` returns the native result/error code; zero means no recorded error.

## Required native changes

### `src/hev-main.c`

Under `#ifdef ANDROID`, declare an Android JNI hook implemented by `hev-jni.c`. Invoke it only after `hev_socks5_tunnel_init(tun_fd)` returns success and before `hev_socks5_tunnel_run()`.

The hook must use compare-and-exchange from STARTING to READY. It must not overwrite STOPPING if a stop request raced with initialization.

### `src/hev-jni.c`

- Add atomic `service_state`, `stop_requested`, and `last_error`.
- Register `TProxyGetState()I` and `TProxyGetLastError()I` in `native_methods`.
- Before creating the worker, set STARTING, clear stop_requested and last_error, then set the legacy is_running flag.
- If allocation, string acquisition, path duplication, or `pthread_create` fails, set FAILED and retain a nonzero error.
- In `thread_handler`, capture the return value of `hev_socks5_tunnel_main()`. A negative result means FAILED. A normal return after an explicit stop means STOPPED. An unsolicited return is FAILED, not READY.
- In `native_stop_service()`, publish STOPPING before calling `hev_socks5_tunnel_quit()`, join the worker, and only then publish STOPPED. Preserve FAILED and its error if the worker had already failed before the stop call.
- Do not close the caller-owned tunnel/socketpair descriptor in JNI; its owner closes it only after stop/join has completed.
- Keep process-global single-instance serialization. A new worker must never overlap a previous joinable worker.

Use named constants/enums instead of magic numbers in the actual implementation. Handle the race where the worker exits before `native_start_service()` returns, and preserve the original error if a subsequent stop only reaps an already-failed worker.

## Required tests before accepting the patch

1. Valid config + valid packet channel: STARTING -> READY.
2. Malformed config: STARTING -> FAILED; nonzero error; never READY.
3. Closed/invalid fd: FAILED; no false READY.
4. Failure during tunnel/gateway initialization: FAILED.
5. Stop during startup: no transition from STOPPING back to READY.
6. Stop after READY: STOPPING -> STOPPED only after worker join.
7. Unexpected worker exit: FAILED.
8. Repeated start/stop: no overlapping worker and no stale READY.
9. Worker exits before Java observes start return: final state remains correct.
10. Caller-owned descriptor remains open until stop/join completes.

## Integration gate

This specification is not production code and does not authorize importing the AAR. First implement the patch against the exact 2.20.0 source, build all required ABIs, verify checksums and MIT notices, and run the native/JVM lifecycle tests. Then run the Android fake-SOCKS5 TCP/UDP end-to-end instrumentation suite. Only after those pass should VpnM evaluate a loopback-only SOCKS5 relay backed by protected, physically bound sockets.
