# Using Standard MCP Clients

[한국어](agent-clients.ko.md) · [README](../README.md)

The 2.0 public contract uses AI-provider-independent JSON inputs and responses. Commands, raw Python source, file operations, and GUI actions are handled over remote MCP. When automatically selecting and transferring PC files, the distributed client uploader reads the file directly, sends it over HTTP, and returns only a UUID. The model never re-emits file bytes as base64. If a host connected only via remote MCP does not provide PC file reading, the server cannot synthesize that capability. Check `targets` for actual supported targets and limits.

Responses include `contractVersion`, `ok`, `data`, and `error`. Parsing `content[0].text` as JSON produces the same object as `structuredContent`, so text-only clients can also read the same states, page offsets, and hashes. Detailed fields are documented in the [MCP tool contract](mcp-tools.md).

## Submitting and observing operations

`submit` accepts `command`, `source`, or `download` depending on `kind`. Do not mix different input kinds in one request. Choose a unique `operationKey` for any request with side effects, and if the response is lost, call `observe` with the same key. Omitting `target` uses only the registered default target. Passing `expectedTargetRevision` pins the request to the target configuration you inspected.

```json
{"kind":"command","operationKey":"example-command-0001","target":"default","command":"printf hello","context":"Check standard output on the test server."}
```

Pass the exact raw command text. LF, CRLF, tabs, and multiline commands are preserved, and commands exceeding 32768 UTF-8 bytes are rejected. Do not truncate or split commands to evade review. `context` and `displayContext` are optional factual descriptions and do not require English or any specific prose format. Descriptions and `operationKey` do not grant execution permission. Server policies, required risk evaluation, and owner approval continue to apply to the full command.

Python uses an explicit source contract rather than bypassing via shell strings. The target must support `pythonSource`, and the source, arguments, and absolute working directory are pinned.

```json
{"kind":"source","operationKey":"example-source-0001","target":"default","source":"print('hello')","argv":[],"cwd":"/tmp","elevate":false}
```

`data.id` returned by `submit` is the operation acceptance identifier. Successful acceptance does not mean remote execution succeeded. Check status via `observe` with the same ID.

```json
{"id":"returned-48-char-operation-id","waitMs":25000}
```

`pending` means awaiting owner decision, `evaluating` means policy evaluation, and `queued` means waiting for an execution slot. Execution may still be active during `starting`, `running`, and `terminating`. Distinguish among `completed`, `failed`, `cancelled`, `denied`, `expired`, and `unknown`. `waitTimedOut:true` in `observe` does not mean execution timeout or cancellation; continue observing with the same ID. Closing the connection also stops only that observation call.

By default, `observe` does not include the command output body. Only when needed, read pages of saved sanitized output using `includeOutput:true`. Pass `outputPage.nextCursor` from the response as `cursor` in the next call.

```json
{"id":"same-48-char-operation-id","includeOutput":true,"cursor":0,"maxBytes":4096}
```

Missing output, expired output, or an unclear outcome is not grounds for re-execution. `cancel` requests cancellation for the same ID, and the result must be judged from the returned actual state. `terminating` does not mean termination has completed.

## PC files: local uploader and existing remote MCP

When you run [the distributed `opermand-client.jar` client](client-files.md) on the PC, the local process reads allowed file paths and sends bytes directly over owner-authenticated HTTPS. The model never writes file bodies or base64, and only receives the success UUID to call `files` on the existing remote MCP connection. No second local MCP server is needed. Because MCP connection authentication does not grant PC file access, if the host does not provide local execution or file reading, the user must run the client or use that host's supported file UI.

In `files`, `stat` reads temporary metadata, while `copy` and `move` request placement using a stable `operationKey`, actual `target`, `expectedTargetRevision`, and `remotePath`. If `data.request` is present, `observe` that ID; if it is null or admission is unclear, check `file.operations` for the same UUID. `copy` preserves the staged source, whereas `move` consumes it after publication is confirmed. `remove` deletes only the temporary UUID source. Internal server staging paths are never disclosed, and a UUID does not substitute for approval or OS permissions. Follow the [public contract](mcp-tools.md#out-of-context-file-transfer-and-the-uuid-files-contract).

### Low-level artifact contract for code that already has byte access

The contract below applies when out-of-model code can already read and encode allowed bytes. For normal PC files, the primary flow is the UUID uploader above, not moving file bytes or large base64 strings through model arguments or replies.

The uploading client must already be able to read the actual file bytes through an authorized mechanism; the remote server never reads paths on the user's PC. Send the target ID and `revision` from `targets`, along with exact file size, SHA-256, and destination, to `artifact-begin`.

```json
{"operationKey":"example-upload-0001","target":"default","expectedTargetRevision":"64-char-revision-from-targets","fileName":"example.bin","size":3,"sha256":"64-char-sha256-of-entire-file","remotePath":"/tmp/example.bin","overwrite":false,"elevate":false}
```

Keep the returned `data.id` as the transfer ID. Send canonical base64 and a 0-based sequence number to `artifact-chunk`. Each chunk must decode to 1–262144 bytes. Empty files call finish without any chunks.

```json
{"id":"transfer-id","sequence":0,"data":"AP8B"}
```

Use `artifact-status` to check `received`, `sequence`, or an already submitted operation for the same transfer ID. `artifact-finish` verifies the exact size and hash and submits the upload to the file approval policy. Check remote placement by calling `observe` on the returned operation ID. If a chunk or finish response is unclear, query the same transfer ID instead of creating a new transfer automatically. Verify upload staging recovery against the actually persisted transfer state, and never treat a missing record as success.

Downloads use the same public submission tool.

```json
{"kind":"download","operationKey":"example-download-0001","target":"default","remotePath":"/tmp/example.bin","elevate":false}
```

The following is the contract for MCP client code reading a server download snapshot. Currently, standalone `opermand-client.jar` (`doctor`, `upload`, `status`, `watch`, `daemon`, `relay`, `ack`, `autostart`) has no download or save command. Saving to the PC must be performed and verified separately by authorized out-of-model code or a supported host's save UI; do not re-emit large base64 payloads in model replies.

Once the operation reaches `completed`, call `artifact-read` with the **same operation ID**. No owner download ticket or URL is needed.

```json
{"id":"download-operation-id","offsetBytes":0,"maxBytes":65536}
```

Base64-decode `data` in the response, append to the received bytes, and continue reading with `nextOffset`. After `eof:true`, receipt is confirmed only when total received size and SHA-256 match `totalBytes` and `sha256`. This API reads an approved download snapshot, not arbitrary server file paths or another file on a modified target. Do not report PC saving or agent receipt as complete solely because the server reached `completed`.

## Desktop and approval boundaries

`desktop-open`, `desktop-observe`, `desktop-input`, and `desktop-close` operate on an actual connected OS graphical desktop, distinct from web terminals or text command execution. Verify the target's actual `desktop` capability. `desktop-observe` returns an actual PNG image along with screen dimensions, frame ID, geometry revision, and next input sequence. Input is bound to the same session's `epoch`, latest frame/geometry, sequence number, and a unique `requestKey`. Do not automatically replay key, pointer, or text input, and releasing resources via `desktop-close` does not mean OS logout. Never report not-installed, unsupported, or permission-denied states as success.

Windows normal mode rejects paths outside the allowed root configured on the helper with `PATH_OUTSIDE_ALLOWED_ROOT`. Confirm the actual `allowedRoot` from the tool response and observation timestamp. Even in test mode, real OS permissions, path safety, and owner/write-permission trust checks remain enforced. Linux follows existing SSH account permissions. `elevate:true` uses only explicitly requested existing privileges and never modifies ACLs, creates new credentials, or bypasses UAC.

For `PERMISSION_DENIED`, distinguish `diagnostic.origin` between `policy` and `os`. Without diagnostics, do not assume an OS write was actually attempted. `PATH_POLICY_UNSUPPORTED` indicates a state where installed helper support must be verified. Do not automatically resubmit failures via another path or tool.

When owner approval is required, present `approval.ownerUrl` from `targets` and the existing operation ID, then call `observe`. `show-*` tools are public tools allowing an agent to request opening an owner card. Whether a card appears depends on the client's MCP Apps support; text-only CLIs must not assume a UI was displayed. `ui-*` tools are exclusively for the owner app and are not a self-approval path for agents. For PC uploads, prefer the out-of-model uploader and UUID `files` path; the common artifact contract is also available for code that already reads authorized bytes. Transfers through a shell are not blanket-prohibited, provided the caller preserves exact bytes after encoding/escaping, obtains required approvals, and prevents unauthorized exposure of credentials and file contents. Server policies and existing approval boundaries continue to apply.

Local CLIs and stdio file forwarders may be used optionally in environments where they are already authorized and installed. Do not assume availability unless separate installation, connection, and local file access have been verified. Report support for real client connections, Linux/Windows byte round trips, and desktop screens/input only with test evidence for each.

## Verifying CLI connections

The same MCP contract on the remote server is used by Codex, Claude Code, and agy. Each host requires different connection settings. For example, agy 1.4.12 in TEST used the following structure in `.agents/mcp_config.json` inside the workspace folder. Replace the URL with the actual MCP URL to connect to, and handle authentication through the host's supported procedure. Do not copy tokens or passwords into this file.

```json
{"mcpServers":{"ssh":{"serverUrl":"https://mcp.example.test/mcp"}}}
```

In this version of agy, passing `mcpServers` inside general `--settings` caused a configuration error. Also, while the workspace-folder configuration connected during actual model execution, it did not appear in `agy mcp list`. Do not judge support from list output alone; verify an actual `targets` call.

On the 2026-11-04 TEST isolated instance at commit `ea3d75ffebbf7b5c9d127150ad98a4cd9b982fec`, real command execution and UUID file copy were verified with Codex 0.166.0, Claude Code 2.1.314, and agy 1.4.12. Size and SHA-256 of all three destination files matched. Because this test used pre-staged UUIDs on the server, it does not constitute completion evidence for PC file upload, public portal authentication, or Windows GUI. For PC file transfers, use the uploader in [the client guide](client-files.md), and separately verify the installed server version and connection state.
