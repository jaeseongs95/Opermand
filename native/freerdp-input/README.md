# Private FreeRDP Input Boundary

**English** | [한국어](README.ko.md)

> **Status:** Optional isolated native reference/builder kept for deferred post-3.0 Windows RDP adoption. It is not bundled in standard JAR, Debian, RPM, or Windows Opermand releases; active production remote desktop sessions use the pure Java RFB 3.8 transport in `opermand-desktop`.

Only the X11 client of FreeRDP 3.32.2 upstream `97eff6ddfbbfaa8e42a126d362686bd001ff8bdc` is patched. Public FreeRDP/WinPR ABIs and the RDP wire format remain unchanged. Standard X11 behavior is preserved; only `/opermand-input-fd:<n>` mode blocks X11 key, pointer, and focus synchronization while keeping rendering and `MappingNotify` active. Clipboard redirection and auto-reconnection are disabled.

`agni.c` runs strictly on the RDP main loop without spawning an input thread or local listener. The inherited `AF_UNIX` `SOCK_STREAM` descriptor is configured nonblocking with `FD_CLOEXEC`, payloads are fully validated before execution, and batches dispatch at most 32 native calls per turn. Per-frame/ACK deadline is 5 seconds and batch dispatch deadline is 10 seconds. In managed mode the main loop polls the control channel at least every 10 ms. On EOF or cancellation, pending unsent input is discarded and only owned held keys/buttons are released best-effort without logging out the OS session.

ACK scope is **nativeSend**: after verifying session state, `SuspendInput`, disconnect status, required callbacks, and negotiated Unicode/pointer capabilities, `AGNI` counts actual native callback outcomes without relying on broad wrapper helpers that return `TRUE` on skipped paths. `TRUE` does not prove application consumption on Windows; `FALSE` reports an uncertain effect and never auto-retransmits.

## Fixed Wire v1

All integer fields are unsigned big-endian without direct struct serialization.

| Header offset | Format | Meaning |
| --- | --- | --- |
| 0 | 4B | `AGNI` |
| 4 | U8 | version `1` |
| 5 | U8 | `1` HELLO / `2` INPUT / `3` ACK / `4` CLOSE |
| 6 | U16 | flags `0` |
| 8 | U32 | body bytes, max `9856` |
| 12 | U64 | `HELLO` `0`, `INPUT`/`CLOSE` monotonically from `1`, `ACK` mirrors request seq |

Only one in-flight `INPUT` is permitted per descriptor; duplicates, sequence gaps, or wraparound terminate cleanly. Missing ACKs terminate as `unknown` without replay.

- **HELLO (88 bytes)**: capabilities `U32=0x1f`, maxPayload `U32=9856`, maxActions `U16=128`, maxHeld `U16=256`, maxTextUnits `U32=2048`, maxPublicCost `U32=4096`, maxNativeCalls `U32=9344`, scope `U8=1 + reserved3`, version `(3, 32, 2) + reservedU16`, upstream SHA-1 (`20B`), patch SHA-256 (`32B`).
- **INPUT (1..128 TLVs)**: `type:U8 / flags:U8=0 / reserved:U16=0 / valueLength:U32`. Supports type `1` `TEXT` (strict UTF-8, `1..6144B` / `1..2048` UTF-16 units), type `2` `KEY` (`keysym:U32 + down:U8`), type `3` `POINTER` (`x:U16 + y:U16 + RFB buttons:U8`), and type `4` internal `RELEASE` (`0x01`). `TEXT` preserves Korean and surrogate pairs, maps LF/Tab to Return/Tab down/up, rejects NUL/CR/control characters (`error=19`) and held-modifier text (`error=14`), and rejects unnegotiated horizontal wheel (`error=9`).
- **ACK (24 bytes)**: `status:U8` (`0=native`, `1=notStarted`, `2=partialUnknown`), `scope:U8=1`, `error:U16`, `callsSucceeded:U32`, `callsAttempted:U32`, `actionIndex:U16`, `elementIndex:U16`, `phase:U8`, `resultFlags:U8`, `ownedHeldKeys:U16`, `ownedButtons:U8`, `reserved3`.

## Isolated Build and Runtime Bundle

Native container builds run only inside an isolated build environment (never installing host-wide):

```sh
docker build -t opermand-freerdp-input-build -f native/freerdp-input/Dockerfile .
docker run --rm --cpus=1 --memory=2g --pids-limit=512 \
  --mount type=bind,src="$PWD",dst=/repo,readonly \
  --mount type=bind,src="$OUT",dst=/work \
  opermand-freerdp-input-build --output /work/result
```

The build script (`native/freerdp-input/build_freerdp_input.py`) downloads and SHA-256 verifies the pinned upstream tarball, applies `apply_patch.py`, embeds the patch digest in `agni_build.h`, compiles `xfreerdp` with CMake/Ninja plus the ASan/UBSan protocol harness (`-Wall -Wextra -Werror`), flattens private `lib/` libraries without symlinks, and emits `runtime/manifest.json` (`portal.freerdp-native.v1`). `/opermand-input-capabilities` outputs the protocol identifier, upstream commit, and patch digest without requiring `DISPLAY`.
