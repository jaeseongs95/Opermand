# Windows SSH 대상 등록

[English](windows-targets.md) | **한국어** · [README](../README.ko.md)

이 문서는 원격 Windows OpenSSH 서버를 Opermand 실행 대상으로 등록하는 방법을 안내합니다(Opermand 자체를 Windows 서비스로 호스팅하려면 [설치 워크플로](install-workflow.ko.md)와 `packaging/windows/install-service.ps1`을 참조하세요). Windows 대상은 PowerShell 명령, 파일 전송, 명령 이름 정책, `python-source-v1` 코드 제출을 지원하며 관리자 인증·대상별 승인·감사·전송 한도를 Linux 대상과 공유합니다. 아래 주소와 계정은 가상 예시이며 실제 자격 증명이나 호스트 주소를 공개 설정에 넣지 마세요.

## 지원 범위

| 기능 | Windows 대상 |
| --- | --- |
| 일반 명령 | Windows PowerShell 5.1에서 결정적 명령 정책 및 소유자 승인 규칙 아래 실행 |
| 읽기 전용 분류 | 인자 없는 `Microsoft.PowerShell.Utility\Get-Date`, `Microsoft.PowerShell.Management\Get-Location`만 읽기 전용으로 분류, 나머지는 일반 명령 승인 흐름 적용 |
| 파일 업로드·다운로드 | 설정된 SSH 계정과 `opermand-ssh`의 엄격한 경로·ACL 검사를 통한 SFTP/SSH 파일 전송 |
| 파일 자동승인·테스트 서버 설정 | 대상별 소유자 정책 적용. 활성 테스트 모드에서는 `fileRoot` 소속 검사만 생략하며 경로 안전·실제 계정 권한·크기 제한은 유지 |
| 명령 이름 사전승인 | 명시적 실행 파일 확장자, 모듈 한정 명령, 절대 실행 경로 리터럴을 보수적으로 매칭(대소문자 구분 없음) |
| 권한 상승 파일 전송·코드 실행 | 실행 전 기존 SSH 세션의 활성 관리자 토큰을 확인하며 새 자격 취득이나 UAC 우회를 수행하지 않음 |
| `python-source-v1` 코드 제출 | 수동 설치된 Python 실행 파일의 절대 경로가 `pythonExecutable`에 등록된 경우 지원 |

명령 원문은 최대 32 KiB(32,768 UTF-8 바이트)이며 고정 PowerShell 수신기의 표준 입력으로 그대로 전달되어 길이·해시·EOF 검증 후 실행됩니다. `-EncodedCommand`로 전달되는 고정 실행기만 8,000자 이내로 유지되어 명령행 길이 초과를 방지합니다. 초과 원문은 분할·잘라내기·다른 셸 폴백 없이 거부됩니다. 단독 CR이나 제어 문자가 없는 한 줄 PowerShell 명령을 사용하세요. PowerShell 프로필은 로드하지 않습니다.

## SSH 및 키 준비

Windows OpenSSH 서버가 이미 실행 중이며 구성된 SSH 계정의 명령 실행과 SFTP를 모두 허용해야 합니다. Opermand는 `sshd_config`, 기본 셸, 방화벽 규칙, OS 계정, authorized_keys 파일을 수정하지 않습니다. 자세한 구성은 [Microsoft OpenSSH 서버 구성 안내](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh-server-configuration) 및 [Microsoft 공개키 관리 안내](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement)를 참조하세요.

- Opermand 전용 키의 공개키만 Windows 호스트에 등록하고 개인키는 Opermand 서버의 보호된 경로(예: `/var/lib/opermand/.ssh/windows_ed25519` 또는 암호화된 `/secrets` 보관소)에 보관하세요.
- 일반 계정과 관리자 그룹 계정은 authorized_keys 위치가 다릅니다(관리자 그룹 기본값: `C:\ProgramData\ssh\administrators_authorized_keys`).
- 신뢰된 별도 채널로 Windows 호스트 키 지문을 확인해 읽기·쓰기 프로필 양쪽의 `trustedHostKey`에 고정하고, 키·비밀번호 교체 시 `credentialRevision`을 올리세요. 개인키·비밀번호·토큰을 채팅이나 `BRIDGE_TARGETS`에 넣지 마세요.

### SSH 인증과 Windows 앱 로그인

공개키 SSH 명령 실행은 동일 Windows 계정의 Credential Manager나 GUI 앱 로그인을 자동으로 해제하지 않습니다. 비밀번호 SSH는 Windows 인증에 사용자 자격을 전달하지만([Win32-OpenSSH 문서](https://github.com/PowerShell/Win32-OpenSSH/wiki/SSH-remote-sessions-on-Windows)), Credential Manager 접근 여부는 Windows·OpenSSH 버전에 따라 달라집니다. 인증 방식을 변경하기 전에 대상 호스트에서 대화형 앱 로그인 동작을 직접 확인하세요.

## 전송 루트 및 ACL 준비

Windows OpenSSH 대상 세션은 `opermand-ssh`의 엄격한 프로토콜 파싱과 네이티브 PowerShell `5.1+`로 동작하며, 대상 호스트에 Node.js 런타임이나 별도 외부 도우미 설치기를 요구하지 않습니다.

NTFS 위에 전용 전송 루트 디렉터리(예: `C:/opermand-files`)를 만들고 명시적 Windows ACL(`icacls` / .NET ACL 보호)로 Administrators·SYSTEM에 관리 권한을, 전용 SSH 계정에 최소 권한을 부여하세요. 오류가 무관한 OS·앱 폴더에 영향을 주지 않도록 SSH 계정의 쓰기 범위를 좁게 유지합니다.

## Opermand에 대상 등록

SSH 프로필 설정에 읽기·쓰기 프로필 쌍을 추가합니다(Windows 프로필에는 POSIX `workdir`을 넣지 말고 아래 대상 등록의 Windows `workdir`을 사용하세요).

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

`BRIDGE_TARGETS`에 `"platform":"windows"`를 지정하거나 관리자 콘솔 `/servers`의 **대상 서버** 탭에서 동적으로 등록합니다.

```dotenv
BRIDGE_TARGETS=[{"id":"windows","displayName":"Windows 대상 서버","platform":"windows","readProfile":"windows-read","writeProfile":"windows-write","credentialRevision":"v1","workdir":"C:/opermand-files","pythonExecutable":"C:/Python313/python.exe"}]
BRIDGE_DEFAULT_TARGET=windows
```

- `workdir`(선택)은 일반 명령의 기본 작업 디렉터리입니다(드라이브 문자를 포함한 절대 경로 사용).
- `pythonExecutable`(선택)은 수동 설치된 Python 실행 파일의 절대 경로이며 생략하면 해당 대상에서 `python-source-v1` 코드 제출이 비활성화됩니다.
- MCP `targets` 도구와 관리자 콘솔 대상 목록은 `platform`과 `capabilities`를 반환합니다. 두 프로필은 동일한 `host`, `port`, `user`, 인증 참조, 점프 호스트, `trustedHostKey`를 공유해야 합니다. 전체 등록 규칙은 [여러 SSH 대상 관리](multi-targets.ko.md)를 참조하세요.

## 명령 이름 정책과 `python-source-v1`

- Windows 사전 허용 명령 이름에는 실행 파일 확장자, 모듈 한정 이름 또는 절대 실행 경로(`whoami.exe`, `Microsoft.PowerShell.Management\Get-Location`, `C:\Tools\tool.exe`)를 등록하세요. 이름은 최대 512 UTF-8 바이트이며 대소문자를 구분하지 않습니다. `ls`, `Get-Location`, 동적 호출 등 모호한 표현은 이름만으로 우회하지 않습니다.
- 제출된 Python 원문은 최대 16 KiB이며 등록된 `pythonExecutable`로 `-I -B -S -X utf8` 옵션을 사용해 실행합니다. `argv[0]`은 합성 이름이고 `__file__`은 없으며 표준 입력은 검증된 원문 뒤 EOF로 닫히고, `PATH`는 Python 디렉터리와 Windows 시스템 디렉터리로 제한됩니다.

## 파일 경로, 권한 및 덮어쓰기 규칙

- `C:/opermand-files/report.txt`처럼 드라이브 문자가 포함된 절대 경로를 사용하세요(JSON에서는 `C:\\opermand-files\\report.txt`로 이스케이프).
- 상대 경로, UNC·장치 경로(혼합 슬래시 `\/`, `/\` 포함), 대체 데이터 스트림(ADS), 예약 장치명(`CON`, `PRN`, `AUX`, `NUL`, `COM1`~`9`, `LPT1`~`9`), `.`/`..`, 끝 공백·마침표, 재분석 지점, 정션, 추가 하드링크는 모두 거부합니다.
- OS 권한 부족은 `PERMISSION_DENIED`로 실패합니다. Opermand는 접근을 얻기 위해 기존 ACL을 수정하거나 새 자격을 취득하거나 UAC를 우회하지 않습니다.
- 단일 파일 64 MiB, 기본 스테이징 예산 512 MiB, 대상별 동시성 한도는 Linux 대상과 공유하며 실패하거나 결과가 불명확한 전송은 자동 재실행하지 않습니다.
- 원격 Windows 대상의 최소 전제 조건은 Windows 10 1809+ 또는 Windows Server 2019+, NTFS, PowerShell 5.1입니다.
- 덮어쓰기(`overwrite=true`)는 NTFS가 지원하는 범위에서 기존 소유자·DACL·무결성 레이블·타임스탬프를 보존하며 원자적 교체 실패 시 fail-closed로 중단합니다. 무결성 레이블 외 감사 SACL 항목이나 ADS의 완전한 보존은 보장하지 않습니다.
- PowerShell 오류는 실패로 처리되어 마지막 네이티브 종료 코드를 반환하므로 다단계 스크립트 내부에서는 각 종료 코드를 명시적으로 검사하세요. 시간 초과나 연결 단절은 원격 자식 프로세스 종료를 증명하지 않으므로 자동 재시도 대신 상태를 점검하세요.
