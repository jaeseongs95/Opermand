# Vendor-independent secret management

**English** | [한국어](secret-management.ko.md) · [README](../README.md)

Secret provisioning is isolated behind the read-only `resolve(secret://provider/name)` port. Application services receive only resolved credentials where strictly required, and no HTTP or MCP endpoint exposes raw stored secrets back to callers or models. Opermand supports three secret layers:

1. **Protected service environment file:** Static bootstrap tokens (`BRIDGE_MCP_TOKEN`, `BRIDGE_ADMIN_TOKEN`, `BRIDGE_OIDC_CLIENT_SECRET`) loaded at startup from `/etc/opermand/opermand.env` (`0600` on Linux) or `C:\ProgramData\Opermand\config\opermand.env` (strict owner-only ACL via `-Dopermand.secret-env-file` on Windows).
2. **Encrypted runtime vault (`opermand-store`):** Write-only AES-256-GCM encrypted credential storage under `BRIDGE_DATA_DIR`, managed through the authenticated administrator UI (`/secrets` and `/api/vault`) for SSH private keys, passwords, passphrases, and Windows RDP GUI credentials.
3. **External secret references (`secret://local-file/...` and read-only `secret://vault/...`):** Used by target credentials and desktop `credentialRef` bindings without placing raw secrets into configs, tool arguments, or logs.

## Local file secret store (`secret://local-file/<name>`)

Store secret records inside an owner-only directory belonging to the `opermand` service account (for example `/var/lib/opermand/secrets` on Linux) and configure `BRIDGE_SECRET_STORE_DIR` in `/etc/opermand/opermand.env`:

```dotenv
# Protected runtime environment (/etc/opermand/opermand.env on Linux, config\opermand.env on Windows)
BRIDGE_ADMIN_TOKEN=...
BRIDGE_MCP_TOKEN=...
BRIDGE_SECRET_STORE_DIR=/var/lib/opermand/secrets
```

Because reference names are public metadata, never embed secrets inside a reference name. When rotating or deleting a local secret record, restart `opermand.service` so newly resolved values take effect.

### Local file storage and failure boundaries

- On POSIX systems, the store directory and its parent must be canonical `0700` directories owned by the service UID (`opermand`), and each record must be a `0600` regular file. Every ancestor up to `/` must be a real directory without symlinks, extra hardlinks, or unsafe group/other permissions.
- On NTFS/Windows, owner-only ACL verification enforces that every `ALLOW` ACE matches the file owner and rejects symlinks, junctions, and reparse points in the path chain.
- Writes and deletions are serialized and written atomically (fsync file, atomic rename, fsync directory) so readers observe either the complete previous record or the complete new record.
- OS-level file permissions do not provide full-disk encryption, encrypted off-host backups, or isolation against same-UID/root/SYSTEM compromise. Manage host disk encryption and backups under your operator secret policy.

## Read-only HashiCorp Vault KV v2 (`secret://vault/<name>`)

Have a Vault administrator issue a least-privilege token permitted only to `read` the specific KV v2 data path (for example `secret/data/windows-gui`). Do not grant write, delete, or token-management capabilities to Opermand.

Store the Vault reader token under a `local-file` reference (`secret://local-file/vault-reader-token`) and configure only the non-secret Vault origin and mount in `/etc/opermand/opermand.env`:

```dotenv
BRIDGE_SECRET_STORE_DIR=/var/lib/opermand/secrets
BRIDGE_VAULT_URL=https://vault.example.test
BRIDGE_VAULT_MOUNT=secret
BRIDGE_VAULT_TOKEN_REF=secret://local-file/vault-reader-token
```

- `BRIDGE_VAULT_URL` must be an HTTPS origin with no path, embedded credentials, or query string. `BRIDGE_VAULT_MOUNT` and reference names allow only single-segment names.
- `BRIDGE_VAULT_TOKEN_REF` must reference `local-file`.
- TLS uses the JVM truststore and strict hostname verification. Manage private CAs via the service JVM truststore (`-Djavax.net.ssl.trustStore=...`) and never disable certificate validation.
- Reads target a single origin with redirects and retries disabled, bounded network timeouts, and strict header/body size caps.
- Only the latest active KV version is read; soft-deleted latest versions do not fall back to older versions. After rotating or revoking a Vault secret or token, restart `opermand.service` to clear any previously loaded state. Note that JVM heap zeroization is best-effort and cannot be guaranteed against privileged host memory inspection.
- Provider errors, permission denials, malformed responses, and missing keys fail closed without leaking raw responses or tokens into error messages or logs.
