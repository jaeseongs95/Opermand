# Vendor-independent secret management

[한국어](secret-management.ko.md) · [README](../README.md)

Secret provisioning is isolated behind the `resolve(secret://provider/name)` port. The application receives a read-only port, and the store has no knowledge of model URLs, SDKs, or SSH approval policies. POSIX local-file and read-only Vault KV v2 adapters are provided.

Management functions live in the server administrator CLI. No raw secret lookup or registration tools are added to HTTP or MCP. Key values are registered only via hidden input in an administrator terminal and are never accepted via command arguments, piped stdin, or file-transfer cards. Outputs of `list`/`status`/`set`/`delete` contain only references, revisions, and states; there is no `get` command that prints raw values. Because the reference name itself is public metadata, never put secrets inside reference names.

## Native server usage

Create the store inside the existing private parent directory of the installed service account `mcpbridge`. The commands below contain only reference names; key entry and confirmation are performed by the user in their authenticated administrator terminal.

```sh
sudo -u mcpbridge /opt/ssh-approval/node/bin/node /var/lib/ssh-mcp/app/approval-bridge/scripts/manage-secrets.mjs --store /var/lib/ssh-mcp/.local/share/ssh-mcp/secrets init
sudo -u mcpbridge /opt/ssh-approval/node/bin/node /var/lib/ssh-mcp/app/approval-bridge/scripts/manage-secrets.mjs --store /var/lib/ssh-mcp/.local/share/ssh-mcp/secrets set secret://local-file/model-safety-api-key
```

In `/etc/ssh-mcp-approval-bridge.env` managed by `root`, enter the reference settings below instead of the secret value. Activation and restart follow the server owner's procedure. Because an existing `JEV_API_KEY` takes precedence via the compatibility path, administrators must separately verify retention and revocation of the old value when switching to references.

```dotenv
BRIDGE_SECRET_STORE_DIR=/var/lib/ssh-mcp/.local/share/ssh-mcp/secrets
BRIDGE_JEV_KEY_REF=secret://local-file/model-safety-api-key
BRIDGE_JEV_ENABLED=true
BRIDGE_JEV_MAX_CALLS=100
```

Replace the final part of the management command with `status secret://local-file/model-safety-api-key`, `list`, or `delete secret://local-file/model-safety-api-key` to check status, list entries, or delete a reference. Running `set` on the same reference replaces it with a new revision. Because the application reads values at startup, restart the service after replacement or deletion. This CLI does not automatically revoke the previous value in a running process or at the provider. Do not inspect raw values through chat or tool output.

## Vault KV v2 usage

Have a Vault administrator prepare a token permitted only to `read` a single KV v2 path `secret/data/model-safety-api-key`. Do not grant key write, delete, or token management permissions to the service. The KV data format is `{"value":"<admin-registered-model-key>"}`. Register the actual value with your Vault management tool and never send it in chat.

Using the hidden-input CLI above, register the Vault token under the reference `secret://local-file/vault-reader-token`. Add only the following public settings to ENV. If an existing `JEV_API_KEY` is present, that value takes precedence.

```dotenv
BRIDGE_SECRET_STORE_DIR=/var/lib/ssh-mcp/.local/share/ssh-mcp/secrets
BRIDGE_VAULT_URL=https://vault.example.test
BRIDGE_VAULT_MOUNT=secret
BRIDGE_VAULT_TOKEN_REF=secret://local-file/vault-reader-token
BRIDGE_JEV_KEY_REF=secret://vault/model-safety-api-key
BRIDGE_JEV_ENABLED=true
```

The URL must be an HTTPS origin with no path, credentials, or query, and `mount` and reference names allow only single-segment names. The token reference must be `local-file`. TLS uses Node's CA and hostname verification. Manage private CAs via the operator's Node trust settings for the service, and never disable certificate verification. These connection settings are initial server configuration separate from the supported fields in the admin ENV editor UI.

Only the latest KV version is read at startup. After rotating, deleting, or destroying a model key or revoking a Vault token, restart the service so the previous model key is cleared from the running app. When the latest version is soft-deleted, older versions are not read instead. Revoking a Vault token blocks Vault reads, which is distinct from revoking an already-read model key at Jev; when immediate blocking is required, also revoke the key at the model key issuer and restart the service. Secure erasure of JavaScript memory is not guaranteed.

Reads are restricted to a single origin with no redirects or retries, enforcing a 5-second total network deadline and limits of 16 KiB for headers, 64 KiB for body, and 16 KiB for the model key. Failures, permission denials, malformed responses, and missing keys are treated as an unconfigured model without placing raw responses or tokens into errors. Model-dependent auto-approval does not gain permission, while explicit user-registered pre-approvals continue to follow existing rules.

Before switching, keep the existing ENV and secret references in an operator-protected backup. When reverting to older code that does not support Vault, restore `BRIDGE_VAULT_*` settings and `BRIDGE_JEV_KEY_REF` to the legacy settings supported by that code as well. Older config parsers may reject the new keys, so reverting code alone does not guarantee configuration compatibility. This adapter does not automatically restore or delete ENV, model keys, or Vault data.

## Local file storage and failure boundaries

The store directory and its immediate parent must be canonical `0700` directories owned by the current effective UID, and each record must be a `0600` regular file. Every ancestor up to `/` must be a real directory owned by `root` or the current UID. Group/other write permission is allowed only on sticky directories (protecting owned entries under `/tmp`). Symlinks, extra hardlinks, mismatched UIDs, and looser permissions are rejected. Permission guarantees of this first backend target POSIX environments; this backend is not enabled on Windows.

Writes and deletions are serialized via `.write-lock`. The new file is fsynced, renamed, and the directory is fsynced. Readers see either the complete previous record or the complete new record. A sync failure after rename/delete or a lock cleanup failure after a successful operation produces `commit_uncertain`; do not automatically retry, and check the revision with `status`. If both an operation error and a cleanup error occur, the original operation error is preserved. After a failure or forced process termination, a lock or `.pending-` file may remain; locks are never bypassed automatically, and only an administrator should clean up such leftover files after confirming no active writer exists.

This backend is a local store protected by OS permissions; it does not provide disk encryption, encrypted backups, secure erase, isolation against same-UID/root compromise, or JavaScript memory zeroization. Backup and recovery follow the operator's secret management policy. Default `.gitignore` excludes store contents from ordinary `git add`, and the packager rejects builds if `secret-record` JSON is detected; these are not controls against forced `git add` by privileged users or copying in another format. Never copy cloud network secret placeholders into this store.

Provider failures or missing keys are treated as Jev unconfigured. No new execution permissions or owner-approval bypasses are introduced, and key registration success, code installation, real model calls, and model quality verification must each be confirmed separately.
