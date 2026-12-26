# 외부 프로그램

[English](external-programs.md) | **한국어** · [README](../README.ko.md)

3.0.0부터 Opermand는 Java 25와 Spring Boot로 구현한다. Java로 할 수 있는 일은 Java로 하고 외부 프로그램에 맡기지 않는 것이 원칙이다. 이 문서는 남기는 외부 프로그램을 나열하고, 프로그램마다 어디서 실행하는지와 왜 Java로 대체하기 어려운지를 적는다. 이 문서에 없는 프로그램은 사용하지 않는다. 이 프로그램을 띄우거나 대상으로 보내는 Java 클래스에도 같은 이유를 클래스 설명에 적는다.

이 목록은 외부 프로그램·설치에 대한 Java 설계 결정을 따른다. 포털이 실행하거나 전송하는 모든 외부 바이너리와 ArchUnit으로 보호되는 진입점을 아래에 정리한다.

## 외부 프로그램이 아닌 것

다음은 Java로 처리하며 보조 프로그램을 쓰지 않는다. 대상에서의 파일 전송과 원자적 교체(Apache MINA SSHD의 SFTP, 대상에는 아무것도 설치하지 않는다. POSIX 대상의 상승 전송도 `sudo -n`이 띄운 SFTP 서버 위의 SFTP이며 아래에 적었다), 명령 감독(SSH exec 채널), RFB·PNG 처리, 세션 관리, 환경 편집기, 설치·갱신 논리, 클라이언트 명령줄이다.

## 로컬 프로그램(포털 호스트)

| 프로그램 | 어디서 실행하는가 | 왜 Java로 대체하기 어려운가 | 코드 위치 |
| --- | --- | --- | --- |
| `secret-tool`(Linux Secret Service CLI) | 포털 호스트(Linux 전용). OS 키체인 비밀 저장소를 사용할 때 실행한다. | JDK에는 표준 D-Bus Secret Service API가 없다. | `opermand-server`의 `keychain.LinuxSecretToolKeychain`(`opermand-arch-checks`의 ArchUnit 규칙 A-PROCESS 허용 목록). |
| Windows 자격 증명 관리자(JDK 25 FFM 경유 `Advapi32.dll` `CredReadW` / `CredFree`) | 포털 호스트(Windows 전용). OS 키체인 비밀 저장소를 사용할 때 실행한다. | JDK에는 표준 Windows 자격 증명 관리자 API가 없으며, 이 클래스만 ArchUnit 규칙 A-NATIVE 허용 목록과 JDK 25 제한 FFM 호출 예외로 격리된다. | `opermand-server`의 `keychain.WindowsCredReadKeychain`(`opermand-arch-checks`의 ArchUnit 규칙 A-NATIVE 단독 허용 목록). |
| 클라이언트 자동 시작·호스트 깨우기 도우미(`reg.exe`, `systemctl --user`, 호스트 CLI 실행기) | `opermand-client.jar`를 실행하는 사용자 PC(선택적 자동 시작 `--platform windows\|linux` 또는 호스트 깨우기 기능 호출 시에만 사용). | OS 로그인 서비스 등록이나 호스트 CLI 호출에는 이식 가능한 JDK API가 없다. | `opermand-client`의 `autostart.ClientAutostartManager` 및 `autostart.ProcessCommandRunner`(`opermand-arch-checks`의 ArchUnit 규칙 A-PROCESS 허용 목록). |
| `xfreerdp3`(X11 입력 패치를 적용한 FreeRDP 클라이언트), `Xvnc`, X11 보조 프로그램(`openbox`, `xterm`, `xdpyinfo`, `xwininfo`, `xprop`) | 향후 Windows RDP 후속 도입을 위해 보류·유지하는 선택적 격리 Linux 네이티브 프로토타입 빌더(`native/freerdp-input/`, 기본 JAR·DEB·RPM·Windows 배포판에는 미포함)와 원격 Linux `xvnc` 대상(아래 원격 표 참조). 현행 운영 원격 데스크톱 전송은 `opermand-desktop`의 순수 Java RFB 3.8을 사용한다. | JDK에는 네이티브 RDP 클라이언트나 X11 디스플레이·창 관리 API가 없으며, FreeRDP 입력 채널(`AGNI`)은 FreeRDP 3.32.2 대상 네이티브 C 코드이다. | 선택적 네이티브 소스 `native/freerdp-input/`; 현행 운영 원격 데스크톱 세션은 `opermand-desktop`(`runtime.RemoteManagedXvncEndpointResolver`)이 순수 Java RFB 3.8과 원격 Linux `Xvnc`를 SSH로 조율한다. |

ArchUnit 규칙 A-PROCESS 허용 목록에 명시된 클래스만 운영체제 프로세스를 시작할 수 있고, 규칙 A-NATIVE는 JDK 25 FFM·네이티브 접근을 `WindowsCredReadKeychain` 단독으로 제한한다. 그 외 클래스의 위반이나 본문·테스트·빌드 스크립트의 OS 이름 분기(규칙 A-OS)는 빌드를 실패시키며, 규칙 A-NO-LOCAL-PROCESS는 `opermand-ssh` 모듈 전체에서 `ProcessBuilder`와 `Runtime.exec`를 금지한다.

## 원격 대상에서 실행하는 프로그램과 고정 명령

포털이 이 프로그램을 실행하는 것이 아니다. SSH 채널로 대상에 보내면 대상이 실행한다. 대상에는 JVM이 없으며, 승인된 명령을 대상에서 실행하는 것이 제품의 기능이다. 포털 호스트의 Java 클래스는 문장을 만들어 보낼 수 있을 뿐이다. 그래서 이 절의 프로그램은 어느 것도 Java로 대체할 수 없고, 포털 호스트에서 시작하지도 않는다.

이 절의 명령은 사용자가 제출한 명령과 원문을 제외하면 모두 고정 문장이다. 고정 명령에 넣는 값은 검증을 마친 값(고정 목록에서 고른 SFTP 서버 프로그램의 경로, 숨은 링크 검사에서는 스크립트가 해독만 하고 실행하지 않는 base64 데이터인 전송 경로)뿐이며, 각 값은 대상 셸에 맞게 적는다. 고정 명령에는 호출자의 자유 문장이 들어가지 않는다.

### 승인된 요청의 실행

| 프로그램 | 어디서 실행하는가 | 왜 Java로 대체하기 어려운가 | 코드 위치 |
| --- | --- | --- | --- |
| 사용자 명령, `source` 요청의 Python 원문: POSIX 대상은 `/usr/bin/python3 -I -B -S -X utf8 -c <수신기>`, Windows 대상은 관리자가 대상에 설정한 `python.exe`(PowerShell 실행기가 시작한다) | 승인 뒤 원격 대상. | 사용자가 승인한 명령을 대상에서 실행하는 것이 제품 기능이다. 명령과 해석기는 포털이 아니라 대상 시스템의 것이다. 수신기는 요청과 함께 보내는 Python 문장이며, 표준 입력을 끝까지 읽고 길이와 SHA-256을 확인한 뒤 컴파일한다. 잘렸거나 바뀐 원문은 효과가 생기기 전에 종료 코드 125로 거절하고, UTF-8이 아니거나 컴파일되지 않으면 126으로 거절한다. Windows에서 상승 실행이 요청된 경우, 포털 호스트가 원격 Windows 토큰 권한을 직접 조회할 수 없으므로 수신기가 컴파일·실행 전에 `ctypes.windll.shell32.IsUserAnAdmin()`을 확인하고 관리자 권한이 없으면 종료 코드 126으로 거절한다. 전송 무결성 확인이며 샌드박스가 아니다. | `opermand-ssh`의 `exec`(`MinaRemoteExecutor`), `platform.LinuxTargetPlatform`·`platform.WindowsTargetPlatform`·`platform.PythonSourceReceiver`, `java/opermand-ssh/src/main/resources/ssh/remote/`의 수신기 원문 `python-receiver-posix.py`·`python-receiver-windows.py`와 직접 `-Command` 실행기 템플릿 `windows-source-launcher.ps1.tmpl`(gzip 부트스트랩 스텁 없음). |
| Windows 대상의 PowerShell 래퍼와 stdin 리더: `powershell.exe -NoLogo -NoProfile -NonInteractive -WindowStyle Hidden ... -EncodedCommand <base64>`(오류 보고, 진행 기록과 CLIXML 억제, Windows 명령줄 8000자 한도) 및 `Add-Type -TypeDefinition`으로 `kernel32.dll`(`GetStdHandle` / `ReadFile`)을 호출하는 고정 인메모리 C# 도우미(`SshApproval.Stdin`)를 컴파일하는 `windows-stdin-reader.ps1` | 원격 Windows 대상(기본 셸은 `cmd.exe`). | 래퍼와 리더는 대상의 해석기에 보내는 데이터이다. 해석은 대상이 하고, Java는 문장을 만들어 보낼 뿐이다. PowerShell 5.1의 `Console.In` / `OpenStandardInput` 래퍼는 Win32-OpenSSH 파이프에서 바이너리 바이트를 변형하거나 EOF를 잘못 보고할 수 있으므로 원격 도우미가 `ReadFile`을 직접 호출하고 오류 코드 `109`(`ERROR_BROKEN_PIPE`) 및 0바이트 EOF(`r == 0`)에서 정상 종료한다. 명령 요청은 작업 디렉터리를 stdin 프레임으로 전달하며 gzip 스텁 없이 `windows-command-receiver.ps1.tmpl`로 실행한다. | `opermand-ssh`의 `platform.WindowsCommandWrapper`, `java/opermand-ssh/src/main/resources/ssh/remote/` 아래 리소스 파일(`windows-stdin-reader.ps1`, `windows-command-receiver.ps1.tmpl`, `windows-import-module.ps1.tmpl`, `windows-workdir.ps1.tmpl`, `windows-wrapped-command.ps1.tmpl`, `windows-error-report.ps1`, `windows-autoload-off.ps1` 및 위 표의 Python 원문 수신기 파일). `RemoteScriptsTest`가 리소스 파일 10개의 SHA-256을 고정한다. |
| Windows 대상의 관리자 연결 확인: Windows 신원(`WindowsPrincipal.IsInRole(Administrator)`)을 묻는 읽기 전용 PowerShell 질의이며 위 래퍼로 보낸다. 연결이 관리자의 것이면 종료 코드 0으로 끝난다 | 원격 Windows 대상, 상승한 파일 작업 전. | 연결 토큰이 관리자 그룹에 속하는지는 대상의 운영체제만 안다. | `opermand-ssh`의 `platform.WindowsTargetPlatform`(상승 계획)과 `sftp.ElevationProbe`. |
| Windows 대상으로 가는 파일 전송 경로의 숨은 링크 검사: 고정된 읽기 전용 PowerShell 명령 하나이며 위 래퍼로 보낸다. 드라이브부터 경로의 구성요소마다 따라가지 않고 `[IO.File]::GetAttributes`로 본다. 경로는 base64 데이터로만 넘긴다. reparse point를 만나면 3, 하나도 없으면 0(없는 구성요소를 만나면 걷기가 끝난다), 구성요소를 볼 수 없거나 경로가 드라이브 형식이 아니면 4로 끝난다 | 원격 Windows 대상. 업로드, 다운로드, 권한 변경(상승한 요청 포함)에서 경로 정책 다음, SFTP 세션을 쓰기 전에 실행한다. POSIX 대상은 이렇게 검사하지 않는다. SFTP 서버가 링크를 보여 주고 경로 검사가 거절한다. | 정보가 대상의 파일 시스템에만 있다. Win32-OpenSSH의 SFTP 서버(SFTP v3 속성)는 심볼릭 링크만 링크로 보고하고, junction(mount point reparse point)은 `stat`, `lstat`, `readlink`에서 모두 일반 디렉터리로 보이므로 어떤 SFTP 요청으로도 찾을 수 없다. | `opermand-ssh`의 `platform.WindowsReparseProbe`(이유는 `sftp.HiddenLinkProbe`에 적었다). 링크를 찾으면 `UNSAFE_PATH`, 답을 읽을 수 없으면(코드 4) `INVALID_REQUEST`, 명령이 실행되지 못하면 보내지 않은 것으로 끝난다. |
| 원격 Linux 대상에서 `Xvnc`와 보조 프로그램의 기동 | 원격 Linux 대상. | 대상 시스템의 명령이다. | `opermand-desktop`의 `runtime.RemoteManagedXvncEndpointResolver`. |

### 상승한 파일 작업(POSIX 대상)

POSIX 대상에서 상승한 파일 작업은 SFTP로 한다. 외부 프로그램은 `sudo -n` 하나이며, exec 채널에서 대상의 SFTP 서버 프로그램을 띄운다(`sudo -n <sftp-server>`). 그 채널 위에서 MINA SFTP 클라이언트가 말한다(`sftp.SudoSftpChannels`, `sftp.ExecSftpClient`). 서버 프로그램은 일반 SFTP 채널에서 `stat`으로 고정 목록(`/usr/lib/openssh/sftp-server`, `/usr/libexec/openssh/sftp-server`, `/usr/lib/ssh/sftp-server`, `/usr/libexec/sftp-server`)에서 찾는다. 업로드, 교체, 경로 검사, 다운로드는 일반 전송과 같은 Java 코드이며, 덮어쓴 파일의 소유자·그룹은 되돌린다. 서버 프로그램이 없으면(`INVALID_REQUEST`), `sudo -n`이 띄우기를 거부하면(`PERMISSION_DENIED`) 아무것도 쓰기 전에 요청을 거절한다. Windows 대상에는 이런 프로그램이 없다. 관리자 확인(위 표) 뒤에는 일반 SFTP로 전송한다.

| 명령 | 용도 | 왜 Java로 대체하기 어려운가 |
| --- | --- | --- |
| `sudo -n <sftp-server>` | 비밀번호를 묻지 않고 SFTP 서버 프로그램을 상승한 권한으로 띄운다. 들어가는 값은 고정 목록의 경로뿐이다. | 권한 상승은 대상이 계정에 권한을 주는 수단이다. 대상의 운영체제가 수행하고, 포털 호스트는 요청할 수 있을 뿐이다. |
| `sudo -n true` | 상승 계획의 점검이다. 계정이 비밀번호 없이 `sudo -n`을 쓸 수 있으면 0으로 끝난다(`sftp.ElevationProbe`, `platform.LinuxTargetPlatform`). | 위와 같다. |

고정 명령은 코드(`LinuxTargetPlatform`, `WindowsTargetPlatform`, `SudoSftpChannels`, `ElevationProbe`)에, 고정 문장은 `java/opermand-ssh/src/main/resources/ssh/remote/`의 리소스에 둔다. 모델이나 대상에 보내는 문장은 고정이며, 사용자가 제출하고 소유자가 승인한 명령과 원문을 제외하면 사용자 입력으로 만들지 않는다.

## 설치·빌드·지속적 통합

| 프로그램 | 어디서 실행하는가 | 왜 Java로 대체하기 어려운가 | 코드 위치 |
| --- | --- | --- | --- |
| 서버 패키징·서비스 설치 스크립트: `packaging/linux/install-server.sh`, `packaging/debian/build-deb.sh`, `packaging/rpm/build-rpm.sh`, `packaging/windows/install-service.ps1`, `packaging/windows/uninstall-service.ps1` | 서버를 설치·갱신·제거하는 호스트. | 운영체제 서비스 등록(Linux `systemctl`, Windows `prunsrv` 서비스 래퍼), 시스템 계정 생성(`useradd`), 패키지 설치(`dpkg`/`rpm`), `Add-Type` Win32 P/Invoke 기반 핸들 고정 ACL·삭제(`SetSecurityInfo`, `SetFileInformationByHandle(FileDispositionInfo)`)에는 이식 가능한 JDK API가 없으며 서비스 JVM 시작 전에 실행된다. | `packaging/linux/`, `packaging/debian/`, `packaging/rpm/`, `packaging/windows/`. |
| CI 준비 스크립트: `java/ci/openssh-linux.sh`, `java/ci/openssh-windows.cmd` | 일회용 GitHub 실행기. Gradle 작업 `:opermand-ssh:realOpenSshTest` 전에 실행한다. | 임시 운영체제 계정, sudoers 규칙, 두 번째 `sshd`를 만든다(Windows는 OpenSSH Server 기능을 설치하고 예약 작업으로 SYSTEM 권한 `sshd`를 띄운다). 운영체제 계정·서비스·`sshd`에는 JDK API가 없다. 서버를 쓰는 시험은 Java이다. | `java/ci/`, `.github/workflows/java-openssh.yml`. |
| Gradle 래퍼: `gradlew`, `gradlew.bat` | 개발 컴퓨터와 CI 실행기. | 래퍼는 Gradle을 내려받아 시작하므로 어떤 Java 빌드 도구보다 먼저 실행된다. | `java/gradlew`, `java/gradlew.bat`. CI 명령은 `./gradlew`를 부른다. |
| 패치한 FreeRDP 클라이언트 빌드: `git apply`, `cmake`, `ninja`, 프로토콜 시험 `test_agni.c`용 C 컴파일러 | 빌드 때의 빌더 컨테이너. 제품 런타임에는 없다. | 패치한 클라이언트는 C 코드이다. 격리된 빌드 스크립트가 고정 소스 묶음을 내려받아 SHA-256을 검증하고 커밋된 `freerdp-input.patch`를 적용해 런타임과 manifest를 생성한다. | `native/freerdp-input/Dockerfile`, `native/freerdp-input/build_freerdp_input.py`, `native/freerdp-input/freerdp-input.patch`. |

## 확인하는 방법

- ArchUnit 규칙 A-PROCESS는 `ProcessBuilder`와 `Runtime.exec`를 허용 목록의 클래스로만 제한하고, 규칙 A-NATIVE는 JDK FFM·네이티브 접근을 `WindowsCredReadKeychain`으로 한정하며, 규칙 A-OS는 본문·테스트·Gradle 빌드 스크립트의 OS 이름 분기를 금지하고, 규칙 A-NO-LOCAL-PROCESS는 `opermand-ssh`가 프로세스 허용 목록에 오르지 못하게 한다.
- `RemoteScriptsTest`는 `java/opermand-ssh/src/main/resources/ssh/remote/` 아래 고정 스크립트의 SHA-256을 고정한다.
- 프로그램을 시작하는 코드를 더하는 변경에서는 같은 변경으로 이 문서에 그 프로그램과 Java로 대체하기 어려운 이유를 더한다.
