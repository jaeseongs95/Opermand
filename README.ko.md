# Opermand

[English](README.md) | **한국어**

> 승인 기반 SSH 명령 실행, 모델 문맥 외 파일 전송, 관리형 OS 데스크톱 제어를 제공하는 벤더 독립 MCP 서버입니다.

[![Java real OpenSSH](https://img.shields.io/github/actions/workflow/status/jaeseongs95/Opermand/java-openssh.yml?branch=develop&label=Java%20OpenSSH&style=flat-square)](https://github.com/jaeseongs95/Opermand/actions/workflows/java-openssh.yml)
[![Release](https://img.shields.io/github/v/release/jaeseongs95/Opermand?style=flat-square)](https://github.com/jaeseongs95/Opermand/releases)
[![License](https://img.shields.io/badge/license-AGPL--3.0--or--later-blue?style=flat-square)](LICENSE)

```mermaid
flowchart LR
    Agent["에이전트 / MCP 호스트"] -->|HTTPS MCP| Server["Opermand 서버 (Java 25)"]
    Owner["소유자 브라우저"] -->|HTTPS 관리자 포털| Server
    Client["파일 전송 클라이언트"] -->|직접 HTTPS / UUID 임시 보관| Server
    Server -->|호스트 키 고정 SSH / SFTP| Targets["Linux 및 Windows 대상"]
    Server -->|관리형 X11 / RFB| Desktops["원격 OS 데스크톱"]
```

## 주요 기능
- **승인 기반 명령 실행**: 영속 작업 ID(`targets`, `submit`, `observe`), 결정론적 명령 정책 규칙, 대상별 대기열 및 동시 실행 제한을 바탕으로 Linux 셸 명령, Windows PowerShell 명령, 명시적 Python 스크립트를 안전하게 실행합니다.
- **모델 문맥 외 직접 파일 전송**: 비공개 UUID 임시 저장소를 통한 직접 HTTPS 전송(`files copy`, `files move`, `files stat`, `files remove`)으로 바이너리 파일 바이트를 모델 문맥에 base64로 넣지 않고 배치합니다.
- **관리형 OS 데스크톱 제어**: 구성된 Linux X11 또는 RFB 대상에서 데스크톱 lease를 열고 화면 프레임을 관측하며 키보드·포인터 입력을 전달하고 세션을 종료합니다.
- **관리자 웹 포털**: 서비스 재시작 없이 SSH 대상 서버 동적 추가·편집·활성/비활성 전환·연결 테스트·제거, 승인 대기 요청 검토, 명령 정책 및 동시성·용량 관리, 장치 토큰 발급·폐기, 실행 이력 조회, 중단 작업 정합성 복구(reconciliation)를 제공합니다.
- **Java 25 멀티모듈 서버**: Java 25와 Spring Boot 4 기반으로 H2 영속 저장소, 스키마 마이그레이션, 선택적 HashiCorp Vault 비밀 참조, OIDC 또는 토큰 기반 관리자 인증을 통합 제공합니다.

## 사전 요구사항
- **서버 런타임**: Java 25 (소스 빌드 시 JDK 25, 실행 시 JRE 25 또는 Docker).
- **SSH 대상**: 호스트 키 검증(`tofu` 또는 `strict` 모드)이 가능한 Linux 또는 Windows OpenSSH 서버.
- **선택 구성**: Docker([docker/Dockerfile.java](docker/Dockerfile.java) 컨테이너 빌드용), HTTPS 기반 HashiCorp Vault, OIDC 인증 공급자.

## 설치

### 소스에서 빌드 (Java 25)

```bash
git clone https://github.com/jaeseongs95/Opermand.git
cd Opermand/java
./gradlew --no-daemon :opermand-server:bootJar
```

### 컨테이너 이미지 빌드

```bash
docker build -f docker/Dockerfile.java -t opermand:4.3.4 .
```

## 빠른 시작

서로 다른 16자 이상의 고엔트로피 토큰 2개를 준비해 루프백 환경에서 서버를 기동합니다:

```bash
export BRIDGE_MCP_TOKEN="replace-with-strong-mcp-token-32-chars"
export BRIDGE_ADMIN_TOKEN="replace-with-strong-admin-token-32-chars"
export BRIDGE_DATA_DIR="/var/lib/opermand"
java -jar java/opermand-server/build/libs/opermand-server.jar
```

또는 비루트 사용자(`10001:10001`)로 구성된 컨테이너 이미지를 실행합니다:

```bash
docker run --rm -p 127.0.0.1:39124:39124 -p 127.0.0.1:39125:39125 \
  -e BRIDGE_MCP_TOKEN="replace-with-strong-mcp-token-32-chars" \
  -e BRIDGE_ADMIN_TOKEN="replace-with-strong-admin-token-32-chars" \
  -v opermand-data:/var/lib/opermand \
  opermand:4.3.4
```

로컬 헬스체크를 확인합니다:

```bash
curl -fsS http://127.0.0.1:39124/health
```

정상 실행 시 출력 예시:

```json
{"status":"UP"}
```

MCP 클라이언트를 `http://127.0.0.1:39124/mcp`(운영 환경에서는 보호된 HTTPS 뒤로 공개)에 연결해 도구 목록을 새로고침한 뒤 첫 명령을 실행합니다:

1. `targets({})`를 호출해 활성 대상, `revision`, 지원 기능을 조회합니다.
2. 고유한 `operationKey`로 `submit`을 호출합니다:

```json
{
  "kind": "command",
  "operationKey": "quickstart-hostname-0001",
  "target": "<target-id>",
  "expectedTargetRevision": "<revision-from-targets>",
  "command": "hostname"
}
```

3. 반환된 `data.id`로 작업이 종료 상태에 도달할 때까지 `observe`를 호출합니다:

```json
{
  "id": "<request-id>",
  "waitMs": 0,
  "includeOutput": true
}
```

## 주요 설정

Opermand 4.3.4가 지원하는 핵심 환경변수입니다:

| 환경변수 | 필수 | 기본값 | 설명 |
| --- | :---: | --- | --- |
| `BRIDGE_MCP_TOKEN` | 예 | — | 기본 MCP 클라이언트 Bearer 토큰(최소 16자, `BRIDGE_ADMIN_TOKEN`과 달라야 함) |
| `BRIDGE_MCP_AGENT_TOKENS` | 아니오 | `""` | 에이전트별 MCP 소유자 격리를 위한 쉼표 구분 `agentId=token` 목록 (토큰당 최소 16자) |
| `BRIDGE_ADMIN_TOKEN` | token 모드 | — | `BRIDGE_ADMIN_AUTH_MODE=token`일 때 사용하는 관리자 토큰(최소 16자, `OWNER` 역할) |
| `BRIDGE_OPERATOR_TOKEN` | 아니오 | — | 조회·승인·거부 작업에 사용할 수 있는 선택적 `OPERATOR` 권한 Admin API 토큰(최소 16자) |
| `BRIDGE_VIEWER_TOKEN` | 아니오 | — | 읽기 전용 모니터링을 위한 선택적 `VIEWER` 권한 Admin API 토큰(최소 16자) |
| `BRIDGE_ADMIN_AUTH_MODE` | 아니오 | `token` | 관리자 인증 방식(`token` 또는 `oidc`) |
| `BRIDGE_ADMIN_ORIGIN` | 아니오 | `""` | 관리자 포털의 공개 `https://` origin |
| `BRIDGE_MCP_PORT` | 아니오 | `39124` | MCP 엔드포인트 로컬 수신 포트 |
| `BRIDGE_ADMIN_PORT` | 아니오 | `39125` | 관리자 웹 포털 및 API 로컬 수신 포트 |
| `BRIDGE_DATA_DIR` | 아니오 | OS 기본값 | DB, 임시 파일 저장소, 감사 로그를 보관하는 영속 디렉터리 |
| `BRIDGE_HOST_KEY_MODE` | 아니오 | `strict` | SSH 호스트 키 검증 모드(`strict` 또는 `tofu`; 미등록 호스트 자동 신뢰가 필요하면 `known_hosts`를 사전 등록하거나 `tofu` 지정) |
| `BRIDGE_UI_ENABLED` | 아니오 | `false` | 선택형 MCP Apps UI 도구 활성화 여부(접두사 `BRIDGE_UI_TOOL_PREFIX`, 기본 `opermand_`) |
| `BRIDGE_TRANSFER_MAX_BYTES` | 아니오 | `67108864` | 파일당 최대 전송 크기(기본 64 MiB) |
| `BRIDGE_TRANSFER_BUDGET_BYTES` | 아니오 | `536870912` | 대상 간 공유 임시 저장 예산(기본 512 MiB) |
| `BRIDGE_VAULT_URL` | 아니오 | `""` | 비밀 참조용 `https://` HashiCorp Vault 주소(`BRIDGE_VAULT_MOUNT` 기본값 `secret`) |
| `BRIDGE_SOURCE_URL` | 아니오 | `""` | 관리자 UI 푸터와 MCP 안내에 표시할 대응 소스 `https://` URL |

> **2.x 또는 3.x에서 업그레이드 시**: Opermand `4.0.0`은 기존 에이전트 CLI 엔드포인트(`/api/agent-cli*`), `AGENT_CLI_*` 작업 유형, 관리자 콘솔 탭 및 `agent_cli_request` 테이블(`V17` 마이그레이션)을 제거하고, 내장 스키마 `V18` 기반 동적 SSH 대상 서버 관리·실시간 Hot-Reload·하이브리드 자격증명(AES-256-GCM Write-Only 보관소 포함)·`/servers` SSH 연결 테스트 기능을 제공합니다. 업그레이드 전 [v4.0.0 릴리즈 노트](docs/releases/v4.0.0.ko.md), [v3.5.0 릴리즈 노트](docs/releases/v3.5.0.ko.md), [v3.4.3 릴리즈 노트](docs/releases/v3.4.3.ko.md), [v3.4.2 릴리즈 노트](docs/releases/v3.4.2.ko.md), [v3.4.1 릴리즈 노트](docs/releases/v3.4.1.ko.md), [v3.4.0 릴리즈 노트](docs/releases/v3.4.0.ko.md), [v3.3.0 릴리즈 노트](docs/releases/v3.3.0.ko.md), [v3.2.2 릴리즈 노트](docs/releases/v3.2.2.ko.md), [v3.2.1 릴리즈 노트](docs/releases/v3.2.1.ko.md), [v3.2.0 릴리즈 노트](docs/releases/v3.2.0.ko.md), [v3.1.0 릴리즈 노트](docs/releases/v3.1.0.ko.md), [v3.0.1 릴리즈 노트](docs/releases/v3.0.1.ko.md), [v3.0.0 릴리즈 노트](docs/releases/v3.0.0.ko.md), [CHANGELOG.ko.md](CHANGELOG.ko.md)를 확인하세요.

## 보안 모델
- **엄격한 인증 경계 분리**: MCP 연결 인증, 관리자 인증(`token` 또는 `oidc`), 대상 SSH 계정의 실제 OS 권한, 선택형 원격 데스크톱 자격증명을 독립된 경계로 강제합니다.
- **주체별 격리 및 안전 기본값**: 파일 전송 객체와 데스크톱 lease는 소유 주체별로 격리되며, 선택형 UI 도구는 기본 비활성화(`BRIDGE_UI_ENABLED=false`), 컨테이너는 비루트(`10001:10001`)로 실행되고 외부 비밀 저장소는 `https://`만 허용합니다.
- **속도 제한 및 안전한 파일 저장**: 인증 엔드포인트는 범위별 속도 제한을 적용하며, 비공개 파일과 환경설정 변경은 소유자 전용 권한 및 낙관적 revision 검증을 수행합니다.
- **취약점 제보**: 보안 취약점은 공개 GitHub Issue에 등록하지 마세요. 비공개 제보 절차와 지원 버전은 [SECURITY.ko.md](SECURITY.ko.md)를 참고하세요.

## 문서 안내

| 문서 | 설명 |
| --- | --- |
| [CHANGELOG](CHANGELOG.ko.md) | 버전별 변경 이력 및 업그레이드 요약 ([English](CHANGELOG.md)) |
| [v4.3.4 릴리즈 노트](docs/releases/v4.3.4.ko.md) | 최신 4.3.4 모바일 승인·거부 안정화: 정적 자산·OIDC 콜백 영속 세션 회전 경합 제거, iOS WebKit 지문 일관 분류, 유한 1회 CSRF 자동 복구·프록시 HTML 가로채기 감지, bfcache/백그라운드 동기화 및 44px 터치 타깃·카드 인라인 재인증/재로그인 안내 ([English](docs/releases/v4.3.4.md)) |
| [v4.3.3 릴리즈 노트](docs/releases/v4.3.3.ko.md) | 4.3.3 전용 `/updates` 관리자 메뉴·중복 옵션 SSOT 정리·기본 파비콘, 다중 오리진 MCP 라우트 핀 격리, Windows 명령 문법·내장 DB 경로 보안 강화 및 커널 락 기반 데몬·대기자 안정화 ([English](docs/releases/v4.3.3.md)) |
| [v4.3.2 릴리즈 노트](docs/releases/v4.3.2.ko.md) | 4.3.2 명령·경로·환경설정·파일시스템 경계 보안 강화, 원자적 감시 슬롯·다중 청크 공정 폴링, 유한 타임아웃 데몬 IPC·엄격 라우팅·전 호스트 깨우기 수명주기 안정화 ([English](docs/releases/v4.3.2.md)) |
| [v4.3.1 릴리즈 노트](docs/releases/v4.3.1.ko.md) | 4.3.1 초저지연 long-poll Antigravity 사이드카 릴레이, 무창 데몬 수명주기(`SessionStart` 및 `daemon --stop`), Claude 다중 슬라이스 `--wait`·`mcp_server` 매칭, Codex 서버명 정규화 및 데몬 라우트 자격 격리 ([English](docs/releases/v4.3.1.md)) |
| [v4.3.0 릴리즈 노트](docs/releases/v4.3.0.ko.md) | 4.3.0 비동기 다중 일괄 감시(`POST /api/operations/watch`), 상주 완료 데몬·Antigravity 사이드카 릴레이, 24개 MCP 도구 SHA-256 게이트 및 보안·안정성 강화 ([English](docs/releases/v4.3.0.md)) |
| [v4.2.2 릴리즈 노트](docs/releases/v4.2.2.ko.md) | 4.2.2 전 호스트 유휴 완료 깨우기(`CompletionWaker`), Claude Code·Codex·Antigravity 네이티브 훅 계약 정렬 및 신규 설치 워처 수정 ([English](docs/releases/v4.2.2.md)) |
| [v4.2.0 릴리즈 노트](docs/releases/v4.2.0.ko.md) | 4.2.0 클라이언트 서버 완료 감시·3호스트 자동 알림 및 전체 24개 MCP 도구 계약 정렬 ([English](docs/releases/v4.2.0.md)) |
| [v4.0.0 릴리즈 노트](docs/releases/v4.0.0.ko.md) | 4.0.0 동적 대상 서버 관리(`V18`), Write-Only 암호화 보관소 및 에이전트 CLI 제거(`V17`) ([English](docs/releases/v4.0.0.md)) |
| [v3.5.0 릴리즈 노트](docs/releases/v3.5.0.ko.md) | 3.5.0 전용 `/sessions` 콘솔, 세션·재인증·명령 검사 강화 및 동시성 수정 ([English](docs/releases/v3.5.0.md)) |
| [v3.4.3 릴리즈 노트](docs/releases/v3.4.3.ko.md) | 3.4.3 레거시 `profiles.toml` 호환성 및 마이그레이션 전 설정 선검증 핫픽스 ([English](docs/releases/v3.4.3.md)) |
| [v3.4.2 릴리즈 노트](docs/releases/v3.4.2.ko.md) | 3.4.2 세션·인증·명령·SQL/LRU·설치 스크립트 보안 강화 및 영·한 문서 동등성 ([English](docs/releases/v3.4.2.md)) |
| [v3.4.1 릴리즈 노트](docs/releases/v3.4.1.ko.md) | 3.4.1 `auth_time` 미제공 OIDC 공급자용 ID 토큰 `iat` 폴백 수정 ([English](docs/releases/v3.4.1.md)) |
| [v3.4.0 릴리즈 노트](docs/releases/v3.4.0.ko.md) | 3.4.0 회전 영구 관리자 세션, 원클릭 자가 업데이트, 모바일 이력 UI 및 보안 강화 ([English](docs/releases/v3.4.0.md)) |
| [v3.3.0 릴리즈 노트](docs/releases/v3.3.0.ko.md) | 3.3.0 보안 강화, 기본 호스트 키 strict 전환, 에이전트별 범위 토큰 및 클라이언트 패키징 ([English](docs/releases/v3.3.0.md)) |
| [v3.2.2 릴리즈 노트](docs/releases/v3.2.2.ko.md) | 3.2.2 OIDC 관리자 세션의 상세 조회·기기 토큰·데스크톱·파일 전송 인증 수정 ([English](docs/releases/v3.2.2.md)) |
| [v3.2.1 릴리즈 노트](docs/releases/v3.2.1.ko.md) | 3.2.1 관리자 콘솔 탭 UI, 작업 화면 단순화, 기기 토큰 안내 및 종료 안정성 개선 ([English](docs/releases/v3.2.1.md)) |
| [v3.2.0 릴리즈 노트](docs/releases/v3.2.0.ko.md) | 3.2.0 관리자 콘솔 UI/UX 개편, 접근성 및 모바일 내비게이션 ([English](docs/releases/v3.2.0.md)) |
| [v3.1.0 릴리즈 노트](docs/releases/v3.1.0.ko.md) | 3.1.0 OS 키체인, 관리자 콘솔 기능, 데스크톱 MCP 연결, 패키징 및 보안 강화 ([English](docs/releases/v3.1.0.md)) |
| [v3.0.1 릴리즈 노트](docs/releases/v3.0.1.ko.md) | 3.0.1 관리자 UI 다국어화 및 사용성 개선 ([English](docs/releases/v3.0.1.md)) |
| [v3.0.0 릴리즈 노트](docs/releases/v3.0.0.ko.md) | 3.0.0 주요 변경 사항 및 2.x 업그레이드 안내 ([English](docs/releases/v3.0.0.md)) |
| [보안 정책](SECURITY.ko.md) | 지원 버전 및 비공개 취약점 제보 절차 ([English](SECURITY.md)) |
| [기여 정책](CONTRIBUTING.ko.md) | 단독 저작권 기반 기여 정책 및 유지관리자 검증 명령 ([English](CONTRIBUTING.md)) |
| [클라이언트 설치](docs/client-install.ko.md) | PC 클라이언트 설치, 다중 오리진 `completion-watch.json` 및 3개 호스트 완료 훅 ([English](docs/client-install.md)) |
| [아키텍처](docs/architecture.ko.md) | 시스템 구성요소와 신뢰 경계 ([English](docs/architecture.md)) |
| [관리자 로그인 안내](docs/admin-login.ko.md) | 토큰 및 OIDC 브라우저 인증 안내 ([English](docs/admin-login.md)) |
| [MCP 도구 계약](docs/mcp-tools.ko.md) | 공개 도구 스키마, 작업 상태, 오류 코드 ([English](docs/mcp-tools.md)) |
| [대상 및 Windows 설정](docs/multi-targets.ko.md) | 다중 대상 프로필 및 [Windows OpenSSH 구성](docs/windows-targets.ko.md) ([English](docs/multi-targets.md)) |
| [데스크톱 및 비밀 관리](docs/desktop.ko.md) | 관리형 GUI 구성 및 [비밀 참조 안내](docs/secret-management.ko.md) ([English](docs/desktop.md)) |
| [GitHub Releases](https://github.com/jaeseongs95/Opermand/releases) | 공개 릴리즈 배포본 및 체크섬 |

## 개발 및 테스트

```bash
cd java
./gradlew --no-daemon check checkDependencyLicenses
```

로컬 Playwright 브라우저 캐시를 활용한 선택형 헤드리스 Chromium 관리자 UI 통합 테스트 실행:

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

## 라이선스

Opermand(3.0.0 이상)는 [GNU Affero General Public License 3판 또는 (선택에 따라) 그 이후 판](LICENSE)(`AGPL-3.0-or-later`)으로 배포하며, 제7조 추가 조항과 제13조 대응 소스 제공 고지는 [ADDITIONAL-TERMS.ko.md](ADDITIONAL-TERMS.ko.md)([English](ADDITIONAL-TERMS.en.md))에 따릅니다.

저작권자(`Jaeseong Song`)로부터 별도의 상용 라이선스를 취득할 수 있습니다. 듀얼 라이선스를 위한 단독 저작권 유지를 위해 이 저장소는 외부 pull request와 코드 기여를 받지 않으며, 자세한 정책은 [CONTRIBUTING.ko.md](CONTRIBUTING.ko.md)([English](CONTRIBUTING.md))를 참고하세요.

`2.4.2` 이하 릴리즈는 MIT 라이선스로 공개되었으며, MIT 조건은 이미 공개된 해당 릴리즈 사본에만 계속 적용됩니다. 자체 라이선스 고지가 포함된 파일(`native/freerdp-input/`, `java/gradle/wrapper/`, `Apache-2.0`)은 각 라이선스를 유지합니다.
