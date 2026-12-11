# Agent file uploads

**English** | [한국어](agent-upload.ko.md) · [README](../README.md)

Opermand separates file transfer staging from owner approval and remote placement. Files are never executed automatically and archives are never extracted. Choose the upload path that matches your client's capabilities (see [Public MCP Tool Contract](mcp-tools.md), [Agent Clients](agent-clients.md), and [PC File Transfer Client](client-files.md)):

1. **Out-of-context PC upload (`opermand-client.jar` + MCP `files`):** Recommended for local coding agents with terminal access. The Java client streams raw bytes directly from the local filesystem over owner-authenticated HTTPS and prints `{"uuid":"..."}`. The model receives only the UUID and invokes the remote MCP `files` tool (`action: "copy"` or `"move"`, `uuid`, `operationKey`, `target`, `expectedTargetRevision`, `remotePath`) under the target's file approval policy.
2. **Chunked MCP staging (`artifact-begin` → `artifact-chunk` → `artifact-status` → `artifact-finish`):** For remote MCP clients without local CLI execution. The client declares metadata (`operationKey`, target, `expectedTargetRevision`, `fileName`, `size`, `sha256`, `remotePath`), uploads base64 chunks up to 262,144 decoded bytes each, and finalizes via `artifact-finish` to submit under existing approval policy.
3. **Interactive owner file-picker card (`show-file-transfer`):** For hosts without local filesystem access. The model opens the transfer card (`show-file-transfer`), and the authenticated owner selects the local file directly in the card (`ui-upload-begin` / `ui-upload-chunk` / `ui-upload-finish`).

## Out-of-context local CLI example

```powershell
$clientJar = 'C:\tools\opermand-client.jar'
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' doctor
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' upload --file 'C:\work\artifact.bin' --operation-key 'upload-key-0001'
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' status '12345678-1234-4234-8234-123456789abc'
```

Supply credentials via `--token-file`, `--token-stdin`, `OPERMAND_DEVICE_TOKEN`, or `cloudflared` access token integration—never on the command line or in logs. See [Client Installation](client-install.md) for platform setup.

## Target revision binding

Every upload request (`files` `copy`/`move`, `artifact-begin`, or owner file API) binds to the target's current `expectedTargetRevision` obtained from `targets` (or `/api/targets`). If the target configuration changed or the target is disabled, admission fails before allocating storage or queuing execution.

## External upload source allowlist (`BRIDGE_UPLOAD_SOURCE_HOSTS`)

When host-supplied remote file URLs are enabled, `BRIDGE_UPLOAD_SOURCE_HOSTS` controls which exact hostnames or leading `*.domain` patterns are trusted (empty by default, disabling external URL ingestion):

```dotenv
# /etc/opermand/opermand.env (Linux) or config\opermand.env (Windows)
BRIDGE_UPLOAD_SOURCE_HOSTS=files.example.test,*.downloads.example.test
```

- A leading `*.domain` matches one or more subdomain labels at any depth and excludes the apex (`*.example.com` matches `a.example.com` and `a.b.example.com`, not `example.com` or `badexample.com`). Bare `*`, internal wildcards, URLs, IP addresses, and ports are rejected.
- Only HTTPS/443 endpoints resolving to public DNS addresses are permitted; connections are pinned to validated IPs, and redirects and compressed responses are refused.
- After editing `/etc/opermand/opermand.env`, restart `opermand.service` under maintenance mode while preserving existing secrets and keys. In container deployments (`docker/Dockerfile.java`), update the protected host ENV file and recreate the container without adding a Docker socket or extra privileges.

## Limits and cancellation

- **Per-file cap:** 64 MiB default (`BRIDGE_TRANSFER_MAX_BYTES`).
- **Global staging budget:** 512 MiB default (`BRIDGE_TRANSFER_BUDGET_BYTES`). Staging reserves capacity upfront and releases it on error, size mismatch, expiration, or cancellation.
- **Timeouts & disconnect handling:** HTTP disconnects, service shutdowns, and deadlines clean up incomplete staging and release capacity reservations.
- **No automatic replay:** Pending approvals expire according to policy, and restarts never automatically restore or re-execute uncertain or incomplete transfers. Query the existing UUID (`files` `stat`) or operation ID (`observe`) instead of re-submitting with a new key.
