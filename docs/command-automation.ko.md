# 명령 정책과 결정적 안전 규칙

[English](command-automation.md) | **한국어** · [README](../README.ko.md)

Opermand `3.0.0`+에서는 결정적 명령 안전 정책이 모든 대상에 항상 자동 적용됩니다(`BRIDGE_COMMAND_AUTOMATION` 전역 토글 및 외부 LLM/Jev 평가 키는 3.0에서 제거되었으며 기동 시 `LegacyKeyGuard`가 거부합니다). 관리자 정책은 전용 `/settings` 페이지에서 관리하며 대상별 핵심 자동승인 옵션(업로드·다운로드·`sudo`·명령 목록)은 승인 화면에서도 확인할 수 있습니다. 관리자 토큰은 브라우저 저장소에 저장하지 않습니다.

## 대상별 실행 및 파일 정책

| 설정 | 기본값 | 동작 |
| --- | --- | --- |
| 사전 허용 명령 목록 | 비어 있음 | 제출된 명령줄에서 파싱된 **모든** 명령 이름이 등록되어 있고 금지 목록에 없을 때만 수동 승인을 우회 |
| 금지 목록 (`deniedCommands`) | 내장 기본값 | 항상 사전 허용 목록보다 우선하며 일치하는 명령을 차단 |
| `automaticSudo` | `false` | `false`일 때 모든 `sudo` 호출은 소유자 개별 승인 필수. `true`일 때도 `sudo` 내부 명령 전체가 사전 허용 목록과 일치해야 우회 가능 |
| `automaticUploads` | `false` | SSH 계정이 쓸 수 있는 경로에 새 파일 생성을 자동 승인. 덮어쓰기(`overwrite:true`)와 권한 상승(`elevate:true`) 업로드는 계속 소유자 승인 필수 |
| `automaticDownloads` | `false` | 읽기 가능한 일반 파일을 자동 준비. `elevate:true` 다운로드는 `automaticSudo:true`도 함께 필요 |
| `sourceExecutionContract` | 비활성 | 명시적 `python-source-v1` 소스 실행 계약 선택 활성화. 명령 이름 사전 허용 우회는 `source` 요청에 적용하지 않음 |

다운로드의 `state: "completed"`는 서버가 파일 준비를 완료했음을 뜻하며 PC 저장이나 에이전트 수신을 증명하지 않습니다. 내려받은 파일은 SSH 명령을 재실행하지 말고 로컬에서 크기와 SHA-256으로 검증하세요.

## 결정적 명령 파싱 규칙

- 서버 실행 권한과 금지 목록을 가장 먼저 적용합니다.
- 셸 연산자(`&&`, `||`, `;`, 파이프, 명령 치환, 정적으로 판독 가능한 `sh -c`) 내부의 실행 명령 이름을 모두 추출해 비교합니다. 따옴표 안의 일반 텍스트는 별도 명령으로 취급하지 않습니다.
- 동적 명령 이름, 파싱 불가 셸 문법, 여러 줄 명령(heredoc 포함)은 명령 이름 목록만으로 수동 승인을 우회하지 않습니다.
- `python3`나 `find` 같은 프로그램을 등록하면 인자 기능까지 함께 허용되므로 정책 검토 단계에서 내장 명령 위험 카탈로그(`opermand-domain` `CommandRisks` / `command-risks.json`)의 경고를 확인한 뒤 OK를 선택하세요.
- `sudo` 정책은 제출된 구문에서 식별된 `sudo` 호출을 제어하며 OS 추가 권한을 부여하거나 이미 허용된 프로그램 내부 동작을 샌드박싱하지 않습니다.

## 2단계 정책 검토 및 저장 절차

모든 정책 변경은 엄격한 `Origin` 검사가 적용된 인증 관리자 HTTP 엔드포인트에서만 수행됩니다(MCP에는 정책 변경 도구가 없습니다).

1. `GET /api/command-policy`로 현재 리비전과 대상별 바인딩을 조회합니다.
2. `POST /api/command-policy/review`에 `{expectedRevision, policy: {targets: [...]}}`를 보내 내장 카탈로그 위험 피드백과 5분간 유효한 일회용 `reviewToken`을 발급받습니다.
3. `POST /api/command-policy`에 동일한 검토 정책, 리비전, `reviewToken`, `acknowledged: true`를 보내 확정합니다.

검토 없는 직접 저장, 후보 변경, 오래된 리비전, 불일치 대상 바인딩, 만료·재사용 토큰은 모두 거절됩니다. 미확정 검토 토큰은 서비스 재시작 시 소멸합니다. 대상별 초안은 페이지 메모리에만 유지되며 새로고침이나 탭 종료 시 사라집니다. 저장 응답이 유실되면 자동 재시도하지 말고 읽기 전용 새로고침으로 실제 적용 상태를 확인하세요.

## 작업 제출, `operationKey` 및 문맥 전달

- 명령, Python 소스, 다운로드는 MCP `submit`(`kind: "command"`, `"source"`, `"download"`)으로 제출하고 `observe`(`includeOutput: true`)와 `cancel`로 추적합니다([공개 MCP 도구 계약](mcp-tools.ko.md) 참조).
- `state`가 `pending`일 때만 승인 카드(`show-approval`)를 표시하세요. 승인 시 `approvalMode`는 `automatic` 또는 `owner`로 기록되며 재시작 후에도 보존됩니다.
- `submit`의 필수 입력 `operationKey`는 멱등 조회를 제공합니다. 동일한 키·대상·페이로드 재호출은 기존 작업을 반환하며 내용이 다르면 충돌로 거절합니다.
- `context`(선택적 사실 기반 작업 배경, 최대 8,192자, 특정 언어나 산문 형식 미강제)와 선택적 `displayContext`(관리자 UI 표시용 요약)는 비신뢰 요청자 주장으로 작업 기록에 결속됩니다. 명령이나 문맥에 비밀값을 넣지 마세요. 민감 입력 패턴은 잘리지 않고 거절됩니다.
- 작업은 영속 DB(`BRIDGE_DATA_DIR` 아래 H2 또는 PostgreSQL)에 저장됩니다. 재시작 시 진행 중이던 `evaluating`/`running` 작업은 `unknown`으로, 승인 대기는 `expired`로 복구되며 자동 재실행하지 않습니다.

## 명령 길이 상한

- **명령 원문:** UTF-8 기준 최대 32 KiB(32,768바이트). 초과 입력이나 잘못된 UTF-8은 잘라내지 않고 거절합니다. LF·CRLF·탭은 원문 그대로 보존하며 단독 CR과 숨은 제어 문자는 거절합니다.
- **명시적 Python 소스 (`python-source-v1`):** SHA-256과 고정 최소 환경(`LANG=C.UTF-8`, `LC_ALL=C.UTF-8`, `PATH=/usr/bin:/bin`)에 결속된 최대 16 KiB UTF-8 원문.
