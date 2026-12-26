# Command Policies and Deterministic Safety Rules

**English** | [한국어](command-automation.ko.md) · [README](../README.md)

In Opermand `3.0.0`+, deterministic command safety policies always evaluate automatically on every target—there is no global automation toggle (`BRIDGE_COMMAND_AUTOMATION` and external LLM/Jev evaluation keys were removed and are rejected at startup by `LegacyKeyGuard`). Administrator policies are managed on the dedicated `/settings` page while key per-target auto-approval controls (uploads, downloads, `sudo`, and command lists) remain visible on the approval view. Administrator tokens are never stored in browser storage.

## Per-Target Execution and File Policies

| Setting | Default | Behavior |
| --- | --- | --- |
| Pre-approved command list | Empty | Bypasses manual approval only when **every** parsed command name in the submitted command line is pre-registered and none appears on the deny list |
| Deny list (`deniedCommands`) | Built-in defaults | Always takes precedence over pre-approved names; matching commands are blocked or forced to owner rejection |
| `automaticSudo` | `false` | When `false`, any `sudo` invocation requires explicit owner approval; when `true`, inner commands inside `sudo` must still satisfy the pre-approved command list |
| `automaticUploads` | `false` | Allows creating new files on writable target paths without manual approval; overwrites (`overwrite:true`) and elevated (`elevate:true`) uploads still require owner approval |
| `automaticDownloads` | `false` | Prepares readable regular files automatically; `elevate:true` downloads also require `automaticSudo:true` |
| `sourceExecutionContract` | Disabled | Opt-in `python-source-v1` explicit source execution contract; command-name pre-approval bypasses never apply to `source` requests |

Download completion (`state: "completed"`) means the server staged the file for retrieval (`artifact-read` or browser download); it is not proof of final PC storage or agent receipt. Verify downloaded files by size and SHA-256 locally rather than re-running SSH commands.

## Deterministic Command Parsing Rules

- Server execution permissions and the deny list apply first.
- Executable command names are parsed across shell operators (`&&`, `||`, `;`, pipes, command substitutions, and statically readable `sh -c`). Plain text inside quotes is not treated as a separate command.
- Dynamic command names, unparseable shell syntax, or multi-line commands (including heredocs) never bypass manual approval by command name alone.
- Registering a program (such as `python3` or `find`) authorizes its arguments as well; inspect the built-in command risk catalog (`opermand-domain` `CommandRisks` / `command-risks.json`) during policy review before confirming OK.
- `sudo` policy controls `sudo` invocations parsed from submitted syntax; it does not grant extra OS privileges or sandbox already-allowed programs.

## Two-Step Policy Review & Save Flow

All policy mutations run exclusively through authenticated administrator HTTP endpoints with strict `Origin` checks (there is no MCP tool to modify policy):

1. `GET /api/command-policy` returns the current revision and per-target bindings.
2. `POST /api/command-policy/review` submits `{expectedRevision, policy: {targets: [...]}}` and returns risk feedback from the built-in command catalog plus a single-use `reviewToken` valid for 5 minutes.
3. `POST /api/command-policy` commits the exact reviewed policy, revision, `reviewToken`, and `acknowledged: true`.

Direct saves without review, modified candidates, stale revisions, mismatched target bindings, or expired/reused tokens are rejected. Unconfirmed review tokens clear on service restart. Per-target drafts stay in browser memory only and are discarded on reload or tab close. If a save response drops, lock editing and run a read-only refresh rather than auto-retrying POST.

## Operation Submission, `operationKey`, and Context

- Submit commands, Python sources, and downloads via MCP `submit` (`kind: "command"`, `"source"`, or `"download"`) and track status or output via `observe` (`includeOutput: true`) and `cancel`. See [Public MCP Tool Contract](mcp-tools.md).
- Display an approval card (`show-approval`) only when `state` is `pending`. When approved, `approvalMode` records `automatic` or `owner` and persists across restarts.
- `operationKey` (required on `submit`) provides idempotent lookup: repeating the exact same key, target, and payload returns the existing operation, while differing payloads fail as conflicts.
- `context` (optional factual operational rationale, up to 8,192 characters; no specific language or prose format required) and optional `displayContext` (localized display summary for admin UIs) are bound to the operation record as untrusted requester claims. Never include secrets in commands or context; sensitive-input patterns are rejected rather than truncated.
- Operations persist in the durable database (`H2` or `PostgreSQL` under `BRIDGE_DATA_DIR`). On restart, in-flight `evaluating`/`running` operations recover as `unknown` and pending approvals as `expired`, with zero automatic re-execution.

## Command Length Limits

- **Raw command text:** Up to 32 KiB (32,768 UTF-8 bytes). Oversized commands or invalid UTF-8 are rejected without truncation. LF, CRLF, and tabs are preserved verbatim; bare CR and hidden control characters are rejected.
- **Explicit Python source (`python-source-v1`):** Up to 16 KiB UTF-8 source bound by SHA-256 and fixed minimal environment (`LANG=C.UTF-8`, `LC_ALL=C.UTF-8`, `PATH=/usr/bin:/bin`).
