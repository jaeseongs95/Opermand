# Administrator ENV editing and restart

**English** | [한국어](environment-editor.ko.md) · [README](../README.md)

On the Settings page under **Server Configuration · ENV**, load the current configuration, review your changes, and click **Save ENV**. Saving updates only the managed environment file; changes take effect after **Restart Service**. Unsaved drafts must be saved or discarded before restarting.

| Item | Behavior |
| --- | --- |
| Editable keys | Closed allowlist (`EditableEnvKey`): `BRIDGE_DISPLAY_NAME`, `BRIDGE_TARGET_DISPLAY_NAME`, `BRIDGE_UI_ENABLED`, `BRIDGE_UI_TOOL_PREFIX`, `BRIDGE_HOST_KEY_MODE`, `BRIDGE_STEP_UP_WINDOW_SECONDS`, `BRIDGE_ADMIN_SESSION_IDLE_SECONDS`, `BRIDGE_ADMIN_SESSION_MAX_SECONDS`, `BRIDGE_TRANSFER_MAX_BYTES`, `BRIDGE_TRANSFER_BUDGET_BYTES`, `BRIDGE_REQUEST_CAPACITY`, `BRIDGE_QUEUE_CAPACITY`, `BRIDGE_MAX_CONCURRENCY`, `BRIDGE_UPLOAD_SOURCE_HOSTS`, `BRIDGE_DEFAULT_TARGET`, `BRIDGE_SOURCE_URL` |
| Terminal-only keys | Authentication mode, bearer tokens (`BRIDGE_MCP_TOKEN`, `BRIDGE_ADMIN_TOKEN`), OIDC settings, listening ports, SSH targets, `BRIDGE_DATA_DIR`, and secret-store paths. Only key names are displayed in the UI; values are never exposed or mutated via the ENV editor. |
| Target file | Managed override file `<BRIDGE_DATA_DIR>/opermand-overrides.env` by default, or the explicit file configured via `-Dopermand.env.file=...` (for example `/etc/opermand/opermand.env` on Linux or `C:\ProgramData\Opermand\config\opermand.env` on Windows). |
| Backups | Owner-only backups are written under `<BRIDGE_DATA_DIR>/env-backups` (or `env-backups` next to the configured ENV file) before atomic replacement. `StartupFailureGuard` keeps a pending recovery marker until a healthy restart completes. |
| Conflicts | Optimistic revision checking (`ENV_REVISION_CONFLICT`) rejects stale saves or restarts if the file changed since it was loaded. Reload before re-applying changes. |
| Restart restrictions | Rejected while operations are running, pending approval, transferring, or under active maintenance. |
| Startup recovery | If startup fails after an ENV change, `StartupFailureGuard` restores the recorded backup before the next healthy boot. External proxy or tunnel connectivity is outside local startup verification. |
| Unknown outcome | Never auto-retry save or restart POST requests on lost responses. Query status first, and inspect `opermand.service` (Linux) or the Windows service logs from an administrator terminal if failures persist. |

## Capacity and concurrency keys

- `BRIDGE_REQUEST_CAPACITY` bounds the per-target retained request queue in memory (default `100`, integer `100`–`1000`). Completed requests remain counted during their retention window.
- `BRIDGE_QUEUE_CAPACITY` and `BRIDGE_MAX_CONCURRENCY` bound queued operations and concurrent remote executions.
- Changing capacity settings never deletes stored records or re-executes prior operations. Revert by restoring the previous value and restarting normally.

## Runtime wiring and disabling the editor

- The Java server (`opermand-server`) manages ENV editing directly via `EnvironmentFileEditor` without external root sockets or shell scripts.
- All ENV endpoints (`/api/environment*`) enforce administrator authentication, strict `Origin` checks, and symlink/reparse-point refusal. No MCP tool can read or edit ENV files.
- On Linux (`opermand.service`), static secrets live in `/etc/opermand/opermand.env` (`0600`) while runtime-editable overrides write safely under `BRIDGE_DATA_DIR` (`/var/lib/opermand/opermand-overrides.env`).
- On Windows (`packaging/windows/install-service.ps1`), the service account (`NT AUTHORITY\LocalService`) holds Modify (`M`) permission on `C:\ProgramData\Opermand\config` and owner-only Full Control on `config\opermand.env`.
- In container deployments (`docker/Dockerfile.java`), edit the protected host ENV file and recreate the container rather than relying on in-container service restarts.
- To disable the web ENV editor completely (returning `404` on `/api/environment*`), set `-Dopermand.env.enabled=false` (or `OPERMAND_ENV_ENABLED=false`) and restart `opermand.service` or the Windows service. Existing ENV files and backups are preserved.
