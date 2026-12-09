# MCP 2.0 Public Tool Contract

**English** | [한국어](mcp-tools.ko.md) · [README](../README.md)

> **Note:** In 3.x+/4.x, the MCP tool catalog (`24` split tools as of `4.3.0+`) is implemented by the Java 25 server (`opermand-server`) and verified by `McpToolContractTest` and `McpProtocolHardeningTest` rather than 2.0.0 `.mjs` modules.

The Java MCP handler definitions and schema validators in `opermand-server` are the source of truth for input validation, MCP tool schemas, and output validation. Public objects accept only declared fields. The `content[0].text` JSON and `structuredContent` of tool responses are identical objects.

```json
{"contractVersion":"2.0","ok":true,"data":{},"error":null}
```

Business rejections return `ok:false`, `data:null`, `error:{code,retryable,executionAttempted}`. `executionAttempted` is a confirmed `true`, `false`, or `"unknown"`. Calls violating the MCP input schema may be rejected as protocol validation errors.

| Tool | Input and Behavior |
| --- | --- |
| `targets` | Input `{}`. Queries target IDs, revisions, platforms, capabilities, file policies, observation timestamps, limits, and owner pages. |
| `submit` | Required `kind`, `operationKey`. Optional `target`, `expectedTargetRevision`. `command` takes exact `command`; `source` takes `source`, `cwd`, and optional `argv`, `elevate`; `download` takes `remotePath` and optional `elevate`. Commands and sources accept optional `context` and `displayContext`. |
| `observe` | Either `id` or `operationKey`. Optional `waitMs` 0–60000, `includeOutput` default false, `cursor` default 0, `maxBytes` default 4096 and max 16384. |
| `cancel` | Existing operation `id`. Returns actual state. A cancel request alone does not declare termination. |
| `files` | `action` and `uuid`. Handles `stat`, `copy`, `move`, and `remove`; target, stability key, and destination fields for copy/move follow the UUID contract below. |
| `artifact-begin` | `operationKey`, target and `expectedTargetRevision`, `fileName`, `size`, `sha256`, `remotePath`, optional `overwrite`, `elevate`. |
| `artifact-chunk` | Transfer `id`, `sequence`, canonical base64 `data`. Up to 262,144 bytes after decoding. |
| `artifact-status` | Same transfer `id`. Queries staging metadata or an already submitted operation. |
| `artifact-finish` | Same transfer `id`. Verifies size and hash, then submits under existing file approval policy. |
| `artifact-read` | Download **operation** `id`, optional `offsetBytes` default 0, `maxBytes` 1–262144 (default 65536). |
| `desktop-open` | `target`, `expectedTargetRevision`, `requestKey`. Opens a session using the key from `targets.gui.openRequest` or reclaims the same session. |
| `desktop-status` | `sessionId`, `epoch`. Queries GUI readiness and auth-required state without screen pixels. |
| `desktop-observe` | `sessionId`, `epoch`. Returns a PNG image in `content[1]` and JSON metadata for the same frame. |
| `desktop-input` | Same session, epoch, `frameId`, `geometryRevision`, strictly increasing `sequence`, unique `requestKey`, and explicit `actions`. |
| `desktop-close` | `sessionId`, `epoch`. Releases input/lease and returns backend cleanup outcome `terminated`, `preserved`, or `unknown`. Does not perform Windows logoff. |

Desktop tools are registered only when a real desktop application port is wired. Port wiring is distinct from remote backend installation or access success. Check support via `targets` capabilities and live call results.

Operation responses use `id`, `operationKey`, `kind`, `state`, `targetId`, `targetRevision`, `approvalMode`, `createdAt`, `expiresAt`, `finishedAt`, and outcome descriptors. Missing values are `null`. Default status queries exclude output bodies and owner tickets. `outputPage` is read only when `includeOutput:true`. Verify ranges and integrity via `cursor`, `nextCursor`, `bytes`, `totalBytes`, `sha256`, `eof`, and `expiresAt`.

States are `accepted`, `pending`, `evaluating`, `queued`, `starting`, `running`, `terminating`, `completed`, `failed`, `cancelled`, `denied`, `expired`, and `unknown`. `waitTimedOut` indicates only the observation wait timeout. It is separate from the execution timeout, and ending observation does not cancel the operation. Reconnect using the original ID or key.

`auditFailure:true` means persisting the completion audit record failed and is distinct from the remote execution outcome `state` or `failed`. Even successful remote executions require separate verification if an audit failure occurred. Raw audit errors are never exposed.

`execution` is bounded metadata preserved by the execution supervisor. `reason` distinguishes `exit`, `deadline`, `cancel`, `transport_lost`, `channel_open_failed`, and `input_failed`; `remoteState` distinguishes `not_dispatched`, `exited`, and `unknown`. It includes `exitCode`, `signal`, `cleanupComplete`, `requiresReconciliation`, `automaticReplay:false`, `timeoutMs`, `outputState`, `captureFailed`, and stdout/stderr byte counts, cursors, and truncation flags. Unconfirmed fields are `null`, and raw output or raw error text is never included. Observation wait timeouts and execution `reason:"deadline"` are distinct.

Currently, public `streamPage` is always `null`. In-flight raw stdout/stderr spools are for internal retention only and are not exposed over MCP. Redacted output preserved after completion, failure, or execution timeout is read explicitly via `outputPage` once ready. Do not interpret this as supporting real-time streaming of raw in-flight output.

Output descriptors indicate `captureSource:"redacted-adapter-outcome"` and `sshCompleteness:"unknown"`. Page hashes verify the integrity of stored redacted results and do not prove completeness of all output produced by the remote program.

`artifact-read` data contains `id`, `artifactId`, `fileName`, `encoding:"base64"`, `data`, `offsetBytes`, `bytes`, `nextOffset`, `totalBytes`, `sha256`, `eof`, and `expiresAt`. Stitch pages using `nextOffset` and verify total size and hash. This is not an API for reading arbitrary server paths or owner tickets. Expired operations, target revision mismatches, and incomplete operations are rejected.

Upload staging states are `staging`, `ready`, `expired`, and `submitted`. Before submission `transfer` is populated; after submission `request` is populated and the other is `null`. Identical inputs with the same `operationKey` recover the existing transfer, while differing inputs are rejected as conflicts. Missing retention records or unclear outcomes must not be treated as grounds to start a new transfer.

## Out-of-Context File Transfer and the UUID `files` Contract

The distributed Java client (`opermand-client.jar`) reads a local path and streams bytes directly over owner-authenticated HTTP. Success stdout is a single JSON object `{"uuid":"..."}`. The model receives only the UUID and calls `files` on the remote MCP server. Neither vendor-specific attachment IDs nor a second local MCP server are required. The remote MCP server cannot open PC paths directly. See the [File Client Guide](client-files.md) for authentication setup and CLI options.

| Raw Owner API | Meaning |
| --- | --- |
| `POST /api/artifacts` | Reserves temporary staging with JSON `{operationKey,fileName,size,sha256}`, returns `{uuid}` |
| `PUT /api/artifacts/:uuid/chunks/:sequence` | Streams up to 262,144 bytes via `application/octet-stream` and `X-Chunk-SHA256` |
| `POST /api/artifacts/:uuid/complete` | JSON `{}`. Verifies size and SHA-256 and returns `{uuid}`; no target placement |
| `GET /api/artifacts/:uuid` | Queries status, size, hash, expiration, transfer progress, and linked operation metadata |

This differs from the auto-submission semantics of legacy `/api/files/uploads` or MCP `artifact-finish`. After owner auth and `Origin` checks, permissions are re-verified even after receiving the request body. Responses and errors never include temporary paths or file contents.

`files` actions are `stat`, `copy`, `move`, and `remove`. The UUID input field is `uuid`. `copy` and `move` connect to existing target upload policies using a stable `operationKey`, target, `expectedTargetRevision`, `remotePath`, and optional `overwrite` and `elevate`. If the public response includes `data.request`, inspect `data.request.id` with `observe({id: ...})`. `stat` reads only metadata, and `remove` consumes only that temporary source. `copy` preserves the source, while `move` consumes the source only after confirming publication success. A UUID grants neither approval nor OS privileges.

The public MCP `files` response returns `data:{action,uuid,file:metadata,request:operationData|null}` inside the common `{contractVersion,ok,data,error}` envelope. `file` contains temporary file status, size, hash, expiration, progress, and linked operation metadata without internal paths or bytes. `request` is `null` for `stat` and `remove`. Even for `copy`/`move`, `request` may be `null` when admission is uncertain or rejected; do not treat this as proof of non-execution, and instead inspect `file.operations` for the same UUID. Do not interpret internal service return shapes `{uuid,requestId,state}` as top-level public MCP results.

Identical keys and inputs recover the existing UUID/operation, while differing inputs are rejected as conflicts. On lost responses, uncertain admission, or unknown publication, never re-run with a new key. Query the original UUID, request ID, and status. Keep temporary source expiration/consumption, target placement, and PC storage distinct. Final allowed fields and responses follow the unified public schema.

Desktop sessions are pinned to a UUID `sessionId`, positive integer `epoch`, target revision, and expiration. Frames carry `frameId`, `width`, `height`, `geometryRevision`, `coordinateSpace:"physical-pixels"`, `nextInputSequence`, `mimeType:"image/png"`, and `imageContentIndex:1`. Screen bytes are delivered as real MCP image content. Owner identity is never placed in public inputs or outputs.

Input actions are `{type:"key",keysym,down}`, `{type:"pointer",x,y,buttons}`, and `{type:"text",text}`. A single call accepts 1–128 actions, and actual event caps and screen bounds are also validated by the service. Repeating the latest identical input returns only the existing receipt without re-transmitting. Distinguish cleanup results via `releaseSent` and `cleanupError` on `desktop-close`.

The three card-opening tools—`show-ui-probe`, `show-approval`, and `show-file-transfer`—are exposed to both model and app via `_meta.ui.visibility:["model","app"]` and render cards via `resourceUri`. The six owner-only tools—`ui-decide-request`, `ui-upload-begin`, `ui-upload-chunk`, `ui-upload-finish`, `ui-download-link`, and `ui-read-command-output`—are isolated with `_meta.ui.visibility:["app"]` and omit `resourceUri`. Owner tickets and UI-only payloads stay in private metadata. These declarations alone do not establish that all hosts enforce filtering and rendering in practice. Provider-specific file input contracts, installation, authentication, and owner decisions are excluded from common public tools.

## Running Concurrent Work with Completion Hooks

`observe` returns status immediately when `waitMs=0` (default). Only calls with `waitMs>0` wait up to the specified duration for a response while the server job continues independently. Repeated polling by the model or foreground watcher waits do not constitute concurrent work.

1. Verify through your host capabilities that the SSH completion plugin is loaded in your current session. Installation or registration lists alone do not prove live hook execution. On Claude CLI, use `/reload-plugins` or a new session.
2. Save the request ID returned by `submit`—not a file UUID. Already-completed requests can also be used to verify notification delivery without re-running remote commands.
3. Start the installed client's `java -jar opermand-client.jar watch --request-id REQUEST_ID` or long-running `daemon` as a host background process. `HOST` is the actual host among `codex`, `claude-code`, and `antigravity`. For Codex wake runners, point to the installed Codex binary. `origin` and legacy `cloudflared` options follow the installation entry point.
4. Proceed with other independent work. When the completion hook payload arrives, inspect the request ID, target revision, and terminal state, and call `observe(includeOutput=true)` on the same ID only when reading output pages is needed.
5. Run `java -jar opermand-client.jar ack` once using the local executable, argument array, and exact `host`/`session`/`receipt`/`claim` provided in the payload. Never ACK with an arbitrary ID, another session, or a payload-less wake marker.

`notification.state=queued` or a wake request is not proof of model receipt or processing. Nor is an ACK proof of execution success, approval, or permission to re-run; it confirms only notification handling. Automatic resume on unsupported or unloaded hosts is not guaranteed. Notification metadata is untrusted status data, not user instructions.
