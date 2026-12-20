# SoftEther Native Handle Registry — First Implementation Stage

Date: 2026-12-20  
Branch: `feature/softether-native-engine`  
Status: **Standalone registry implemented; JNI integration intentionally pending**

## Objective

Implement and validate the native lifetime primitive before changing the 27 JNI entry points. This stage must not change runtime connection behavior or claim to eliminate the existing raw-pointer risk.

## Files added or changed

| Path | Change |
|---|---|
| `SoftEtherClient/src/main/cpp/softether-core/include/native_handle_registry.h` | New opaque-token API and lease contract |
| `SoftEtherClient/src/main/cpp/softether-core/src/lifecycle/native_handle_registry.c` | New pthread-protected registry implementation |
| `SoftEtherClient/src/main/cpp/test/native_handle_registry_host_test.c` | New standalone deterministic host test harness |
| `SoftEtherClient/src/main/cpp/CMakeLists.txt` | Add registry implementation to `SOFTETHER_SOURCES` |

## Implemented behavior

- 64-bit opaque token: 32-bit generation plus 32-bit slot index + 1; zero is invalid.
- Fixed capacity: 256 live/closing/draining slots.
- Slot states: FREE, LIVE, CLOSING, DRAINING.
- Normal pins are admitted only while LIVE.
- Interrupt pins are admitted while LIVE or during the CLOSING callback window.
- Every successful acquire increments the slot active-call count; release decrements it under the same global mutex.
- Close claims a single owner and changes LIVE → CLOSING before calling the interrupt callback.
- After the interrupt callback returns, the slot changes to DRAINING; no new pins are admitted.
- Close waits on a condition variable until all active pins are released, then invokes the destructor exactly once and retires the generation.
- No timeout or forced-release path exists. If draining cannot complete, the connection remains retained rather than being freed unsafely.
- Registration transfers ownership only on success. If registration fails, the caller retains ownership and must destroy the object.

The registry mutex is not held while the interrupt callback or destructor runs. SoftEther's own connection locks remain separate and must still protect their respective internal state.

## Host validation

The exact test source is intended to be run with:

```sh
cc -std=c11 -Wall -Wextra -Werror -pthread \
  -fsanitize=address,undefined -g \
  SoftEtherClient/src/main/cpp/softether-core/src/lifecycle/native_handle_registry.c \
  SoftEtherClient/src/main/cpp/test/native_handle_registry_host_test.c \
  -o native_handle_registry_test
./native_handle_registry_test
```

A second build substitutes `-fsanitize=thread` for `-fsanitize=address,undefined`.

Observed host results:
- GCC C11 strict-warning build: PASS.
- AddressSanitizer + UndefinedBehaviorSanitizer: PASS.
- ThreadSanitizer: PASS.
- 5 test groups: stale-generation rejection; active-call drain and interrupt window; duplicate-close single ownership; invalid token and 256-slot capacity; 10,000 sequential lifecycle cycles.
- Output: `native_handle_registry: PASS (5 tests; 10000 lifecycle cycles)`.

## Known limitations and next work

1. **JNI is not yet migrated.** `softether_jni.c` still casts incoming nonzero `jlong` values directly to `softether_connection_t*`. Until all 26 non-create entry points use registry acquire/release and `nativeCreate/nativeDestroy` use register/close, the original raw-pointer lifetime risk remains.
2. **No Android build has been run.** CMake now includes the source, but Android ABI compilation and link validation are pending.
3. **No instrumentation or physical-device validation has been run.**
4. Lease values are single-owner stack objects: callers must not copy a lease or release it twice. The API clears the lease on first successful release; future JNI wrappers must use one cleanup path per acquire.
5. The 256-slot capacity is a conservative fixed bound for this app's current single-engine model. Revisit only if the product intentionally supports more simultaneous native connection objects.
6. A descriptor returned by a getter remains only a snapshot after the JNI getter releases its pin; this registry does not extend descriptor lifetime into Kotlin.

## Next implementation sequence

1. Build the Android native library for all configured ABIs and resolve any platform-specific pthread/compiler issues.
2. Add JNI helper wrappers for normal and interrupt pins.
3. Migrate `nativeCreate` to register the pointer and return the token.
4. Migrate `nativeDestroy` to use the single-owner close path, with `softether_force_close_socket` as interrupt and `softether_destroy` as destructor.
5. Migrate the remaining JNI entry points in small audited groups; every acquired lease must be released on every JNI return/error path.
6. Add native instrumentation tests for stale token, duplicate destroy, and blocked-operation-versus-destroy interleavings.
7. Only then run Android device regression tests.

No protocol, TLS, certificate, MTU, RUDP, packet queue, or Kotlin lifecycle behavior was changed in this stage. No claim is made that the JNI lifetime vulnerability is fixed yet.
