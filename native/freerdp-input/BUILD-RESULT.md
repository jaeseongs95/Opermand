# Native Input Patch and Bundle Verification Summary

[한국어](BUILD-RESULT.ko.md) · [README](README.md)

This document summarizes the pinned upstream references and verification boundaries for the X11-only native input patch (`AGNI`) and packaging toolchain targeting FreeRDP `3.32.2` (`97eff6ddfbbfaa8e42a126d362686bd001ff8bdc`). Host-wide library replacement and Windows session logoff are never performed.

| Item | Pinned Reference |
| --- | --- |
| Upstream version / commit | FreeRDP `3.32.2` / `97eff6ddfbbfaa8e42a126d362686bd001ff8bdc` |
| Upstream archive SHA-256 | `e99ebb8bbdd2608fd54fcc8b15c510f89dbc05b166c48339d1b1edea0b30f3c8` |
| Patch SHA-256 (`freerdp-input.patch`) | `7db800d0dd4be193d3c1e78597f7fd4187f79eab9108528750ec82e76f175b38` |
| Protocol proof red receipt LF SHA-256 (`proof/red.json`) | `3594a1026153ec9b4bff6341a5bf9d777d27099a25543b3dba9f5bb801f2092a` |
| Protocol proof green receipt LF SHA-256 (`proof/green.json`) | `180a59e541a26990d4edf00e58507a30285713719c434733f1d45c079ca5c9f9` |
| Protocol test proof LF SHA-256 (`engineering-test-proof.json`) | `69f50ed577d9422890f04f23300171da72599e94ffd10961b9db53abad8ac185` |

## Build and Packaging Contract

1. **Isolated Container Build**: Build inside an isolated Linux Ubuntu 24.04 x86_64 container with CPU/memory caps via `native/freerdp-input/Dockerfile` (`ENTRYPOINT ["python3", "/repo/native/freerdp-input/build_freerdp_input.py"]`) running `cmake --build build --parallel 1 --target xfreerdp`.
2. **Protocol & Compiler Warning Policy**: `agni.c` and `test_agni.c` compile and run with `-std=c11 -O1 -g -Wall -Wextra -Werror -fsanitize=address,undefined` with no warning-suppression flags, and `prove_protocol.py` verifies big-endian serialization under mutation testing.
3. **Bundle Permissions & Link Rejection**: `write_bundle` in `native/freerdp-input/build_freerdp_input.py` and `native/freerdp-input/test_bundle.py` normalize directory entries to `0755`, regular files to `0644` (or `runtime/manifest.json` modes), and reject symlinks and NTFS junctions.
4. **Archive Layout & Scope Boundary**: Output bundles contain `runtime/` (`bin/xfreerdp3`, private `lib/`, `licenses/`, `manifest.json`) and `source/` (upstream archive, licenses, patch, overlay, build script/options/logs). Protocol and packaging unit checks do not replace Linux x86_64 container rebuilds or live OS desktop integration testing.
