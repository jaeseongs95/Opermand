# 아키텍처와 신뢰 경계

[English](architecture.md) | **한국어** · [README](../README.ko.md)

이 문서는 **Opermand**의 Java 25 모듈 구조, 공개 MCP 계약, 저장소 내구성, 데스크톱 제어 경계 및 검증 게이트를 설명합니다.

## Java 25 모듈 및 계층 경계

| 모듈 (`java/`) | 책임 | 의존 경계 |
| --- | --- | --- |
| `opermand-domain` | 작업·승인 상태 전이, 스케줄링 불변식, 명령·경로 규칙, 다이제스트 및 강한 값 타입 | 파일시스템·HTTP·DB·호스트 SDK 직접 접근 금지. |
| `opermand-app` | 작업·파일 스테이징/전송·대상·용량·데스크톱 lease·감사 유스케이스 | 도메인 규칙과 주입된 포트 조율, HTTP/MCP 프레임워크 의존 없음. |
| `opermand-desktop` | 데스크톱 세션 lease, 원격 Linux `Xvnc` 엔드포인트 조율 및 경계 강화 순수 Java RFB 3.8 클라이언트(`io.xpipe:vernacular`) | domain/app 포트 및 SSH 포워딩 채널만 사용. |
| `opermand-ssh` | 엄격 호스트 키 검증, 연결 풀링, 명령 실행, SFTP 전송, Windows PowerShell 도우미 | SSH 전송 라이브러리를 포트 뒤로 격리. |
| `opermand-store` | Spring Data JDBC 저장소, 기본 내장 H2(또는 PostgreSQL 등 사용자 제공 JDBC 드라이버), 내장 ANSI SQL 스키마 마이그레이션 러너(`db/expand`), 암호화 비밀 보관소 및 아티팩트 저장소 | 소유자 전용 권한(`PosixPrivateStorage` / `AclPrivateStorage`), 파라미터 바인딩, 트랜잭션 경계 강제. |
| `opermand-migrate` | 독립형 2.x SQLite → 3.0+ 마이그레이션 CLI(`opermand-migrate.jar`, `sqlite-jdbc`를 포함하는 유일한 모듈) 및 설정 계약 검증 | 런타임 요청 처리와 분리되며 `opermand-store`와 `opermand-domain`만 의존. |
| `opermand-web` | 관리자 웹 UI 정적 자산(`java/opermand-web/src/main/resources/static/`), 다국어 카탈로그(`assets/i18n.js`), CSRF/Origin 가드 및 영속 회전 세션 | Node 24 JS 단위 테스트 및 Playwright UI 테스트로 검증. |
| `opermand-server` | Spring Boot 4 조립 루트, 24개 MCP 도구 + SHA-256 설명 무결성 게이트, HTTP API, OIDC/토큰 인증 및 패키징 | 전체 서버 모듈 조립 및 fail-closed 보안 기본값 강제. |
| `opermand-client` | 배포형 PC 클라이언트(`opermand-client.jar`) 업로더, 완료 수신함, 상주 일괄 감시 데몬, Antigravity 사이드카 릴레이 및 호스트 훅 | `opermand-domain`만 의존(`SafeFilesystem`, 단조 시계, 로컬 IPC). |
| `opermand-arch-checks` | ArchUnit 및 소스 규칙(`A-DIR`, `A-CYCLE`, `A-ENV`, `A-JSON`, `A-THREAD`, `A-UTIL`, `A-SWALLOWED-CATCH`) | 모든 Gradle `check` 실행 시 자동 검증. |

## MCP 도구 및 승인 경계

Opermand는 24개 중립 MCP 도구(`contractVersion: "3.0"`)를 제공합니다.

| 도구 그룹 | 계약 |
| --- | --- |
| `targets` | 대상 revision, capability, 파일 정책 및 실행 한도 조회 |
| `submit` | `operationKey` 및 선택적 `expectedTargetRevision`에 결속된 `command`, Python `source`, `download` 제출 |
| `observe`, `cancel` | 상태·페이지 분할 정제 출력 조회 및 명시적 취소 요청(자동 재실행 없음) |
| `artifact-begin`, `artifact-chunk`, `artifact-status`, `artifact-finish`, `artifact-read` | 크기/해시 결속 base64 청크 스테이징 및 승인된 다운로드 스냅샷 읽기 |
| `files` | 소유자 스테이징 UUID 대상 `stat`, `copy`, `move`, 임시 `remove` |
| `desktop-open`, `desktop-status`, `desktop-observe`, `desktop-input`, `desktop-close` | SSH `direct-tcpip` 경유 PNG 프레임 관측 및 단조 증가 시퀀스 입력 |
| `show-*` 및 `ui-*` (선택 UI 플래그) | 카드 열기 도구 3종 및 비공개 `_meta.ui`로 격리된 소유자 앱 전용 도구 6종 |

PC 파일은 독립 배포 클라이언트 `opermand-client.jar`가 소유자 인증 HTTPS(`/api/artifacts`)로 직접 전송하고 UUID만 반환해 원격 MCP `files`에 넘깁니다. 자세한 사용법은 [파일 클라이언트 안내](client-files.ko.md)와 [MCP 도구 계약](mcp-tools.ko.md)을 참고하세요.

## 영속 실행, 용량 및 파일 수명

- **영속 작업 및 스케줄러**: 원격 실행 전 상태를 영속화하며, 서버 재시작 시 진행 중이던 `starting`/`running`/`terminating` 작업은 `unknown`으로 전환되어 자동 재실행하지 않습니다.
- **실행 한도 재정의**: 전역(`queueCapacity`, `maxConcurrency`) 및 대상별 한도는 낙관적 revision 검증(`/api/capacity`)으로 갱신합니다.
- **아티팩트 및 스테이징 한도**: 파일당 최대 64 MiB(기본 스테이징 총량 512 MiB, 승인 유효시간 1시간, 다운로드 티켓 기본 10분). 구형 배포·이력 이전 절차는 [배포 및 이력 이전 안내](deployment-180.ko.md)를 참고하세요.

## 실제 OS 데스크톱

운영 원격 데스크톱 전송 경로는 관리자 UI 또는 MCP → `opermand-desktop` → 순수 Java RFB 3.8 클라이언트(fail-closed 보안·프레임 경계가 적용된 `io.xpipe:vernacular`) → SSH `direct-tcpip` 루프백 포워딩입니다. 운영 세션은 순수 Java RFB 3.8 클라이언트만 사용하여 기존 루프백 RFB 세션 또는 격리된 원격 Linux `Xvnc` 세션에 연결합니다. [`native/freerdp-input/`](../native/freerdp-input/README.ko.md)의 격리 FreeRDP `AGNI` 제어 채널 소스는 3.0 이후 보류된 Windows RDP 후속 작업을 위한 선택적 참조 빌더로만 유지되며 기본 JAR·Debian·RPM·Windows 배포판에는 포함되지 않습니다([외부 프로그램](external-programs.ko.md), [실제 GUI 데스크톱](desktop.ko.md)).

## 관리자 화면, 인증 및 다국어

관리자 인증은 `token`(기본값)과 단일 소유자(`sub`) 기반 `oidc` Spring Security 세션(`HttpOnly; Secure; SameSite=Strict`)을 지원합니다. 관리자 UI 다국어(`java/opermand-web/src/main/resources/static/assets/i18n.js`)는 한국어(`ko`)·영어(`en`) 카탈로그, BCP 47 정규화 및 `Intl` 서식을 제공합니다([다국어 규격](i18n.ko.md)).

## 검증 게이트

검증 체계는 Java 단위·통합 테스트(`./gradlew --no-daemon check checkDependencyLicenses`), ArchUnit 구조 검사, `.nvmrc` 기준 Node 24 관리자 UI JS 단위 테스트(`node --test java/opermand-web/src/test/js/*.mjs`), Playwright UI 통합 테스트(`:opermand-server:uiPlaywrightTest`), Linux/Windows 실서버 OpenSSH 워크플로, OS 패키징 스모크 및 SonarQube Quality Gate 통과를 포함합니다.
