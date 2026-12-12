# 관리자 ENV 편집과 재시작

[English](environment-editor.md) | **한국어** · [README](../README.ko.md)

설정 페이지의 **서버 환경설정 · ENV**에서 현재 구성을 불러오고 변경 내용을 확인한 뒤 **ENV 저장**을 클릭합니다. 저장은 관리 대상 환경 파일만 갱신하며, **서비스 재시작** 이후 새 설정이 적용됩니다. 저장하지 않은 초안은 재시작 전에 저장하거나 폐기해야 합니다.

| 구분 | 동작 |
| --- | --- |
| 편집 가능 키 | 닫힌 허용 목록(`EditableEnvKey`): `BRIDGE_DISPLAY_NAME`, `BRIDGE_TARGET_DISPLAY_NAME`, `BRIDGE_UI_ENABLED`, `BRIDGE_UI_TOOL_PREFIX`, `BRIDGE_HOST_KEY_MODE`, `BRIDGE_STEP_UP_WINDOW_SECONDS`, `BRIDGE_ADMIN_SESSION_IDLE_SECONDS`, `BRIDGE_ADMIN_SESSION_MAX_SECONDS`, `BRIDGE_TRANSFER_MAX_BYTES`, `BRIDGE_TRANSFER_BUDGET_BYTES`, `BRIDGE_REQUEST_CAPACITY`, `BRIDGE_QUEUE_CAPACITY`, `BRIDGE_MAX_CONCURRENCY`, `BRIDGE_UPLOAD_SOURCE_HOSTS`, `BRIDGE_DEFAULT_TARGET`, `BRIDGE_SOURCE_URL`, `BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS`, `BRIDGE_OAUTH_HANDOFF_TTL_SECONDS`, `BRIDGE_OAUTH_DCR_ENABLED`, `BRIDGE_OAUTH_DCR_MAX_CLIENTS`, `BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS`, `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS` |
| 터미널 전용 키 | 인증 모드, 베어러 토큰(`BRIDGE_MCP_TOKEN`, `BRIDGE_ADMIN_TOKEN`), OIDC 설정, 이 편집기 밖의 OAuth 2.1 키(`/oauth` 탭이 관리하는 `BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED`, `BRIDGE_OAUTH_PAUSED`, `BRIDGE_OAUTH_PUBLIC_URL`, `BRIDGE_OAUTH_AUTHORIZATION_URL`, `BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL`와 터미널 전용 `BRIDGE_OAUTH_KEY_DIRECTORY`, `BRIDGE_OAUTH_FORCE_OFF`), 리스닝 포트, SSH 대상, `BRIDGE_DATA_DIR`, 시크릿 저장소 경로. UI에는 키 이름만 표시되며 값은 노출되거나 편집되지 않습니다. |
| 대상 파일 | 기본값은 관리형 오버라이드 파일 `<BRIDGE_DATA_DIR>/opermand-overrides.env`이며, `-Dopermand.env.file=...`를 명시한 경우 해당 파일(예: Linux `/etc/opermand/opermand.env`, Windows `C:\ProgramData\Opermand\config\opermand.env`)을 편집합니다. |
| 백업 | 원자적 교체 전에 `<BRIDGE_DATA_DIR>/env-backups`(또는 지정 ENV 파일 옆 `env-backups`)에 소유자 전용 백업을 기록합니다. `StartupFailureGuard`는 정상 재시작 완료 시까지 복구 마커를 유지합니다. |
| 충돌 | 낙관적 리비전 검사(`ENV_REVISION_CONFLICT`)로 파일이 불러온 뒤 변경된 경우 저장·재시작을 거절합니다. 다시 불러온 뒤 변경을 적용하세요. |
| 재시작 제한 | 실행 중·승인 대기·전송 중·유지보수 중인 작업이 있으면 재시작이 거절됩니다. |
| 기동 실패 복구 | ENV 변경 후 기동에 실패하면 `StartupFailureGuard`가 다음 정상 부팅 전 기록된 백업을 복원합니다. 외부 프록시나 터널 연결 여부는 로컬 기동 검증 범위 밖입니다. |
| 결과 불명 | 응답이 유실된 저장·재시작 POST 요청을 자동 재시도하지 마세요. 상태만 조회하고, 장애가 지속되면 관리자 터미널에서 `opermand.service`(Linux) 또는 Windows 서비스 로그를 확인합니다. |

## 용량 및 동시성 키

- `BRIDGE_REQUEST_CAPACITY`는 대상별 메모리 요청 큐 상한을 지정합니다(기본값 `100`, 정수 `100`~`1000`). 완료된 요청도 보존 기간 동안 한도에 포함됩니다.
- `BRIDGE_QUEUE_CAPACITY`와 `BRIDGE_MAX_CONCURRENCY`는 대기 작업 수와 동시 원격 실행 수를 제한합니다.
- 용량 설정 변경은 저장된 기록을 삭제하거나 이전 작업을 재실행하지 않습니다. 되돌릴 때는 이전 값으로 복원한 뒤 정상 재시작하세요.

## 런타임 연결 및 기능 비활성화

- Java 서버(`opermand-server`)는 외부 root 소켓이나 셸 스크립트 없이 `EnvironmentFileEditor`로 ENV 편집을 직접 처리합니다.
- 모든 ENV 엔드포인트(`/api/environment*`)는 관리자 인증, 엄격한 `Origin` 검사, 심볼릭 링크·재분석 지점 거부를 강제하며 MCP에는 ENV 읽기·편집 도구가 없습니다.
- Linux(`opermand.service`)에서는 정적 시크릿을 `/etc/opermand/opermand.env`(`0600`)에 두고, 런타임 편집 가능 오버라이드는 `BRIDGE_DATA_DIR`(` /var/lib/opermand/opermand-overrides.env`)에 안전하게 기록합니다.
- Windows(`packaging/windows/install-service.ps1`)에서는 서비스 계정(`NT AUTHORITY\LocalService`)에 `C:\ProgramData\Opermand\config`의 수정(`M`) 권한과 `config\opermand.env`의 소유자 전용 전체 권한을 부여합니다.
- 컨테이너 배포(`docker/Dockerfile.java`)에서는 컨테이너 내부 재시작 대신 호스트의 보호된 ENV 파일을 수정한 뒤 컨테이너를 재생성합니다.
- 웹 ENV 편집기를 완전히 비활성화(`/api/environment*`에 `404` 반환)하려면 `-Dopermand.env.enabled=false`(또는 `OPERMAND_ENV_ENABLED=false`)를 설정하고 `opermand.service` 또는 Windows 서비스를 재시작하세요. 기존 ENV 파일과 백업은 보존됩니다.

## 내장 OAuth 2.1 정책 키

- 다음 8개 OAuth 2.1 런타임 정책 키는 **설정 · ENV**와 `/oauth` 관리자 콘솔 탭(`PUT /api/oauth/policy`, 재인증 필요)에서 모두 편집할 수 있습니다: `BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS`(`60`–`86400`), `BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS`(`300`–`31536000`), `BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS`(`30`–`600`), `BRIDGE_OAUTH_HANDOFF_TTL_SECONDS`(`60`–`900`), `BRIDGE_OAUTH_DCR_ENABLED`(`true`/`false`), `BRIDGE_OAUTH_DCR_MAX_CLIENTS`(`1`–`10000`), `BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS`(`3600`–`7776000`), `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`(쉼표로 구분한 정확한 호스트 최대 32개, 비우면 루프백만 허용).
- `BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS`는 `BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS`보다 작거나 같아야 합니다. 저장 시 메모리에 즉시 반영되며 ENV 편집기가 활성화된 경우 관리 대상 ENV 파일에도 기록됩니다.
- OAuth 상태와 주소(`BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED`, `BRIDGE_OAUTH_PAUSED`, `BRIDGE_OAUTH_PUBLIC_URL`, `BRIDGE_OAUTH_AUTHORIZATION_URL`, `BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL`)는 여기서 편집할 수 없습니다. `/oauth` 화면의 **켜기·끄기와 주소** 탭(`/oauth?tab=control`, `/api/oauth/control`, 재인증 필요)이 재시작 없이 바꾸고 같은 관리형 파일에 기록하며, 일반 ENV 저장은 이 값들을 그대로 둡니다.
- `BRIDGE_OAUTH_KEY_DIRECTORY`와 `BRIDGE_OAUTH_FORCE_OFF`는 터미널 전용이며 변경 후 서비스 재시작이 필요하고, 오버라이드 파일로는 적용되지 않습니다.
