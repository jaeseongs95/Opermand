# Real GUI Desktop

[한국어](desktop.ko.md) · [README](../README.md)

The primary actor is the agent. After checking `gui` in `targets`, use the sequence `desktop-open` → `desktop-observe` → `desktop-input` → re-observe result → `desktop-close`. Real PNG images and metadata for the exact frame are returned. The user does not need to keep an RDP window open on their PC or enable separate GUI services. Client vendors are not used for authorization decisions.

## Prerequisites

- Enable `desktop.enabled:true` and choose a backend in the administrator-owned target settings. It is disabled by default. Current agent execution checks permissions via that target's TEST bypass policy and secret settings, while administrator calls use authenticated owner authority.
- Linux `xvnc`: Starts a dedicated Xvnc, Openbox, xterm, and lifecycle helper under the target SSH account. Requires Python3, TigerVNC, Openbox, xterm, and X11 tools. This is an isolated X11 session, not an existing Wayland screen-sharing feature.
- Windows `rdp`: Runs a dedicated Xvnc and native FreeRDP client on the Linux bridge and connects to `127.0.0.1:3389` on the same Windows host over the existing pinned SSH connection. Requires Windows RDP support and valid GUI logon credentials; an SSH public key does not substitute for GUI logon.
- Windows input uses the bundled private FreeRDP runtime. Executable and library manifests, hashes, pinned upstream/patches, and input protocol are verified, and it does not fall back to another system-installed FreeRDP. If the runtime is missing or mismatched, a categorized `DESKTOP_RDP_NATIVE_*` error is returned.
- RDP credentials are read via `credentialRef` in the existing secret store. The stored JSON is `{"username":"...","domain":"","password":"..."}`. It is passed over a private stdin pipe and never placed in models, general logs, argv, or environment variables. RDP TLS is kept enabled, and server identity is delegated to the verified pinned SSH connection to the same host rather than switching to general network RDP.
- `rfb` shares an existing session. It requires `RFB3.8/None` security on the target loopback. Because it does not authenticate other local OS users, use it only on trusted targets. It never automatically bypasses OS login, SAS, or UAC, and never creates or logs out existing sessions.

Example per-target configurations:

```json
{"enabled":true,"backend":"xvnc","width":1280,"height":720}
{"enabled":true,"backend":"rdp","credentialRef":"secret://local-file/windows-gui"}
{"enabled":true,"backend":"rfb","port":5901}
```

Ports and launch commands for managed backends are chosen by the product. `configured` does not mean actual logon succeeded, and `backend_unavailable` means required native capabilities are missing. `desktop_ready` is not advertised until Windows session binding is verified. Because reconnecting with the same Windows account can affect an existing human session, use a dedicated test account and server.

### Windows Input and Result Verification

The screen is observed via RFB, while text, keys, pointer events, release, and close are sent over a single native input channel separate from the authentication stdin pipe. Numeric fields are serialized big-endian and UTF-8 is strictly converted to UTF-16. ASCII, Korean characters, and surrogate pairs are preserved, and LF and Tab are sent as Return and Tab inputs respectively. NUL, CR, other control characters, and text while modifier keys are held are rejected before sending. The clipboard is not used.

`nativeSend` in the native ACK confirms call ordering and transmission results; it does not mean the Windows app consumed the characters or saved a file. Re-observe the screen or app outcome after input. Partial failures or lost ACKs are preserved with an unknown outcome and are not automatically retransmitted. Graceful close confirms native release and detach before cleaning up the owned relay process. Input detach and process cleanup outcomes are kept separate, and the Windows account is not logged out.

### Preparing a Dedicated Windows Account

`scripts/provision-gui-account.mjs` prepares a new GUI-only account using SSH administrator privileges on a registered Windows target. By default it performs a read-only check and creates the account and credentials only when `--apply` is specified. You must specify the target matching the current revision obtained from `targets`.

```sh
node scripts/provision-gui-account.mjs --target windows --expected-revision <current-64-char-revision> --username ssh-gui-agent --secret-ref secret://local-file/windows-gui-agent
# After reviewing check results and target, run the same command with --apply appended.
```

The actor is the bridge service account using the existing service environment configuration. `BRIDGE_SECRET_STORE_DIR` must be set. Do not loosen permissions on environment files unreadable by the service account; use the `EnvironmentFile` injection path managed by the existing service manager.

The new account is added only to the `Remote Desktop Users` group. If an existing account or the same secret reference already exists, the script aborts; it never alters Administrators, SAS, NLA, GPO, auto-logon, or existing sessions. Passwords are generated randomly and passed in memory and over private stdin without printing to models, argv, environment variables, or general logs.

`local-file` is a local store restricting access via a `0700` directory and `0600` JSON files owned by the service account; it is neither an encrypted vault nor Windows Credential Manager, and does not isolate against compromise of the same UID or root. Public responses expose only the `secret://local-file/<name>` reference, operation ID, and progress state.

If remote creation outcome is uncertain or group/publication steps fail, it stops while preserving private credentials and state without automatic retries, deleting existing accounts, or resetting passwords. Append `--status <operation ID>` with the same arguments to inspect preserved state and reconcile it against actual account and store state.

TigerVNC's [official Xvnc documentation](https://tigervnc.org/doc/Xvnc.html) describes `-localhost`, `-rfbport`, `-SecurityTypes`, and `-geometry`. For example, in an approved isolated test, a new X11 framebuffer can be started with `Xtigervnc :99 -localhost yes -rfbport 5900 -SecurityTypes None -geometry 1280x720 -depth 24 -AcceptCutText=0 -SendCutText=0`. Installed binaries, desktop programs, execution account, `DISPLAY`, and X authentication must be verified by the test operator; this command is not evidence of execution on any server.

## Service Contract

The channel function for `createRfbDesktopAdapter({openChannel, port: 5900, allowNoneSecurity: true})` has the following shape:

```js
openChannel({ binding, host: '127.0.0.1', port, signal })
// -> Promise<{ stream: Duplex, close: () => void | Promise<void> }>
```

SSH connection and profile verification are the responsibility of the channel provider. When wired to `runtime.openDesktopChannel(profile, {host, port, beforeDispatch, signal})` on the execution adapter, `beforeDispatch` must re-verify the same target revision and approval state. Closing a channel does not close the shared SSH connection, and the SSH lifecycle must also track `forwardOut` channels as active resources.

`createDesktopService` requires asynchronous `authorize(binding)` to return `true` and `verifyTarget(binding) === true`. `binding` is `{ownerId,targetId,targetRevision,epoch}`, constructed by the server from the authenticated principal, approval, and current target; request-body `ownerId` or `epoch` is never trusted directly as authority.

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

The bridge's native-installation support scope of Ubuntu 22.04/24.04 differs from the ABI scope of the optional Windows GUI relay runtime. The bundled FreeRDP private bundle is built and verified on Ubuntu 24.04 x86_64 and requires glibc/OpenSSL3/ICU74 and X11 shared libraries; execution compatibility of this bundle on Ubuntu 22.04 is not guaranteed. On Linux ARM64, bundle preparation is skipped and that native GUI capability remains unavailable. General bridge and CLI features are not halted by this optional capability.

Fresh installs and Docker builds validate and prepare the bundle via the strict `prepare-freerdp-input.py` script. The native installer prepares it after normalizing permissions so executable `0755` bits are preserved. On Ubuntu 24.04 x64, if shared libraries are missing, it attempts to install the required runtime packages and logs failures as warnings. Integrity failures of the bundle itself abort installation. Preparing the private bundle in a Docker image does not imply other provider prerequisites such as Xvnc, WM, or Python are present. When executables, ABI, or server support are missing, the corresponding GUI provider returns `typed unavailable`, and preparation alone does not enable GUI features.

## Resource Caps and Verification

Default and maximum framebuffer size is 4,194,304 pixels. Inbound wire buffers are capped at `maxPixels * 8 + 65536` bytes and 8,192 chunks, and raw rectangles per `observe` sum to at most `maxPixels * 2` pixels. Checks enforce rectangle coordinates, 4KiB desktop names, 64KiB clipboards, 256 messages, and 4,096 rectangles. Handshake and `observe` each have a default 10-second deadline. Because PNG encoding allocates scanline, compressed, and base64 copies beyond the framebuffer and inbound buffer, size GUI quotas to fit memory.

RFB details follow Raw encoding, `DesktopSize`, `KeyEvent`, and `PointerEvent` in [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143.html). Clipboards are not forwarded, and incoming lengths are bounded and discarded. Screens, raw input text, VNC server names, and secrets are never logged.

The test files are `test/desktop-service.test.mjs` and `test/desktop-rfb.test.mjs`. Run `node --test test/desktop-service.test.mjs test/desktop-rfb.test.mjs` on an authorized test server. On both real Linux and Windows desktops, verify PNG receipt, key/pointer input into a non-sensitive window, screen change, rejection of stale geometry after resolution change, and release of held inputs on graceful close, TTL expiration, and disconnect. Do not report live dual-OS GUI support as complete from mock tests and syntax checks alone.
