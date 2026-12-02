# Administrator ENV editing and restart

[한국어](environment-editor.ko.md) · [README](../README.md)

On the Settings page under **Server Configuration · ENV**, load the current file, review your changes, and click **Save ENV**. Saving modifies only the file. The new ENV takes effect after **Restart Service**. Unsaved drafts must be saved or discarded before restarting.

| Item | Behavior |
| --- | --- |
| Editable | Display name, card enablement and prefix, upload domain, transfer size and total limit, per-target request capacity, command auto-approval enablement, Jev enablement, call limit, secret reference, API key |
| Secrets | Existing keys are not returned. Leaving the replacement input blank preserves the existing value, while selecting Clear removes that ENV entry. A direct API key takes precedence over a secret reference. |
| Terminal-only | Authentication, tokens, Access owner, port, SSH targets, and file paths. Only the key names are shown in the UI. |
| Backups | Saved under `/var/lib/ssh-approval-env/backup-*.env` with root-only `0600` permissions. The pre-first-save ENV is kept as a recovery copy until a healthy restart completes. |
| Conflicts | If another administrator modifies the file, saving or restarting is rejected. Reload the file before making changes. |
| Restart restrictions | Rejected while jobs are running, pending approval, transferring, or under maintenance. This is an administrator operation separate from auto-approval of approval requests. |
| Verification and recovery | A root helper restarts only the fixed service and checks loopback health and systemd status. If startup fails after an ENV change, it restores the previous ENV and restarts. External Cloudflare connectivity is not guaranteed by this check. |
| Unknown outcome | Do not automatically retry save or restart POST requests. Query status only. If recovery or connection failures persist, inspect the service and ENV from the server terminal. |

After updating a native installation, run this once in the server administrator terminal.

`BRIDGE_REQUEST_CAPACITY` sets the upper limit on the number of requests kept in the per-target in-memory queue. The default is `100`, and only decimal integers from `100` to `1000` are allowed. Increase it only in TEST environments where needed. Completed requests also count toward this limit for one hour; retention periods for termination records and output, approval policies, single-execution per target, and the overall limit of 2 execution slots do not change. After saving, apply it using the normal restart procedure including existing preservation checks. To revert, set it back to `100` or remove this entry and restart through the same procedure. Already stored records are neither deleted nor re-executed.

```bash
sudo bash /var/lib/ssh-mcp/app/approval-bridge/scripts/configure-env-editor.sh
```

This tool installs a dedicated systemd socket and root helper. It does not change the web service user, sudo privileges, or `NoNewPrivileges`. The helper touches only `/etc/ssh-mcp-approval-bridge.env` and `ssh-approval-bridge.service`. Input is passed as JSON and never executed via a shell. The API enforces existing administrator authentication and same-Origin checks, and no ENV tool is added to MCP.

Docker and Compose do not use this native socket integration. Edit the ENV on the host and recreate the containers using your existing Compose update procedure. Custom setups that override settings via external environment variables or `BRIDGE_SECRET_ENV_FILE` are also managed from the terminal.

To disable the feature, run `sudo systemctl disable --now ssh-approval-env.socket` in the server administrator terminal. The ENV file and root backups are preserved. Restart scheduling runs via a separate timer, so disabling the socket does not cancel an already scheduled restart.
