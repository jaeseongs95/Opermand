# Real GUI Desktop

**English** | [한국어](desktop.ko.md) · [README](../README.md)

The primary actor is the agent. After checking `gui` in `targets`, use the sequence `desktop-open` → `desktop-observe` → `desktop-input` → re-observe result → `desktop-close`. Real PNG images and metadata for the exact frame are returned. The user does not need to keep an RDP window open on their PC or enable separate GUI services. Client vendors are not used for authorization decisions.

## Prerequisites

- Enable `desktop.enabled:true` and choose a backend in the administrator-owned target settings. It is disabled by default. Current agent execution checks permissions via that target's test-server bypass policy and secret settings, while administrator calls use authenticated owner authority.
- Operational remote desktop in `opermand-desktop` uses the pure-Java RFB 3.8 client (`io.xpipe:vernacular`) only, supporting managed remote Linux `xvnc` sessions and existing loopback `rfb` sessions over SSH `direct-tcpip`.
- Linux `xvnc`: Starts a dedicated Xvnc, Openbox, xterm, and lifecycle helper under the target SSH account. Requires Python3, TigerVNC, Openbox, xterm, and X11 tools. This is an isolated X11 session, not an existing Wayland screen-sharing feature.
- Windows `rdp` (optional, deferred): The private FreeRDP native input boundary under [`native/freerdp-input/`](../native/freerdp-input/README.md) is kept as an optional, deferred reference builder for post-3.0 Windows RDP work and is excluded from default JAR, Debian, RPM, and Windows distributions. When built separately for that deferred relay design, a Linux host runs a dedicated Xvnc and private FreeRDP client over the pinned SSH connection to `127.0.0.1:3389` on the target Windows host; it requires Windows RDP support and valid GUI logon credentials (an SSH public key does not substitute for GUI logon).
- When the optional deferred Windows `rdp` reference runtime is used, executable and library manifests, hashes, pinned upstream/patches, and input protocol are verified without falling back to any system-installed FreeRDP; missing or mismatched native artifacts return a categorized `DESKTOP_RDP_NATIVE_*` diagnostic.
- For that deferred Windows `rdp` backend, RDP credentials are read via `credentialRef` in the existing secret store. The stored JSON is `{"username":"...","domain":"","password":"..."}`. It is passed over a private stdin pipe and never placed in models, general logs, argv, or environment variables. RDP TLS is kept enabled, and server identity is delegated to the verified pinned SSH connection to the same host rather than switching to general network RDP.
- `rfb` shares an existing session over pure-Java RFB 3.8. It requires `RFB3.8/None` security on the target loopback. Because it does not authenticate other local OS users, use it only on trusted targets. It never automatically bypasses OS login, SAS, or UAC, and never creates or logs out existing sessions.

Example per-target configurations:

```json
{"enabled":true,"backend":"xvnc","width":1280,"height":720}
```

```json
{"enabled":true,"backend":"rdp","credentialRef":"secret://local-file/windows-gui"}
```

```json
{"enabled":true,"backend":"rfb","port":5901}
```

In default Opermand distributions, `xvnc` and `rfb` operate over the pure-Java RFB 3.8 client in `opermand-desktop`, while `rdp` applies only to the deferred optional `native/freerdp-input/` reference path. Ports and launch commands for managed backends are chosen by the product. `configured` does not mean actual logon succeeded, and `backend_unavailable` means required native capabilities are missing. `desktop_ready` is not advertised until Windows session binding is verified. Because reconnecting with the same Windows account can affect an existing human session, use a dedicated test account and server.

### Windows Input and Result Verification

The protocol below documents the deferred, optional Windows `rdp` native FreeRDP reference boundary under [`native/freerdp-input/`](../native/freerdp-input/README.md), which is excluded from default JAR, Debian, RPM, and Windows releases; operational `opermand-desktop` sessions use the pure-Java RFB 3.8 client only. The screen is observed via RFB, while text, keys, pointer events, release, and close are sent over a single native input channel separate from the authentication stdin pipe. Numeric fields are serialized big-endian and UTF-8 is strictly converted to UTF-16. ASCII, Korean characters, and surrogate pairs are preserved, and LF and Tab are sent as Return and Tab inputs respectively. NUL, CR, other control characters, and text while modifier keys are held are rejected before sending. The clipboard is not used.

`nativeSend` in the native ACK confirms call ordering and transmission results; it does not mean the Windows app consumed the characters or saved a file. Re-observe the screen or app outcome after input. Partial failures or lost ACKs are preserved with an unknown outcome and are not automatically retransmitted. Graceful close confirms native release and detach before cleaning up the owned relay process. Input detach and process cleanup outcomes are kept separate, and the Windows account is not logged out.

### Dedicated Windows Account Prerequisites

Prepare a dedicated low-privilege Windows GUI account added only to `Remote Desktop Users` (never `Administrators`, auto-logon, or shared human desktop sessions) and store its credentials via `secret://vault/...` or the write-only encrypted vault in `opermand-store` (`{"username":"...","domain":"","password":"..."}`). Passwords are passed over private stdin and never placed in argv, environment variables, or general logs.

TigerVNC's [official Xvnc documentation](https://tigervnc.org/doc/Xvnc.html) describes `-localhost`, `-rfbport`, `-SecurityTypes`, and `-geometry`. Installed binaries, desktop programs, execution account, `DISPLAY`, and X authentication must be verified by the test operator.

## Service Contract (`opermand-desktop`)

The Java module `opermand-desktop` manages exclusive owner-bound leases (`{ownerId, targetId, targetRevision, epoch}`) over authenticated SSH `direct-tcpip` loopback channels (`127.0.0.1`). Closing a channel does not close the shared SSH connection, and the SSH pool tracks active forwarded channels as resources.

## RFB Library Governance (`io.xpipe:vernacular`)

`opermand-desktop` uses `io.xpipe:vernacular:1.21` (MIT, compatible with `AGPL-3.0-or-later`), a maintained fork of `shinyhut/vernacular-vnc`, strictly encapsulated inside the desktop RFB adapter:

- **Transport & Auth Controls**: All RFB traffic flows exclusively inside an authenticated SSH `direct-tcpip` loopback tunnel (`127.0.0.1`), never over exposed network VNC ports. Security negotiation enforces fail-closed security type validation rather than permitting unexpected downgrade paths on untrusted sessions.
- **Resource & Allocation Bounds**: Pre-allocation dimensions in `ServerInit` and incoming framebuffers are strictly bounded (`4,194,304` maximum pixels, bounded inbound reads, clipboard discarding, and handshake/`observe` deadlines) to prevent OOM or integer overflow DoS from malformed frames.
- **Monitoring & Replacement Criteria**: Dependency vulnerability checks track `io.xpipe:vernacular` releases and advisories at each release cycle. If a blocking CVE lacks a timely upstream patch or broader RFB encoding coverage is needed, replace the dependency with a bounded pure-Java/native RFB frame decoder behind the existing desktop adapter interface.

Pass the server-issued `requestKey` from `targets.gui.openRequest` to `desktop-open`. If the response is lost, the same key reclaims the same session rather than creating a new one. Expired keys or keys after a server restart are explicitly rejected. Because expired recovery records are purged from temporary capacity, there is no cumulative usage-count cap.

| Method | Input | Key Result |
| --- | --- | --- |
| `open` | binding | `sessionId`, binding, TTL, `kind: desktop` |
| `observe` | `ownerId, sessionId, epoch` | PNG `data` base64, `frameId`, physical `width/height`, `geometryRevision`, `nextInputSequence` |
| `input` | same identity + `frameId, geometryRevision, sequence, requestKey, actions` | `state: sent`, input sequence and requestKey |
| `close` | same identity | `closed`, `releaseSent`, `logout: false`, optional `cleanupError` |

Within a lease, input `sequence` increments by 1 starting from 1. `requestKey` uses a fresh ASCII identifier (1–128 chars) per request. Re-querying the latest `sequence` with the same key and payload returns the stored receipt without re-sending input. Differing payloads/keys for the same sequence or skipped sequences are rejected. Full history of earlier sequences is not retained. After a transport failure, uncertain input is not retried automatically and the lease is closed. `sent` means sent on the RFB channel, not proof of remote app processing; re-observe the resulting screen.

`actions` are `{type:'key',keysym,down}`, `{type:'pointer',x,y,buttons}`, and `{type:'text',text}`. `key` uses X11 keysyms and pointer button bitmasks follow the RFB definition. Coordinates are framebuffer pixels in `coordinateSpace: physical-pixels`. The UI scales CSS coordinates by the framebuffer-to-display-size ratio and does not multiply by `devicePixelRatio` again. A recently observed frame can be reused for consecutive inputs. Before input, the screen is re-read, and if geometry changed it is rejected with `DESKTOP_STALE_FRAME`; re-observe and use the new frame and geometry.

Server configuration injects `maxConcurrency` at startup as both the global and per-owner GUI lease cap. GUI leases are separate resources from command workers, and pending opens count toward reservations. Dedicated Linux screens are isolated, whereas an existing RFB screen or a Windows host's RDP cannot be shared concurrently. Maximum lease lifetime is 15 minutes and idle TTL is 2 minutes. I/O on the same lease is serialized and at most 16 pending requests are accepted. Desktops or screens are never reassigned to another owner.

On close or TTL expiration, held keys and buttons are released. RFB preserves the existing session, while Linux managed backends confirm termination of descendants they spawned and manage; reclaiming external user services is not guaranteed. Disconnecting Windows is not OS logoff. Insufficient cleanup observation is reported as `unknown`. `releaseSent:true` indicates whether release events were transmitted, not OS-level application guarantee. TTL cleanup receipts can also be collected via `onClose`.

The server's app logout path calls `closeOwner(ownerId)` for the authenticated principal so leases whose IDs are unknown to the client due to lost open responses are also cleaned up. This method closes only that owner while leaving other owners' GUIs intact, distinct from `closeAll()` for full app shutdown. If logout does not arrive due to abnormal browser exit or network disconnection, the idle TTL cleans up the lease.

## Installation and Native Relay ABI

Standard Opermand distributions (JAR, Debian, RPM, and Windows packages) ship only the pure-Java RFB 3.8 desktop client in `opermand-desktop` and do not bundle or build `native/freerdp-input/` during normal installation. The optional, deferred native FreeRDP reference builder under [`native/freerdp-input/`](../native/freerdp-input/README.md) has a narrower ABI scope than general Ubuntu 22.04/24.04 server installations: it is built and verified in an isolated Ubuntu 24.04 x86_64 container and requires glibc/OpenSSL3/ICU74 and X11 shared libraries, so execution compatibility on Ubuntu 22.04 is not guaranteed. On Linux ARM64, bundle preparation is skipped and that optional native GUI capability remains unavailable. Core server, desktop RFB 3.8, and CLI features are never halted by this optional capability.

When explicitly building the deferred native reference bundle in an isolated container, `native/freerdp-input/build_freerdp_input.py` validates pinned upstream sources, hashes, and patches before emitting the bundle (see [External Programs](external-programs.md)). Integrity failures abort preparation, and when native ABI or display prerequisites are unavailable the provider returns typed unavailable diagnostics without halting unrelated functionality.

## Resource Caps and Verification

Default and maximum framebuffer size is 4,194,304 pixels. Inbound wire buffers are capped at `maxPixels * 8 + 65536` bytes and 8,192 chunks, and raw rectangles per `observe` sum to at most `maxPixels * 2` pixels. Checks enforce rectangle coordinates, 4KiB desktop names, 64KiB clipboards, 256 messages, and 4,096 rectangles. Handshake and `observe` each have a default 10-second deadline. Because PNG encoding allocates scanline, compressed, and base64 copies beyond the framebuffer and inbound buffer, size GUI quotas to fit memory.

RFB details follow Raw encoding, `DesktopSize`, `KeyEvent`, and `PointerEvent` in [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143.html). Clipboards are not forwarded, and incoming lengths are bounded and discarded. Screens, raw input text, VNC server names, and secrets are never logged.

Desktop unit and integration verification runs via Gradle (`./gradlew --no-daemon :opermand-desktop:test :opermand-server:test`). On real RFB/Xvnc desktop targets (and on Windows targets when separately validating the optional deferred RDP relay), verify PNG receipt, key/pointer input into a non-sensitive window, and screen change. Also verify rejection of stale geometry after a resolution change, as well as release of held inputs on graceful close, TTL expiration, and disconnect. Do not report live dual-OS GUI support as complete from mock tests and syntax checks alone.
