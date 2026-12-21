# PC File Transfer Client

**English** | [한국어](client-files.ko.md) · [README](../README.md)

## Receiving completion notifications via hooks

The existing remote MCP connection is used as-is. The local Java client (`opermand-client.jar`) first saves completion metadata to a local JSONL inbox, and a native hook in the same session picks up the body and injects it into the agent context. For Claude Code, the official `asyncRewake` background hook prints the new body to stderr and exits with code 2 to wake an idle session. No separate external agent runtime or additional MCP connection is needed.

The distribution includes `opermand-client.jar` and host-specific `hooks/*.json` files (including `hooks/antigravity-sidecar.json` and plugin manifests `claude-plugin.json` and `codex-plugin.json`). The host must trust and reload the local hook definitions it executes; merely extracting files does not mean they are loaded into the current session. Do not overwrite existing other hooks or authentication settings.

Configure environment origins and optional `cloudflared` paths in `completion-watch.json`, and wire `--watch-config` into the host hooks. When a registered SSH MCP `submit`, `observe`, or `files` (`copy`/`move`) call finishes, the hook registers the operation with the running resident daemon (`daemon`) over authenticated local IPC—or falls back to a bounded per-operation background watcher if no daemon is running. The agent continues other work without a separate watch command or extra MCP connection. Watching never re-executes the remote command.

Codex and Claude Code use the ID from the MCP response forwarded by the host. Because Antigravity does not provide the tool response, it uses the original input's `operationKey` or `observe` ID, and observing by `operationKey` requires server `/api/operations/by-key` support. If server or tool names differ from the default aliases, list the actual server and tool names under each route's `servers` and `tools` arrays in `completion-watch.json`. Origins and executables are read only from local installation config, never from tool responses.

After registering each host hook, session binding is established at actual `SessionStart` or tool boundaries. Sessions use only the current session ID provided by the host; do not search other sessions' logs for an ID or register an arbitrary session instead. The command below is an explicit fallback path for hosts that do not support automatic wiring:

```bash
java -jar opermand-client.jar --origin https://YOUR-PORTAL watch REQUEST_ID --notify-hook --host codex --session EXACT_SESSION_ID
```

Start this command using the host's background execution feature so the agent can continue other work. Use `--host claude-code` for Claude Code and `--host antigravity` for agy. It never reads or copies Claude sockets or tokens. The agy project/LS environment uses only the current environment passed to the child process by that host; it does not search for or copy other configuration or credential files.

Claude Code can load the same client folder for a run with `claude --plugin-dir /absolute/path/to/client`. `.claude-plugin/plugin.json` registers hooks only. `SessionStart` and `PostToolUse` register pending watches and start a bounded `asyncRewake: true` wait hook (with a per-session PID slot to suppress duplicate waits, and a monotonic `afterSeq` cursor when the resident daemon is active so un-ACKed items never trigger repeated wake loops). `SessionEnd` preserves unprocessed metadata without auto-ACKing.

This background hook checks only the local daemon IPC or local inbox without waiting on remote HTTP or a model. Native hook timeout is 86,400 seconds and internal wait is bounded. After the wait expires, automatic delivery is not guaranteed during an idle state with no host events; it is re-armed on the next start, tool execution, or turn end. A shorter wait can be set with `--wait-timeout-ms`. The host must support `asyncRewake` and keep the session alive; an already terminated `claude -p` run cannot be re-woken.

The default inbox path is `%LOCALAPPDATA%/opermand-client/completion-inbox.jsonl` on Windows and `$XDG_STATE_HOME/opermand-client/completion-inbox.jsonl` or `$HOME/.local/state/opermand-client/completion-inbox.jsonl` on POSIX (the resident daemon stores its WAL, snapshots, and IPC endpoint in the same state directory or `--state-dir`). If you pass `--inbox ABSOLUTE_PATH`, hooks, watchers, and `ack` must specify the same path. Only completion metadata fields are stored—no credentials, SSH output, or file contents. On POSIX, the dedicated leaf directory is `0700` and state files are `0600`; on Windows, owner-only inheritable DACLs are applied to the state directory. Isolation within the same OS user account is not guaranteed.

The hook does not auto-ACK after printing output. After the agent processes the record, run the next command with the exact `receipt` and `claim` from the payload. ACKs from another session or with a stale claim are rejected.

```bash
java -jar opermand-client.jar ack --host codex --session EXACT_SESSION_ID --receipt RECEIPT_UUID --claim CLAIM_UUID
```

Completion of saving, wake requests, hook pickup, model receipt, ACK, and remote task completion are all distinct states. Claude's `notification.wake.state=deferred` means the native hook plans to process the item from the inbox, not that actual model receipt was confirmed. Exit 0 from a successful watch and inbox save likewise does not guarantee model receipt. Records remain even if waking fails. Items un-ACKed due to interruption or crash may be re-delivered after the lease expires on the next user input or resume hook. Claude's background wait picks up only new pending items, so it does not repeatedly auto-resume on the same un-ACKed item. Do not interpret this as remote operation re-execution. Hooks perform no remote HTTP waits, model calls, or remote command submissions.

| Host | Payload pickup boundary | Idle wake prerequisites |
| --- | --- | --- |
| Codex | SessionStart, UserPromptSubmit, PostToolUse, Stop | `codex queue --thread <session> --message <marker> --resume` in selected executable or official managed launcher; live same session required |
| Claude Code | UserPromptSubmit and native `asyncRewake` payload | `asyncRewake` support, running same session, and active wait hook (with daemon `afterSeq` cursor) required |
| Antigravity Desktop App | SessionStart, PreInvocation, PostToolUse, Stop | Opt-in App Sidecar relay (`relay --host antigravity` via `hooks/antigravity-sidecar.json`) connected to the local resident daemon; uses Antigravity-injected `agentapi send-message` without holding Opermand tokens |
| Antigravity CLI / IDE (no App Sidecar) | SessionStart, PreInvocation, PostToolUse, Stop | Delivered at the next hook boundary (`PreInvocation`/`Stop`) unless an execution environment with `ANTIGRAVITY_AGENTAPI_EXE`, `ANTIGRAVITY_LS_ADDRESS`, and `ANTIGRAVITY_CSRF_TOKEN` runs `watch` |

During a long single tool call, payload injection may be delayed until the next hook boundary. Do not claim local hook injection or automatic resumption exists for ChatGPT Web or generic MCP clients without hooks; use existing MCP immediate status queries and the host's supported paths. The table above describes implementation boundaries, and actual host acceptance must be confirmed separately against test evidence for that release. The legacy `--notify-codex ... --thread ...` direct-message option is for compatibility only and must not be combined with hook options.

This client reads PC files directly and uploads them to the server's temporary staging area over owner-authenticated HTTPS. Once complete, it returns only a single UUID. File bytes, base64, and auth tokens are never placed in model arguments or conversation. Subsequent copy or move operations pass that UUID over the existing remote MCP connection without adding another remote MCP connection.

Client `upload` performs temporary staging only. It does not take an SSH target or destination path, nor does it replace remote file placement or owner approval.

## Prerequisites

A Java 25 runtime (JRE/JDK 25) is required. It uses existing owner/agent authentication tokens and never automatically runs login or installation.

You must use valid credentials matching the administrator HTTPS origin's authentication (`token` or `oidc` owner/device token). `--origin` is the administrator site's origin, and the device token is supplied via `--token-file`, `--token-stdin`, `OPERMAND_DEVICE_TOKEN`, or `BRIDGE_DEVICE_TOKEN` (passing tokens via CLI arguments is rejected). Active owner-issued device tokens may observe metadata-only completion status (`observe=1`, `/api/operations/by-key`, `POST /api/operations/watch`) for their own operations as well as owner, static MCP (`mcp:*`), and OAuth 2.1 MCP (`oauth:*`) operations by 192-bit ID or exact `operationKey`; full operation payloads (`GET /api/{id}`) and other devices' operations remain isolated.

```powershell
$clientJar = 'C:/tools/opermand-client.jar'
java -jar $clientJar --origin 'https://approve.example.test' doctor
java -jar $clientJar --origin 'https://approve.example.test' upload --file 'C:/work/package.tar.gz' --operation-key 'package-upload-20261104-r1'
```

`doctor` checks only existing owner authentication and connectivity; it does not transfer files, run SSH commands, approve requests, or install anything. If the cache has expired, the owner must complete the existing login flow for that origin. Never copy or pass token values to the agent.

`operation-key` is a caller-chosen stable 16–128 character identifier allowing ASCII letters, digits, dots, underscores, colons, and hyphens. Preserve the same key for one logical upload; do not create a different key because an outcome is unclear.

## Success and unknown outcomes

`upload` first fixes an immutable snapshot, total size, and SHA-256 of the file, then sends raw HTTP chunks of up to 262,144 bytes. Once the server returns temporary staging completion and the client verifies `ready` state, full hash, and received byte count for the same UUID, stdout prints only this single JSON line:

```json
{"uuid":"12345678-1234-4234-8234-123456789abc"}
```

Once an initial UUID is received, stderr also logs only that UUID and the current staging step. Preserve success stdout to pass to UUID file handling on the existing remote MCP connection. Original filenames, internal paths, file bytes, and owner cookies from status output are not forwarded to the model.

If a response drops mid-transfer or chunk verification fails, no success UUID is written to stdout. stderr records only the error code, the known same UUID, stage, and verifiable receipt state. The client never automatically starts a new upload or repeats chunk or finish requests.

When the server returns an explicit safe code, `serverCode` is shown separately alongside the existing error code—for example, distinguishing whether `PORTAL_REQUEST_REFUSED` was caused by `ARTIFACT_QUOTA` or `CHUNK_HASH_MISMATCH`. Raw responses, stack traces, and paths are never forwarded, and causes are never fabricated from malformed JSON or network-unknown failures. HTTP 401 is handled via existing `OWNER_REAUTH_REQUIRED`.

```powershell
java -jar $clientJar --origin 'https://approve.example.test' status '12345678-1234-4234-8234-123456789abc'
```

`status` reads only `state`, `size`, `sha256`, `expiresAt`, `received`, and `sequence` for that UUID. `staging` means receiving, `ready` means server temporary staging completed, and `expired` means expired. Subsequent file operations can also be observed as `consuming`, `moved`, and `removed`. `ready` does not mean saved on the PC or SSH destination.

Partially received `staging` uploads are not automatically resumed. On `ARTIFACT_ALREADY_STAGING`, preserve the state and source of that same UUID. If the start response itself was lost and the UUID is unknown, preserve the original `operation-key` and error record and check that upload on the server; do not guess outcomes by creating a new request with another key.

If the same key already points to a `ready` file with matching size and hash, the client observes and returns that UUID without re-sending file chunks or a finish request. If file bytes, size, or hash differ, it stops.

## Using the UUID with the existing remote MCP connection

After receiving a success UUID, the agent checks target IDs and revisions via `targets` and calls `files`. `stat` inspects metadata. `copy` and `move` require the UUID, a stable `operationKey`, `target`, `expectedTargetRevision`, and `remotePath`, with optional `overwrite` and `elevate`. If `data.request` is present, `observe` that `id`; if `request` is null or the outcome is unclear, check `file.operations` for that same UUID first. `copy` keeps the staged source, whereas `move` consumes it after confirming target publication succeeded. `remove` removes only the staged source and does not delete already placed target files. A UUID itself grants neither approval nor OS permissions. See [the UUID files contract](mcp-tools.md#out-of-context-file-transfer-and-the-uuid-files-contract) for detailed fields.

Currently, the standalone client has no download-request or PC-save command. Remote MCP `submit` `download` requests and `artifact-read` form a common contract for reading approved server snapshots and do not signify completed PC storage. Actual PC saving must be performed and verified via authorized out-of-model code or a supported host's file-save UI; do not re-emit large base64 payloads in model replies.

## Waiting for operation completion outside the model

Pass the request ID received from remote MCP `submit` to `watch` (this differs from a UUID file ID). This command reuses existing owner authentication and only waits for status; it does not submit, approve, cancel, or re-run operations. The server must also be 2.1.0 or later.

```powershell
java -jar $clientJar --host codex --session EXACT_SESSION_ID watch 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' --wait-timeout-ms 600000
```

The agent starts the command above using **the host's background process execution tool** and continues independent work. Replacing it with normal foreground execution or repeated model `observe` calls does not solve the wait problem. The client waits in 25-second status increments. Upon completion, it prints a single `operation.finished` JSON line to stdout containing only the original request ID, target revision, status, exit code, and output-ready state. Command bodies, output bodies, internal server paths, and credentials are excluded. Read any needed output afterward via remote MCP `observe` using the same ID and `includeOutput=true`.

Completion process notification and scheduling the agent's next turn are host capabilities. Hosts that support and enable this feature consume the completion notification; automatic resumption is not guaranteed on hosts whose support has not been verified. Basic stdout observation requires no separate local MCP server or resident service. Native hook delivery requires loading the host's completion plugin.

The observation timeout defaults to 600,000 ms and can be set between 1 and 600,000 ms via `--timeout-ms` (distinct from execution timeout itself). It exits with 0 if `completed` with no failure or audit error, and exits with 1 on failure, denial, expiration, cancellation, or unknown outcome. Auth expiration, lost connectivity, and observation expiration also exit with 1 while preserving the original ID. Stopping the watcher does not cancel the SSH job. When checking again, use the same ID and do not create a new operation key.

On Codex execution paths that do not support background process completion notifications, you may optionally pass the absolute path of the installed Codex executable and **your own current session UUID**:

```powershell
java -jar C:\tools\opermand-client.jar watch REQUEST_ID --notify-hook --host codex --session CURRENT_SESSION_UUID
```

Also launch this option via host background execution. Never send to another session UUID.

Hosts that natively notify completion of background tasks, such as Claude Code, can receive common `watch` and hook commands through that mechanism. Do not assume automatic resumption before verifying per-host behavior. File upload and basic observation features do not require Codex.

## Distributed files

The executable entrypoint is `opermand-client.jar` (with embedded hook/plugin/sidecar manifests `hooks/*.json`, `hooks/antigravity-sidecar.json`, `hooks/claude-plugin.json`, `hooks/codex-plugin.json`), and subcommands are `doctor`, `upload`, `status`, `record`, `watch`, `daemon`, `relay`, `ack`, and `autostart`. Server installation files and authentication caches are not included.

For automated installation and host registration, follow [the client installation guide](client-install.md). For background watch, native pickup, and receipt/claim ACK ordering, see [the completion hook guide](mcp-tools.md#running-concurrent-work-with-completion-hooks).
