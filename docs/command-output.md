# Storing SSH Execution Output and Reading It on Demand

**English** | [한국어](command-output.ko.md) · [README](../README.md)

> This document records the 1.x contract and verification notes. For 2.0.0, use [Public MCP tool contract](mcp-tools.md), [Agent clients](agent-clients.md), and [PC file transfer client](client-files.md). Do not apply the legacy tool names and limits below to 2.0.0 calls.

Command execution responses and status lookups include an `output` reference instead of raw output text. When raw text is needed, call `read-command-output`. Reading the same reference again does not execute the SSH command. Do not automatically re-run a command even if the output has expired or the file is missing.

```json
{"outputId":"returned 48-character ID","offsetBytes":0,"maxBytes":4096,"format":"text"}
```

`content` returns only the requested slice, while `structuredContent` contains range, next offset, EOF, size, and hash metadata. Reads default to 4KiB and support up to 16KiB of UTF-8 bytes per call. Use `nextOffset` for subsequent slices. Offsets landing in the middle of a character are rejected. Responses including JSON escaping are also bounded, with worst-case body serialization around 96KiB plus metadata. There is no unbounded read-all tool.

`text` is a display representation that joins text blocks with newlines and appends JSON if `data` is present, matching the legacy screen. `json` is a snapshot preserving the adapter's `failed`, `texts` order, empty strings, newlines, and `data`. Concatenating JSON pages and parsing restores the snapshot. `sha256` is the hash of the chosen representation; the hash in the default reference is the hash of the JSON snapshot.

Clicking **View output** on cards or the admin page also displays only a bounded slice. Card bodies are received as UI-only metadata and are not copied into model completion notifications. If the view is replaced, late-arriving output responses are discarded. Within the same card controller, up to the 200 most recent items suppress duplicate completion notifications sharing the same request ID, target revision, completion state, and output reference. This does not guarantee host-wide exactly-once delivery.

## Retention Scope and Limits

Stored content is the result masked and merged (stdout/stderr) by the existing SSH adapter, indicated by `captureSource=redacted-adapter-outcome` and `sshCompleteness=unknown`. Because the upstream library can drop content due to output limits and chunked character conversion, persisting to files does not recover that loss. **Full raw SSH output preservation is not guaranteed.**

Payloads and a separate SQLite manifest are stored in a service-dedicated `command-outputs` directory under the existing transfer root. Caps are 16MiB combined for JSON and text representations per output, 128MiB total payload reservation, and 1,000 items. The manifest is bounded to 256KiB per item and a chunk list proportional to payload size. Transfer staging has a separate budget defaulting to 512MiB. Disk pre-checks require at least the output reservation plus 1MiB, though this cannot prevent another user on the filesystem from filling the disk later.

Outputs are retained for 1 hour from completion, and only expired outputs are cleaned up. If file deletion fails, the entry and capacity accounting are kept. Output expiration is separate from pending-approval expiration and durable `requestKey` records; output cleanup does not delete the command journal or execution replay protection. On POSIX, file permissions are checked for service ownership, private mode, regular file type, and single link. Windows relies on ACL inheritance from the existing private transfer root; no dedicated ACL inspection feature was added.

| Timing / State | Handling |
| --- | --- |
| Pre-execution capacity, small write, or manifest write failure | Rejected before calling SSH |
| Post-execution JSON serialization, cap, write/sync/rename, or manifest update failure | Preserves known execution success/failure; output marked unavailable. No raw fallback or automatic retry |
| Process terminated while `pending` | Output unavailable on restart. Does not assume success or re-run SSH |
| Terminated after creating reservation file but before writing manifest | Quarantined as an unavailable entry without target permissions and counted toward capacity. Service starts normally and cleans up after expiration |
| Terminated after publishing payload but before saving journal result | Keeps file, separated from `unknown` handling in command journal. File existence alone does not synthesize execution success |
| Legacy command journal raw text | Replaced with reference only after snapshot publication. On failure, DB original is preserved, external raw text is blocked, and retry is possible on restart |
| Expired, missing, or tampered file | Explicit lookup rejection; past execution and replay records remain intact |

The manifest stores format, bounds, and whole/chunk hashes bound to the private SQLite store. On read, only the 16KiB chunks overlapping the returned range are read and their buffer hashes verified; the full payload is not re-scanned on every page read. Defending against an attacker who compromises the service account or administrator and alters both payload and manifest is out of scope. Restart recovery is separate from transfer `.part` lifetimes, and unpublished output files are never recovered by re-running commands.

## Authorization and Caching

An output ID or hash is not a capability. MCP requires the existing service bearer token, and the web UI requires existing administrator authentication. Every read verifies the original target/profile/revision, enabled state, and expiration. Currently, the shared bearer token does not isolate individual user conversations. HTTP `no-store` responses are preserved.

The initial implementation uses immutable files and the OS file cache; no RAM, Redis, or status-response cache was added. Identical command strings on separate runs receive distinct output IDs, and execution, Jev evaluation, or approval permissions are never reused. Default metadata omits per-read fields such as `readAt` or `cacheHit`.

Prompt caching is separate. The plugin does not control the host's model request settings or guarantee cache hits or subscription discounts. Actual effectiveness is measured by default response serialized bytes, explicit lookup bytes, and SSH call counts, distinct from model token savings.

## External Host Observation Contract

Existing request-binding and receipt flows for `run` and `status` are preserved. New `output(requestId, range)` requires the trusted authority's `revalidateObservation(authorization, observation)` capability. Separate from the execution lease, this function must check **current observation authority** for the original request. Without this capability, output reads are rejected; execution authority is never substituted.

The adapter checks observation authority after `lookupRequest`, before status lookup, before output lookup, and before returning bytes. `observation` contains the original `requestId` and the resolved `outputId`/`targetId`/`revision`. The host must match these against the original request's trusted binding; claims in MCP responses must never be trusted as authority. The MCP port for `read-command-output` must return the full `CallToolResult` (`content` + `structuredContent`) without dropping the body. Sessions and non-serializable authority objects are never sent over MCP.
