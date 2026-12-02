# Registering Windows SSH targets

[한국어](windows-targets.ko.md) · [README](../README.md)

Register a Windows OpenSSH server with an existing bridge. On Windows targets, you can use commands, file transfers, name policies, Python source submission, and server CLIs. Hosting the bridge itself on Windows belongs to a later release scope and is not supported by this document. Administrator authentication, per-target approval, auditing, and transfer limits are shared with existing Linux targets. Addresses and accounts below are examples; never put real production addresses or credentials into public configs.

## Supported scope

| Feature | Windows target |
| --- | --- |
| Regular commands | Executed in Windows PowerShell 5.1. Subject to model evaluation or owner approval policy |
| Read commands | Only `Microsoft.PowerShell.Utility\Get-Date` and `Microsoft.PowerShell.Management\Get-Location` with no arguments are classified as read-only; all others use the regular command flow |
| File upload & download | Regular file transfers using the same SSH account and the dedicated helper |
| File auto-approval & test server setting | Existing owner policy applies. Valid test mode skips only the `fileRoot` membership check while retaining path safety, actual permissions, and size limits |
| Command name pre-approval | Conservatively recognizes explicit executables, module-qualified commands, and literal syntax for absolute executable paths; case-insensitive |
| Elevated file transfers & code execution | Checks the existing SSH connection's actual administrator token before execution; no new credential acquisition or UAC bypass |
| `python-source-v1` code submission & execution | Supported when the absolute executable path of a manually installed Python is registered on the target |
| Server agent CLI install & login status diagnosis | Supported. Managed installs and updates require trusted Node.js 22+ and npm |

Raw command text is up to 32 KiB (32,768 UTF-8 bytes) and is sent verbatim to the standard input of a fixed receiver. The receiver verifies length, hash, and EOF before executing. Only the fixed launcher passed to `-EncodedCommand` is kept within 8,000 characters, so long raw commands are never stuffed into command-line arguments. Oversized commands are rejected without automatic splitting, truncation, or fallback execution in another shell. Use single-line PowerShell commands with no newlines or control characters. PowerShell profiles are not loaded.

`Test server` is the existing permission to skip full review where allowed. On Windows it applies to regular commands, code submissions, and file transfers. When the bridge confirms `testServer=true` set by an administrator together with a valid server secret, file transfers also skip the configured `fileRoot` membership check. If the helper cannot confirm bypass support, it aborts with `PATH_POLICY_UNSUPPORTED`. Python path checks, real account permissions, path safety validation, and size limits remain enforced, and other conditions such as data transmission and request expiration follow existing policies.

## SSH and key preparation

A Windows OpenSSH server must already be running and support both command execution and SFTP using the authentication method configured on the bridge. Neither this feature nor the installer modifies `sshd_config`, the default shell, firewall rules, accounts, or authorized keys. The example below uses public-key authentication. If an SFTP-only account blocks command execution, the helper cannot be invoked. See the [Microsoft OpenSSH server configuration guide](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh-server-configuration) for server shell and SFTP setup.

Register only the public key of the bridge-dedicated key on the Windows server, and keep the private key in a protected path on the bridge. Standard accounts and Administrator-group accounts may use different authorized-keys locations; the default Administrator-group setup uses `C:\ProgramData\ssh\administrators_authorized_keys`. Preserve existing settings and manage locations and ACLs per the [Microsoft public key management guide](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement).

Verify the server host key fingerprint through a separate trusted channel and pin it in `trustedHostKey` on both profiles. When rotating keys or passwords, increment `credentialRevision` and restart the bridge. Never put private keys, passwords, or tokens into chat or `BRIDGE_TARGETS`.

### SSH authentication and Windows app sign-in are separate

Executing commands over public-key SSH does not mean the session can read GUI app sign-ins of the same Windows account. Password SSH [provides user credentials to external Windows authentication](https://github.com/PowerShell/Win32-OpenSSH/wiki/SSH-remote-sessions-on-Windows), but access to Credential Manager is not guaranteed on all Windows versions. Because there is an [OpenSSH 9.5 report of failure even with password authentication](https://github.com/PowerShell/Win32-OpenSSH/issues/2273), compare behavior directly on the target account and version. That report is not a test of `agy` itself.

Antigravity CLI provides an [official remote login flow](https://github.com/google-antigravity/antigravity-cli#authentication): launch `agy` over an interactive SSH session for the same account and open the displayed URL in your local browser to sign in. Never paste login URLs, authorization codes, or tokens into agent chat or command history. If non-interactive `agy models` reports login required, check remote login or credential store access first; do not treat it as an SSH connection failure or unconditionally disable key authentication.

Before switching authentication methods, keep the existing connection intact and compare app status queries over a separate password SSH session for the same account. Never put account passwords in tool arguments, environment dumps, or public configs. Confirming `passwordauthentication yes` alone must not be reported as completing an authentication switch or app sign-in. Update protected credential references and target revisions only after confirming both real password SSH success and app status.

## Dedicated file helper setup

Place `scripts/install-windows-helper.ps1`, `scripts/windows-file-helper.ps1`, and `scripts/windows-file-native.cs` from the repository in the same folder on the Windows target. An administrator passes the actual SSH account's security identifier to `-AccountSid` and runs the installer once with administrator privileges:

```powershell
powershell.exe -NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File .\scripts\install-windows-helper.ps1 -AccountSid S-1-5-21-111111111-222222222-333333333-1001 -FileRoot C:/portal-files
```

The installer creates only dedicated new folders and never overwrites existing paths. None of the roots may be nested inside another. Parent folders of custom paths must already exist. Do not arbitrarily reuse folders left behind after a failure or bulk-modify permissions of existing operational folders. `-InstallRoot` and `-StageRoot` are optional arguments.

| Purpose | Default path |
| --- | --- |
| Helper | `C:/ProgramData/opermand/windows-file-helper.ps1` |
| Installed files & config | `C:/ProgramData/opermand` |
| SFTP temporary staging | `C:/ProgramData/ssh-approval-transfer/incoming` |

Keep the default install and staging paths when using the current bridge's default transfer paths; changing installer arguments alone does not automatically update the bridge's invocation paths. The installer grants Administrators and SYSTEM management permissions plus read/execute to the specified SSH account on the helper and config, and modify permissions to the specified account on the file root and temporary staging root. Normal-mode file transfers are restricted inside the file root pinned at installation; exceptions in valid test mode follow the path and permission rules below. This boundary applies only to the file helper and does not isolate file access from regular PowerShell commands.

## Registering the target on the bridge

Add a read/write profile pair to the existing SSH configuration. Do not put a POSIX `workdir` on Windows profiles; set the Windows working directory using `workdir` in the target registration below. The key paths below are paths on the bridge side.

```toml
[[profiles]]
name = "windows-read"
host = "192.0.2.40"
port = 22
user = "portal-user"
auth = "key"
keyRef = "/var/lib/ssh-mcp/.ssh/windows_ed25519"
trustedHostKey = "VERIFIED_HOST_KEY_FINGERPRINT"
readOnly = true
announceAgent = false

[[profiles]]
name = "windows-write"
host = "192.0.2.40"
port = 22
user = "portal-user"
auth = "key"
keyRef = "/var/lib/ssh-mcp/.ssh/windows_ed25519"
trustedHostKey = "VERIFIED_HOST_KEY_FINGERPRINT"
readOnly = false
announceAgent = false
```

Specify `"platform":"windows"` in the `BRIDGE_TARGETS` array in the protected environment configuration. Omitting it falls back to existing Linux behavior, so never omit it for Windows targets. Preserve any existing targets in the same array.

```dotenv
BRIDGE_TARGETS=[{"id":"windows","displayName":"Windows Test Server","platform":"windows","readProfile":"windows-read","writeProfile":"windows-write","credentialRevision":"v1","workdir":"C:/portal-files","pythonExecutable":"C:/Python313/python.exe"}]
BRIDGE_DEFAULT_TARGET=windows
```

`workdir` is an optional setting that specifies the default working folder for regular commands; use a real absolute path including drive letter. `pythonExecutable` is the absolute path of a manually pre-installed Python executable; omitting it disables `pythonSource` on that target and rejects code submissions. Python is never automatically installed or substituted with another executable. For code submissions, `cwd` is specified per request.

Target config changes take effect after restarting the bridge. Both profiles must have matching host, port, user, auth reference, jump host, and host key. Different targets cannot share the same profile or host/port/host key. Full registration and revision rules follow [managing multiple targets](multi-targets.md).

`list-targets` and the admin target list return `platform` and `capabilities`. The admin UI uses actual capability data rather than blocking features solely by OS name. Only code-submission settings are disabled on targets without a Python path; name policies, model evaluation, regular files, elevation policies, and CLIs are edited per target.

## Command name policy and code execution

For Windows name policies, register names with an executable extension, module-qualified commands, or absolute executable paths such as `whoami.exe`, `Microsoft.PowerShell.Management\Get-Location`, or `C:\Tools\tool.exe`. Names can be up to 512 UTF-8 bytes and are case-insensitive. Ambiguous expressions like `Get-Location`, `ls`, or variable invocations and dynamic syntax are not approved by name alone and are routed to full command evaluation. Because registering a name allows arguments to a command parsed as literal, do not treat it as an argument restriction.

Submitted Python source is up to 16 KiB and runs via the registered executable with `-I -B -S -X utf8`. After evaluating the source and arguments, the same execution plan is used. `argv[0]` is a synthetic name, `__file__` is absent, and standard input receives the verified source followed by EOF. Only essential Windows system and user environment variables are preserved, and search `PATH` is restricted to the Python executable directory and Windows system directories. This does not prove or isolate the actual state of dependencies, files, or runtime environment.

## Server CLI

Prepare trusted Node.js 22+ and npm under that Windows account before installing or updating; runtimes are never automatically installed. Checking versions and login status of existing native binaries may not require Node, whereas JavaScript executables and managed installations do.

Managed installations are placed under `%USERPROFILE%\.ssh-approval-cli\{provider}` and use `active` in `current.json` together with the binary metadata in that version's `package.json`, without assuming a fixed `current\bin` path. Follow the sign-in instructions in the admin UI from a terminal of the same SSH account: Codex uses `login` and Claude uses `auth login`. Never enter keys or authorization codes into the portal. Installation alone does not enable auto-review or fallback evaluation.

## File paths and security constraints

For file requests, use an absolute path with drive letter such as `C:/portal-files/report.txt`. Backslash paths are also accepted, though in JSON they must be escaped like `C:\\portal-files\\report.txt`. In normal mode, paths outside the file root are rejected with `PATH_OUTSIDE_ALLOWED_ROOT`, returning the helper config's actual root as `allowedRoot`. Individual approval alone never lifts this restriction. Relative paths, UNC/device paths, alternate data streams, reserved device names, `.` / `..`, trailing spaces/periods, reparse points, hardlinks, and other paths failing safety checks are rejected even in test mode. Normal mode and uploads enforce owner and security-modification permission checks across path components, while also supporting shared folders where another account has only create-file/subfolder permission. For download sources in active test mode, folders owned by a separate GUI account are also handled using the actual SSH token's read permissions: instead of requiring list or ACL-read rights on the parent, the helper pins a handle with traverse and read-attributes rights and preserves path safety via relative opening, final real-path comparison, and parent re-verification before reading. Owner and writer checks on the install and temporary staging paths are still enforced in test mode. The helper opens files relative to the verified parent handle and renames atomically within the same parent. From the moment of creation, new files use a protected DACL accessible only to the SSH account, SYSTEM, and Administrators, so they do not inherit file read/write ACEs from the parent. Writer restrictions on the dedicated temporary staging folder remain enforced. The helper never modifies ACLs of existing folders or files to gain access.

Insufficient file permissions fail with `PERMISSION_DENIED` even in test mode. The helper never automatically modifies ACLs, acquires new credentials, or triggers or bypasses UAC. Elevated execution uses only an active administrator token of the existing SSH account on requests that explicitly specify `elevate:true`. Even if file-root access fails or the test-mode secret is revoked, temporary file cleanup on the original connection is still attempted separately, and cleanup failures are reported under the rules below.

Uploads are staged via SFTP and committed only after the helper verifies size, hash, path, and permissions. Downloads likewise read only regular files prepared by the helper. The 64 MiB per-file limit, global staging budget, and per-target execution limits are shared with Linux targets. The actual transfer must match the approved request's target, revision, and file metadata, and failures or uncertain outcomes are never automatically re-executed.

If policy, expiration, or maintenance state changes mid-transfer, new publishing or receiving is blocked, and temporary files for that transfer are cleaned up only when the original target, profile, and active connection remain intact. If the connection or target changed or the cleanup response could not be confirmed, do not report success: use `remoteCleanup: "unconfirmed"` and `transferId` in the result to check the transfer state and temporary files on the original target, and never auto-clean over a different connection or auto-retry the transfer.

Regular commands run under the SSH account's privileges. Connecting as an Administrator account trusts that account's privileges and provides no separate isolation or privilege reduction. Prepare a dedicated least-privilege account and file root, and inspect approved targets, commands, and file paths. Registration success or a connected status in the admin UI does not mean a real SSH/SFTP round-trip test has passed.

## Supported environments

Minimum prerequisites for remote file transfers are Windows 10 1809 or later or Windows Server 2019 or later, NTFS, and PowerShell 5.1. Automated tests run on Windows Server 2025 with both PowerShell 5.1 and PowerShell 7; this does not mean real operation on older OS versions has been verified. Operations are rejected if the filesystem or atomic replacement capability is unsupported, without falling back to unprotected handle-releasing replacements.

## Execution results and permission scope

PowerShell errors are treated as failures and return the exit code of the last native program. This does not guarantee that every earlier program in an arbitrary script succeeded; check exit codes individually inside scripts when each program's success matters. Character encoding of native program output itself is not forced.

Timeouts or SSH disconnects do not prove that remote processes and their children have terminated. When state is uncertain, inspect the outcome rather than auto-re-executing. Even if a response is lost after file replacement, the destination may already have been modified. `overwrite=true` means replacing the file at that path, not performing an atomic compare-and-swap against a specific revision seen at approval time.

Windows overwrites preserve the existing file's owner, discretionary access control list (DACL), integrity label, creation time, last access time, and last write time, and do not report completion if preservation or atomic replacement fails. Full preservation of the remaining system access control list (SACL) such as audit entries (aside from integrity labels), alternate data streams (ADS), and other extended metadata is not guaranteed; do not use this overwrite feature for files that require preserving such metadata.

The file helper's root restriction is a validation boundary of the file-transfer API, not an OS sandbox confining anyone running arbitrary commands or direct SFTP under the same SSH account. In particular, Administrator accounts can alter protected settings, so grant connection privileges only to trusted operators.
