# Registering Windows SSH targets

**English** | [한국어](windows-targets.ko.md) · [README](../README.md)

This guide explains how to register a remote Windows OpenSSH server as an execution target on Opermand (for hosting Opermand itself as a Windows service, see [Installation Workflow](install-workflow.md) and `packaging/windows/install-service.ps1`). Windows targets support PowerShell commands, file transfers, command-name policies, and `python-source-v1` code submission while sharing administrator authentication, per-target approval, auditing, and transfer limits with Linux targets. Addresses and accounts below are fictional examples; never place real credentials or host addresses into public configs.

## Supported scope

| Feature | Windows target |
| --- | --- |
| Regular commands | Executed in Windows PowerShell 5.1 under deterministic command policy and owner approval rules |
| Read-only classification | Only argument-free `Microsoft.PowerShell.Utility\Get-Date` and `Microsoft.PowerShell.Management\Get-Location` are classified as read-only; all other commands follow the regular command approval flow |
| File upload & download | Regular SFTP/SSH file transfers using the configured SSH account with `opermand-ssh` strict path and ACL checks |
| File auto-approval & test server setting | Follows per-target owner policy. Active test mode skips only the `fileRoot` membership check while retaining path safety, real account permissions, and size limits |
| Command-name pre-approval | Conservatively matches explicit executable extensions, module-qualified commands, and literal absolute executable paths (case-insensitive) |
| Elevated file transfers & code execution | Verifies the existing SSH session's active administrator token before execution; never acquires new credentials or bypasses UAC |
| `python-source-v1` code submission | Supported when the absolute executable path of a pre-installed Python binary is registered in `pythonExecutable` |

Raw command text is capped at 32 KiB (32,768 UTF-8 bytes) and delivered verbatim over standard input to a fixed PowerShell receiver that verifies length, hash, and EOF before execution. Only the fixed launcher passed to `-EncodedCommand` stays within 8,000 characters, avoiding command-line length overflow. Oversized commands are rejected without splitting, truncation, or shell fallback. Use single-line PowerShell commands without bare CR or control characters; PowerShell profiles are not loaded.

## SSH and key preparation

A Windows OpenSSH server must already be running and permit both command execution and SFTP for the configured SSH account. Opermand does not modify `sshd_config`, default shells, firewall rules, OS accounts, or authorized-keys files. See the [Microsoft OpenSSH server configuration guide](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh-server-configuration) and [Microsoft public key management guide](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement).

- Register only the public key of the dedicated Opermand key on the Windows host, keeping the private key in a protected path on the Opermand server (for example `/var/lib/opermand/.ssh/windows_ed25519` or in the encrypted `/secrets` vault).
- Standard accounts and Administrator-group accounts use different authorized-keys locations (Administrator-group accounts default to `C:\ProgramData\ssh\administrators_authorized_keys`).
- Verify the Windows host key fingerprint through an independent trusted channel and pin it in `trustedHostKey` on both read and write profiles. Increment `credentialRevision` whenever rotating keys or passwords. Never place private keys, passwords, or tokens in chat or `BRIDGE_TARGETS`.

### SSH authentication and Windows app sign-in

Executing commands over public-key SSH does not automatically unlock Windows Credential Manager or GUI app sign-ins for the same Windows account. Password SSH passes user credentials into Windows authentication ([Win32-OpenSSH documentation](https://github.com/PowerShell/Win32-OpenSSH/wiki/SSH-remote-sessions-on-Windows)), though Credential Manager availability varies by Windows and OpenSSH version. Verify interactive app login behavior directly on the target host before changing authentication modes.

## Transfer root and ACL preparation

Windows OpenSSH target sessions run via native PowerShell `5.1+` and strict protocol parsing in `opermand-ssh`—no external Node.js runtime or separate installer script is required on Windows targets.

Prepare a dedicated transfer root directory (such as `C:/opermand-files`) on NTFS with explicit Windows ACLs (`icacls` / .NET ACL protection) granting Administrators and SYSTEM management access and the dedicated SSH account least-privilege access. Keep the SSH account's writable scope narrow so errors do not affect unrelated OS or application folders.

## Registering the target on Opermand

Add a read/write profile pair to your SSH profile configuration (do not set a POSIX `workdir` on Windows profiles; specify Windows `workdir` in the target registration below):

```toml
[[profiles]]
name = "windows-read"
host = "192.0.2.40"
port = 22
user = "portal-user"
auth = "key"
keyRef = "/var/lib/opermand/.ssh/windows_ed25519"
trustedHostKey = "VERIFIED_HOST_KEY_FINGERPRINT"
readOnly = true
announceAgent = false

[[profiles]]
name = "windows-write"
host = "192.0.2.40"
port = 22
user = "portal-user"
auth = "key"
keyRef = "/var/lib/opermand/.ssh/windows_ed25519"
trustedHostKey = "VERIFIED_HOST_KEY_FINGERPRINT"
readOnly = false
announceAgent = false
```

Specify `"platform":"windows"` in `BRIDGE_TARGETS` (or register the target dynamically in the Admin Console `/servers` Targets tab):

```dotenv
BRIDGE_TARGETS=[{"id":"windows","displayName":"Windows Target","platform":"windows","readProfile":"windows-read","writeProfile":"windows-write","credentialRevision":"v1","workdir":"C:/opermand-files","pythonExecutable":"C:/Python313/python.exe"}]
BRIDGE_DEFAULT_TARGET=windows
```

- `workdir` (optional) sets the default working directory for regular commands (use an absolute drive-letter path).
- `pythonExecutable` (optional) specifies the absolute path of a manually installed Python executable; omitting it disables `python-source-v1` code submission on that target.
- The MCP `targets` tool and Admin Console target list return `platform` and `capabilities`. Both profiles must share identical `host`, `port`, `user`, authentication reference, jump host, and `trustedHostKey`. See [Managing Multiple Targets](multi-targets.md) for full registration rules.

## Command-name policy and `python-source-v1`

- Register Windows pre-approved command names with an explicit executable extension, module-qualified name, or absolute executable path (`whoami.exe`, `Microsoft.PowerShell.Management\Get-Location`, `C:\Tools\tool.exe`). Names are up to 512 UTF-8 bytes and case-insensitive. Ambiguous expressions (`ls`, `Get-Location`, dynamic invocations) are not bypassed by name alone.
- Submitted Python source is up to 16 KiB and runs via the registered `pythonExecutable` with `-I -B -S -X utf8`. `argv[0]` is synthetic, `__file__` is absent, standard input receives the verified source followed by EOF, and `PATH` is restricted to the Python directory and Windows system directories.

## File paths, permissions, and overwrite semantics

- Use absolute drive-letter paths such as `C:/opermand-files/report.txt` (or escaped `C:\\opermand-files\\report.txt` in JSON).
- Relative paths, UNC/device paths (including mixed-slash `\/` or `/\`), alternate data streams, reserved device names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`9`, `LPT1`–`9`), `.` / `..`, trailing spaces/periods, reparse points, junctions, and extra hardlinks are rejected.
- Insufficient OS permissions fail with `PERMISSION_DENIED`. Opermand never modifies existing ACLs to gain access, acquires new credentials, or bypasses UAC.
- Transfers share the 64 MiB per-file limit, 512 MiB default staging budget, and per-target concurrency limits with Linux targets. Failed or uncertain transfers are never automatically re-executed.
- Minimum Windows target prerequisites are Windows 10 1809+ or Windows Server 2019+, NTFS, and PowerShell 5.1.
- Overwrites (`overwrite=true`) preserve existing owner, DACL, integrity label, and timestamps where supported by NTFS, failing closed if atomic replacement fails. Full preservation of non-integrity SACL audit entries or alternate data streams (ADS) is not guaranteed.
- PowerShell errors fail and return the last native exit code; check intermediate exit codes inside multi-step scripts explicitly. Timeouts or disconnects do not prove remote child processes terminated—inspect state instead of auto-retrying.
