# Managing Multiple SSH Targets

**English** | [한국어](multi-targets.ko.md) · [README](../README.md)

A single Opermand server can register up to 32 SSH targets managed by the same owner. Administrators can declare static targets in `BRIDGE_TARGETS` inside `/etc/opermand/opermand.env` (or `config\opermand.env` on Windows) paired with SSH profiles, or manage dynamic targets directly from the Admin Console `/servers` Targets tab. Only target IDs are passed to models and cards.

```dotenv
BRIDGE_TARGETS=[{"id":"test","displayName":"Staging Server","readProfile":"test-read","writeProfile":"test-write","credentialRevision":"v1"},{"id":"app","displayName":"Application Server","readProfile":"app-read","writeProfile":"app-write","credentialRevision":"v1"}]
BRIDGE_DEFAULT_TARGET=test
```

Each static profile pair must share the same `host`, `port`, `user`, authentication reference, jump host, and `trustedHostKey`, with `readOnly=true` on the read profile and `readOnly=false` on the write profile. Startup rejects duplicate profiles or colliding `host`/`port`/`trustedHostKey` bindings across different targets. Credentials stay in protected SSH config or the encrypted `/secrets` vault. Bump `credentialRevision` (for example to `v2`) whenever rotating keys or passwords.

A target's `platform` is `linux` (default) or `windows`. For Windows targets, set `"platform":"windows"` and configure Windows `workdir` and optional `pythonExecutable` on the target entry rather than POSIX `workdir` on the SSH profile. See [Windows target registration](windows-targets.md) for Windows OpenSSH prerequisites and ACL constraints.

Target IDs, profile names, and credential revisions use 1–32 characters starting with a lowercase ASCII letter followed by lowercase letters, digits, `_`, or `-`. Display names allow up to 80 UTF-16 code units without control or format characters and are treated as public metadata. Entries with `enabled:false` remain visible in listings but cannot be selected or executed.

If `BRIDGE_TARGETS` is configured without `BRIDGE_DEFAULT_TARGET`, every new operation must specify `target` explicitly. Invalid or disabled targets are rejected without falling back to another server.

## MCP Tool Selection & Capabilities

- `targets` returns each target's ID, display name, enabled state, `targetRevision`, default target, `platform`, and `capabilities` (command execution, file transfer, elevated transfer, `python-source-v1`, command-name pre-approval, and GUI desktop availability).
- Select a target by ID (and bind `expectedTargetRevision`) on `submit` (`kind: "command"`, `"source"`, or `"download"`), `files` (`copy`/`move`), `artifact-begin`, `desktop-open`, and `show-file-transfer`.
- Status queries (`observe`), cancellations (`cancel`), approvals, denials, and downloads (`artifact-read`) always bind to the target recorded on the operation ID—changing the view filter in the Admin Console never alters the approval target.

## Dynamic Target Persistence vs. ENV Changes

Environment file changes require a service restart, whereas dynamic target additions, edits, enable/disable toggles, and removals saved through the Admin Console `/servers` Targets tab persist in the database and hot-reload live without restarting `opermand`. Optional write-only private keys, passwords, and passphrases entered in the UI are encrypted with AES-256-GCM under `BRIDGE_DATA_DIR` and are never readable back through the UI or API. After a restart, persisted dynamic targets reload automatically while prior in-memory tickets are invalidated. Mid-operation target profile changes are rejected before execution.

## Concurrency, Quotas, and Isolation Boundaries

- Default concurrency limits are 1 remote execution per target and 2 concurrent executions globally (`BRIDGE_MAX_CONCURRENCY`).
- File transfers share the 64 MiB default per-file cap (`BRIDGE_TRANSFER_MAX_BYTES`) and 512 MiB default global staging budget (`BRIDGE_TRANSFER_BUDGET_BYTES`) across all targets. Budgets do not multiply per target. Sending one file to two servers requires separate transfer requests and approvals for each.
- Maintenance can be reserved only after active operations and transfers drain across all targets. On shutdown, new intake stops and in-flight operations are awaited without automatically re-executing uncertain outcomes.
- A single Opermand instance shares credentials, storage, and audit databases across all targets; per-target policy separation is not OS/process isolation. Servers belonging to different administrative owners or requiring strict fault/compromise isolation must run separate Opermand instances. Multi-instance shared queues, direct server-to-server copy, and batch approval are not supported.

## Unified Administrator UI

- From a single admin URL, view pending, running, and failed counts across all targets and narrow lists with server cards or the target filter. Refreshing the UI does not open SSH connections or run remote health checks.
- The **Request Filter Target** in Approvals/History and the **Policy Editor Target** in Settings are independent. Targets sharing the same display name are disambiguated by `[target ID]`, and prior review/OK confirmations are never reused across target switches.
- **Server Configuration · ENV** and service restarts apply bridge-wide to all targets on the instance. Multi-target names are set via `displayName` in `BRIDGE_TARGETS` (or `/servers`), whereas `BRIDGE_TARGET_DISPLAY_NAME` applies only to single-target setups.
- Policies for disabled, deleted, or revision-changed targets appear as inactive and are preserved intact when saving policies for other active targets. `enabled:false` temporarily pauses a target; delete policies explicitly to revoke permissions or bump `credentialRevision` when rotating credentials.
- Approval POSTs, policy saves, ENV saves, and restarts never auto-retry, and policy/ENV/key drafts are never persisted in browser storage.
