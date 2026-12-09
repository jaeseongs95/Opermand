# External programs

**English** | [한국어](external-programs.ko.md) · [README](../README.md)

Version 3.0.0 is implemented in Java 25 and Spring Boot. As a rule, work that Java can do is done in Java and is not delegated to an external program. This document lists the external programs that remain, and states for each one where it runs and why Java cannot replace it. A program that is not listed here is not used. The Java classes that start or send these programs carry the same reason in their class documentation.

The list follows the Java migration decisions on external programs and on installation. Every local or remote binary invoked by the portal is listed below along with its ArchUnit-guarded entry point.

## What is not an external program

The following work is done in Java and uses no helper program: file transfer and atomic replacement on targets (SFTP through Apache MINA SSHD, nothing is installed on the target; an elevated transfer on a POSIX target is SFTP too, over an SFTP server that `sudo -n` starts, as listed below), command supervision (SSH exec channels), RFB and PNG handling, session management, the environment editor, the installation and upgrade logic, and the client command line.

## Local programs (the portal host)

| Program | Where it runs | Why Java cannot replace it | Code location |
| --- | --- | --- | --- |
| `secret-tool` (Linux Secret Service CLI) | The portal host (Linux only), when OS keychain secret storage is used. | The JDK has no standard D-Bus Secret Service API. | `opermand-server`, `keychain.LinuxSecretToolKeychain` (on the ArchUnit rule A-PROCESS allow list in `opermand-arch-checks`). |
| Client autostart / host wake helpers (`schtasks`, `systemctl`, `launchctl`, host CLI runners) | The user workstation running `opermand-client.jar`, only when optional autostart or host wakeups are invoked. | Registering OS login services or invoking host CLIs has no portable JDK API. | `opermand-client`, `autostart.ProcessCommandRunner` (on the ArchUnit rule A-PROCESS allow list in `opermand-arch-checks`). |
| `xfreerdp3` (FreeRDP client with the X11 input patch), `Xvnc`, and X11 helpers (`openbox`, `xterm`, `xdpyinfo`, `xwininfo`, `xprop`) | Dedicated Linux desktop relay environments (`native/freerdp-input/`) and remote Linux `xvnc` targets (see the remote table below). | The JDK has no native RDP client or X11 display/window-manager API, and the FreeRDP input channel (`AGNI`) is native C code built against FreeRDP 3.32.2. | Bundled native runtime built from `native/freerdp-input/`; remote Linux `Xvnc` sessions are coordinated over SSH by `opermand-desktop` (`runtime.RemoteManagedXvncEndpointResolver`). |

Only the classes explicitly listed in ArchUnit rule A-PROCESS may start an operating system process: A-PROCESS fails the build for any other class, and rule A-NO-LOCAL-PROCESS forbids `ProcessBuilder` and `Runtime.exec` in the entire `opermand-ssh` module.

## Programs and fixed commands on the remote target

The portal does not run these programs. It sends them to the target through an SSH channel, and the target runs them. The target has no JVM, and executing the approved command on the target is the function of the product: a Java class on the portal host can only build and send the text. For this reason none of the programs in this section can be replaced by Java, and none of them is started on the portal host.

Every command in this section other than the command and the source that the user submitted is fixed text. The only values that are put into a fixed command are validated ones (the path of an SFTP server program, taken from a fixed list, or, for the check for hidden links, the transfer path as base64 data that the script decodes and never runs), written for the shell of the target. A fixed command never contains free text of a caller.

### Execution of approved requests

| Program | Where it runs | Why Java cannot replace it | Code location |
| --- | --- | --- | --- |
| The command of the user, and the Python source of a `source` request: `/usr/bin/python3 -I -B -S -X utf8 -c <receiver>` on a POSIX target, and the `python.exe` that the administrator configured for the target on a Windows target, started by a PowerShell launcher | The remote target, after approval. | Running the command that the user approved on the target is the product function. The command and the interpreter belong to the target system, not to the portal. The receiver is a Python text that is sent with the request: it reads the standard input to its end, checks the length and the SHA-256, and compiles; a source that was cut off or changed is refused with exit code 125 before it has any effect (exit code 126 when it is not UTF-8 or does not compile). It is a check of the transport and not a sandbox. | `opermand-ssh`, `exec` (`MinaRemoteExecutor`); `platform.LinuxTargetPlatform`, `platform.WindowsTargetPlatform` and `platform.PythonSourceReceiver`; the receiver texts `python-receiver-posix.py` and `python-receiver-windows.py` and the launcher texts `windows-source-launcher.ps1` and `windows-source-bootstrap.ps1` under `java/opermand-ssh/src/main/resources/ssh/remote/`. |
| The PowerShell wrapper of a Windows target: `powershell.exe -NoLogo -NoProfile -NonInteractive -WindowStyle Hidden ... -EncodedCommand <base64>` (error report, progress records and CLIXML suppression, the 8000 character limit of the Windows command line) | The remote Windows target, whose default shell is `cmd.exe`. | The wrapper is data that is sent to the interpreter of the target. The target interprets it, and Java only builds and sends the text. | `opermand-ssh`, `platform.WindowsCommandWrapper`; the resource files under `java/opermand-ssh/src/main/resources/ssh/remote/`. `RemoteScriptsTest` pins the SHA-256 of the twelve resource files. |
| The check of an administrator connection of a Windows target: a read-only PowerShell query of the Windows identity (`WindowsPrincipal.IsInRole(Administrator)`), sent through the wrapper above; it ends with exit code 0 when the connection is the administrator's | The remote Windows target, before elevated file work. | The membership of the token of the connection in the administrators group is known only to the operating system of the target. | `opermand-ssh`, `platform.WindowsTargetPlatform` (the elevation plan) and `sftp.ElevationProbe`. |
| The check for hidden links on the path of a file transfer to a Windows target: one fixed read-only PowerShell command, sent through the wrapper above, that looks at every component of the path from the drive down with `[IO.File]::GetAttributes`, without following anything. The path is passed only as base64 data. It ends with 3 when a component is a reparse point, with 0 when none is (a missing component ends the walk), and with 4 when a component could not be looked at or the path has no drive form | The remote Windows target, before an upload, a download or a permission change (an elevated request included), after the path policy and before the SFTP session is used. A POSIX target is not checked this way: its SFTP server shows its links, and the path check refuses them. | The information is only in the file system of the target. The SFTP server of Win32-OpenSSH (SFTP version 3 attributes) reports only a symbolic link as a link; a junction (a mount point reparse point) looks like a plain directory to `stat`, `lstat` and `readlink`, so no SFTP request can find it. | `opermand-ssh`, `platform.WindowsReparseProbe` (the reason is in `sftp.HiddenLinkProbe`). The result is `UNSAFE_PATH` when a link is found, `INVALID_REQUEST` when the answer cannot be read (code 4), and no dispatch when the command did not run. |
| The start of `Xvnc` and its helper programs on a remote Linux target | The remote Linux target. | They are commands of the target system. | `opermand-desktop`, `runtime.RemoteManagedXvncEndpointResolver`. |

### Elevated file work (POSIX targets)

Elevated file work on a POSIX target is SFTP. The one external program is `sudo -n`, which starts the SFTP server program of the target on an exec channel (`sudo -n <sftp-server>`); MINA's SFTP client then speaks to it over that channel (`sftp.SudoSftpChannels`, `sftp.ExecSftpClient`). The server program is found over the plain SFTP channel, with `stat`, in a fixed list of the usual places (`/usr/lib/openssh/sftp-server`, `/usr/libexec/openssh/sftp-server`, `/usr/lib/ssh/sftp-server`, `/usr/libexec/sftp-server`). The upload, the replacement, the path checks and the download are then the same Java code as for a plain transfer, and the owner and group of a replaced file are given back. A request is refused before anything is written when no server program is found (`INVALID_REQUEST`) or when `sudo -n` refuses to start it (`PERMISSION_DENIED`). A Windows target needs no program of this kind: after the administrator probe (see above) the transfer is plain SFTP.

| Command | Use | Why Java cannot replace it |
| --- | --- | --- |
| `sudo -n <sftp-server>` | Starts the SFTP server program with elevated rights, without asking for a password. The only value in it is a path from the fixed list. | Elevation is the means by which the target gives rights to an account. The operating system of the target performs it, and the portal host can only ask for it. |
| `sudo -n true` | The probe of the elevation plan: it ends with 0 when `sudo -n` works for the account without a password (`sftp.ElevationProbe`, `platform.LinuxTargetPlatform`). | The same reason. |

The fixed commands are kept in the code (`LinuxTargetPlatform`, `WindowsTargetPlatform`, `SudoSftpChannels`, `ElevationProbe`) and the fixed sentences as resources under `java/opermand-ssh/src/main/resources/ssh/remote/`. Text that is sent to a model or a target is fixed and never built from user input, except the command and the source that the user submitted and the owner approved.

## Installation, build and continuous integration

| Program | Where it runs | Why Java cannot replace it | Code location |
| --- | --- | --- | --- |
| Server packaging & service install scripts: `packaging/linux/install-server.sh`, `packaging/debian/build-deb.sh`, `packaging/rpm/build-rpm.sh`, `packaging/windows/install-service.ps1`, and `packaging/windows/uninstall-service.ps1` | The server host during installation, upgrade, or removal. | OS service registration (`systemctl` on Linux, `prunsrv` service wrapper on Windows), system account creation (`useradd`), and package/ACL installation (`dpkg`/`rpm`/`icacls`) have no portable JDK API and run before the service JVM starts. | `packaging/linux/`, `packaging/debian/`, `packaging/rpm/`, and `packaging/windows/`. |
| CI preparation scripts: `java/ci/openssh-linux.sh` and `java/ci/openssh-windows.cmd` | A one-shot GitHub runner, before the Gradle task `:opermand-ssh:realOpenSshTest`. | They create a temporary operating system account, a sudoers rule and a second `sshd` (on Windows: the OpenSSH Server capability and `sshd` as SYSTEM in a scheduled task). The JDK has no API for operating system accounts, services or `sshd`. The tests that use the server are Java. | `java/ci/` and `.github/workflows/java-openssh.yml`. |
| Gradle wrapper: `gradlew` and `gradlew.bat` | The development machine and the CI runner. | The wrapper downloads and starts Gradle, so it runs before any Java build tool exists. | `java/gradlew`, `java/gradlew.bat`. The CI commands call `./gradlew`. |
| Build of the patched FreeRDP client: `git apply`, `cmake`, `ninja` and the C compiler for the protocol test `test_agni.c` | A builder container at build time, never in the product runtime. | The patched client is C code. The isolated build script downloads the pinned source archive, verifies its SHA-256, applies the committed `freerdp-input.patch`, builds the runtime, and emits the manifest. | `native/freerdp-input/Dockerfile`, `native/freerdp-input/build_freerdp_input.py`, and `native/freerdp-input/freerdp-input.patch`. |

## Where this is checked

- ArchUnit rule A-PROCESS limits `ProcessBuilder` and `Runtime.exec` to the classes on the allow list; rule A-NO-LOCAL-PROCESS keeps `opermand-ssh` off that list for good.
- `RemoteScriptsTest` pins the SHA-256 of the fixed scripts under `java/opermand-ssh/src/main/resources/ssh/remote/`.
- A program is added to this document in the same change that adds the code that starts it, together with the reason why Java cannot replace it.
