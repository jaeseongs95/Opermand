# 여러 SSH 대상 관리

[English](multi-targets.md) | **한국어** · [README](../README.ko.md)

단일 Opermand 서버에 동일 소유자가 관리하는 SSH 대상을 최대 32개까지 등록할 수 있습니다. 관리자는 `/etc/opermand/opermand.env`(Windows는 `config\opermand.env`)의 `BRIDGE_TARGETS`에 정적 대상을 선언하거나 관리자 콘솔 `/servers`의 **대상 서버** 탭에서 동적으로 대상을 관리할 수 있습니다. 모델과 카드에는 대상 ID만 전달합니다.

```dotenv
BRIDGE_TARGETS=[{"id":"test","displayName":"스테이징 서버","readProfile":"test-read","writeProfile":"test-write","credentialRevision":"v1"},{"id":"app","displayName":"애플리케이션 서버","readProfile":"app-read","writeProfile":"app-write","credentialRevision":"v1"}]
BRIDGE_DEFAULT_TARGET=test
```

각 정적 프로필 쌍은 동일한 `host`, `port`, `user`, 인증 참조, 점프 호스트, `trustedHostKey`를 공유해야 하며 읽기 프로필은 `readOnly=true`, 쓰기 프로필은 `readOnly=false`로 설정합니다. 서로 다른 대상이 같은 프로필이나 `host`/`port`/`trustedHostKey`를 공유하면 기동이 거부됩니다. 자격 증명은 보호된 SSH 설정이나 암호화된 `/secrets` 보관소에 보관하고, 키·비밀번호 교체 시 `credentialRevision`을 올리세요(예: `v2`).

대상의 `platform`은 `linux`(기본값) 또는 `windows`입니다. Windows 대상은 `"platform":"windows"`를 지정하고 SSH 프로필의 POSIX `workdir` 대신 대상 항목의 Windows `workdir` 및 선택적 `pythonExecutable`을 설정하세요. Windows OpenSSH 전제 조건과 ACL 제약은 [Windows SSH 대상 등록](windows-targets.ko.md)을 참조하세요.

대상 ID, 프로필 이름, 자격 리비전은 영문 소문자로 시작하는 1~32자의 소문자·숫자·`_`·`-` 조합입니다. 표시 이름은 제어·서식 문자 없이 최대 80 UTF-16 코드 단위이며 공개 메타데이터로 취급합니다. `enabled:false` 항목은 목록에 보이지만 선택하거나 실행할 수 없습니다.

`BRIDGE_TARGETS`만 설정하고 `BRIDGE_DEFAULT_TARGET`을 생략하면 모든 새 작업 요청에 `target`을 명시해야 합니다. 잘못되거나 비활성화된 대상은 다른 서버로 폴백하지 않고 거부합니다.

## MCP 도구 선택 및 기능 조회

- `targets` 도구는 각 대상의 ID, 표시 이름, 활성 상태, `targetRevision`, 기본 대상, `platform`, `capabilities`(명령 실행, 파일 전송, 권한 상승 전송, `python-source-v1`, 명령 이름 사전승인, GUI 데스크톱 지원 여부)를 반환합니다.
- `submit`(`kind: "command"`, `"source"`, `"download"`), `files`(`copy`/`move`), `artifact-begin`, `desktop-open`, `show-file-transfer` 호출 시 `target` ID와 `expectedTargetRevision`을 결속합니다.
- 상태 조회(`observe`), 취소(`cancel`), 승인·거부, 다운로드(`artifact-read`)는 항상 작업 ID에 고정된 대상을 따릅니다. 관리자 콘솔의 대상 필터 변경은 조회 범위만 바꾸며 승인 대상을 변경하지 않습니다.

## 동적 대상 영속화와 ENV 변경

환경 파일 변경은 서비스 재시작이 필요하지만, 관리자 콘솔 `/servers`의 **대상 서버** 탭에서 추가·편집·활성/비활성 전환·삭제한 대상은 DB에 영속화되어 서비스 재시작 없이 즉시 실시간 반영(hot reload)됩니다. UI에서 입력한 쓰기 전용 개인키·비밀번호·암호문은 `BRIDGE_DATA_DIR` 아래에 AES-256-GCM으로 암호화 저장되며 UI나 API로 다시 조회할 수 없습니다. 재시작 후 영속화된 동적 대상은 자동 복원되지만 이전 메모리 티켓은 무효화됩니다. 작업 도중 대상 프로필이 변경되면 실행 전에 거부합니다.

## 동시성, 예산 및 격리 경계

- 기본 동시성 제한은 대상당 원격 실행 1건, 전체 동시 실행 2건(`BRIDGE_MAX_CONCURRENCY`)입니다.
- 단일 파일 64 MiB(`BRIDGE_TRANSFER_MAX_BYTES`)와 기본 전체 스테이징 예산 512 MiB(`BRIDGE_TRANSFER_BUDGET_BYTES`)는 모든 대상이 공유하며 서버 수에 비례해 늘어나지 않습니다. 하나의 파일을 두 서버에 보내려면 각각 별도의 전송 요청과 승인이 필요합니다.
- 유지보수는 모든 대상의 활성 작업과 전송이 정리된 뒤에만 예약할 수 있습니다. 종료 시 신규 접수를 중단하고 진행 중인 작업을 대기하며 결과가 불명확한 작업은 자동 재실행하지 않습니다.
- 단일 Opermand 인스턴스는 자격 증명·디스크·감사 DB를 모든 대상이 공유하므로 대상별 정책 분리가 OS/프로세스 격리를 제공하지는 않습니다. 소유자가 다르거나 장애·침해 격리가 필요한 서버는 별도 Opermand 인스턴스로 운영하세요. 다중 인스턴스 공유 큐, 서버 간 직접 복사, 일괄 승인은 지원하지 않습니다.

## 통합 관리자 화면

- 단일 관리자 URL에서 전체 대상의 대기·실행·실패 건수를 조회하고 서버 카드나 대상 선택기로 좁혀 볼 수 있습니다. 화면 새로고침은 SSH 연결을 열거나 원격 점검 명령을 실행하지 않습니다.
- 승인·이력의 **요청 조회 대상**과 설정의 **정책 편집 대상**은 독립적입니다. 표시 이름이 같은 대상은 `[target ID]`로 구분하며 대상 전환 시 이전 위험 검토·OK 확인을 재사용하지 않습니다.
- **서버 환경설정 · ENV**와 서비스 재시작은 인스턴스 전체 대상에 적용됩니다. 다중 대상 이름은 `BRIDGE_TARGETS`(또는 `/servers`)의 `displayName`으로 관리하며 `BRIDGE_TARGET_DISPLAY_NAME`은 단일 대상 구성용입니다.
- 비활성·삭제·리비전 변경 대상의 정책은 미적용 상태로 표시되며 다른 활성 대상의 정책을 저장할 때 그대로 보존됩니다. `enabled:false`는 일시 중지이므로 권한을 회수하려면 정책을 명시적으로 삭제하고 자격 교체 시 `credentialRevision`을 올리세요.
- 승인 POST, 정책 저장, ENV 저장, 재시작은 자동 재시도하지 않으며 정책·ENV·키 초안은 브라우저 저장소에 기록하지 않습니다.
