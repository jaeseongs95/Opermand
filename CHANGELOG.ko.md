# 변경 이력 (Changelog)

[English](CHANGELOG.md) | **한국어**

**Opermand**(구 SSH Approval Portal)의 모든 주요 변경 사항을 이 문서에 기록합니다.

본 문서는 [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/) 및 [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html) 규격을 따릅니다.

## [미발행]

## [4.5.4] - 2026-12-26

> `v4.5.4` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.5.4.ko.md](docs/releases/v4.5.4.ko.md)([English](docs/releases/v4.5.4.md))에서 확인할 수 있습니다.

### 보안 강화
- **명령 정책·OAuth 및 API 입력 강화**: POSIX 셸 정책 분석의 동적 인자 fail-closed 검사를 확대하고 Windows 차단 목록 일원화·숨김 유니코드·선형 시간 CLIXML 디코딩을 강화했으며, HTTPS `__Host-` 핸드오프 쿠키 범위와 브라우저 오리진 필터 선행 배치, 관리자·OAuth API의 엄격한 JSON 정수·배열 검증, OAuth 수동 JSON 파싱 전 속도 제한 및 쿼리 문자열 자격증명 차단을 적용했습니다.
- **선행 I/O 링크 체인 검증 및 자격증명 위생**: 저장소 볼트, 마이그레이션 도구 및 클라이언트 파일시스템 진입점 전반에서 OS I/O 전에 원시·정규화 상위 링크 체인을 검증하고, CLI·데몬 HTTP 전송의 Bearer 토큰 검증과 예외 메시지 마스킹, 클라이언트 하위 프로세스 민감 환경변수 정리 및 Windows 서비스 스크립트 경로 검사를 강화했습니다.

### 변경사항
- **동시성·저장소 및 수명주기 신뢰성**: 대상 관리 커밋 후 정리를 데이터베이스 트랜잭션 경계와 분리하고 OAuth 서명 키링 갱신을 직렬화했으며, 첨부 키링의 JVM 스트라이프·OS 파일 잠금과 원자적 재적재, 대량 SQL 조회 배치 분할, 환경 파일 백업 보관 상한, Windows 서비스 비동기 종료 완료 보장, `opermand-client`의 O(1) 상한 인박스 압축 및 `4.5.4` 패키징·영한 문서 동기화를 반영했습니다.
- **빌드·배선 및 런타임 경계**: Gradle `9.9.4`, Spring Boot `4.1.4`, Spring AI `2.0.4`, Jackson `2.23.1` / `3.3.1`, H2 `2.6.260`, Objenesis `3.6`(테스트), Tomcat `11.0.30`, Bouncy Castle `1.87`로 갱신하고 미사용 전이 의존성 `android-json`을 제외했습니다. 의존성 라이선스 검사를 병렬 안전 `opermand.license-check` 컨벤션 플러그인(`java/build-logic`, 서브프로젝트별 수집·루트 집계)으로 이전하고, 선택적 PostgreSQL 18 Docker 검증(`:opermand-store:externalDbmsTest`; 제품 JAR 및 기본 `./gradlew check`는 H2 전용)을 추가했으며, 명시적 Spring 빈 배선과 엄격한 UTF-8·기동·종료·스케줄 경계, OS 중립 데이터 디렉터리 콜론 검증 및 Windows 원격 템플릿 `.ps1.tmpl` 전환(엄격 UTF-8 디코딩 및 스트림·프로세스 해제)을 반영했습니다.

### 버그 수정
- **관리자 콘솔·MCP 카드 및 운영 경계 수정**: 관리자 콘솔 스크립트의 동결 열거형 계약과 프로토타입 안전 조회를 완료하고, MCP 카드 작업 전환 초기화·재렌더링 중 업로드 진행 보존, OAuth 폴링·재인증 버튼 상태 보호 및 장치 해지 계약 처리, 미지원 CLI 플래그·인터럽트 자식 프로세스 정리, 초기 기동 경합 고아 키 방지 및 마이그레이션 복구·자가 업데이트 리다이렉트 진단을 개선했습니다.
- **SFTP 취소·모바일 뷰포트 및 클라이언트 fail-closed 수정**: SFTP 취소 종료 패킷 순서와 중복을 정리해 최대 한 번·유예 이후 미전송을 보장하고, 모바일 뷰포트 내 인라인 카드 피드백 표시와 POSIX/ACL 미지원 저장소에서의 `opermand-client` fail-closed 동작을 반영했습니다.

## [4.5.3] - 2026-12-14

> `v4.5.3` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.5.3.ko.md](docs/releases/v4.5.3.ko.md)([English](docs/releases/v4.5.3.md))에서 확인할 수 있습니다.

### 보안 강화
- **OAuth 2.1 검증·속도 제한 상한 및 Bouncy Castle 정렬**: 비정상 JWT 세그먼트 디코딩 처리를 강화하고 동적 클라이언트 등록 속도 제한기 항목 상한을 적용했으며, 서명 키 감사 메모 길이를 제한하고 해지·정책 감사를 보강하는 한편 전 하위 모듈의 Bouncy Castle 공급자를 `1.86`으로 통일했습니다.
- **비추적 파일 열기·로컬 경로 검증 및 임시 비밀 메모리 최소화**: 아티팩트 저장소, 비밀 저장소, 마이그레이션 입력, 백업 복원 및 클라이언트 감시·상태·인박스 경로 전반에 `NOFOLLOW_LINKS`와 엄격 UTF-8 디코딩을 적용하고, 대상 비밀 저장소 루트 선행 로컬 경로 검증과 서비스 설치 스크립트 Windows 예약 장치명·대체 데이터 스트림 검사를 강화했으며, 임시 VNC 비밀번호를 `CharBuffer` 직접 인코딩 후 즉시 초기화하도록 개선했습니다.
- **관리형 데스크톱 종료 명령 이스케이프 강화**: 원격 `Xvnc` 종료 셸 명령 인용을 강화하고 데스크톱 세션 상태를 타입화된 열거형으로 통일했습니다.

### 변경사항
- **JDK 25 표준 API 전환 및 아키텍처 규칙 확장**: OS 이름 분기, 널 장치 래퍼, 외부 ACL 셸 호출을 JDK 25 표준 파일 속성 뷰와 기능 탐지로 전환하고, 아키텍처 규칙 검사를 테스트·빌드 소스와 명시적 네이티브 경계 허용 목록까지 확장했습니다.
- **도메인·API·관리자 콘솔 타입 계약 정립**: 공통 인증·호스트 키 모드를 도메인 열거형으로 승격하고, 관리자 HTTP 오류 코드 및 클라이언트 IPC·WAL·감시 상태 전용 열거형을 추출했으며, 관리자 콘솔 정적 JavaScript 모듈 전반의 계약·상태 상수를 동결 열거형(`Object.freeze`)으로 통일했습니다.
- **예외 진단·핫패스 성능 개선 및 CI 릴리즈 자동화**: 예외 원인과 정리 실패(`suppressed`) 보존을 전 경로에 적용하고, 셸 문법 분석기와 명령줄 가져오기의 예외 기반 제어 흐름을 제거했으며, 타입화된 크기 초과 예외와 핫패스 정규식 사전 컴파일을 적용했습니다. 또한 `.github/workflows/release.yml`로 SLSA 출처 증명 포함 원자적 영·한 GitHub Release 발행을 자동화하고 아키텍처·데스크톱·외부 프로그램·기여자 문서를 영·한 동등 정렬했습니다.

### 버그 수정
- **관리자 콘솔 OAuth 스타일·오류 로깅 및 테스트 픽스처**: OAuth 테이블 줄바꿈, 보조 스타일, 다국어 키 및 장치 관찰 소유권 범위를 정비하고, 릴리즈 확인·출력 싱크 실패 시 전체 예외 정보를 로깅하도록 보완했으며, Windows NTFS 정션 테스트 헬퍼 일원화, Windows 교체 스크립트 종료 처리 보강 및 Linux OverlayFS 테스트 호환성을 개선했습니다.

## [4.5.2] - 2026-12-13

> `v4.5.2` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.5.2.ko.md](docs/releases/v4.5.2.ko.md)([English](docs/releases/v4.5.2.md))에서 확인할 수 있습니다.

### 업그레이드 및 호환성 안내
- 서버 기동 시 지원하는 모든 데이터베이스에 `V22` 확장 마이그레이션이 자동 적용되어 OAuth 클라이언트의 최초 승인 시각과 동의 감사 이벤트를 기록합니다.
- `/api/oauth/**` 전체 엔드포인트와 `/api/environment`의 OAuth 설정 키 변경에 대화형 소유자 브라우저 세션과 재인증이 필수로 적용됩니다(정적 Bearer 토큰은 `403 FORBIDDEN`).
- OAuth 활성화 및 주소 저장 시 MCP 리소스 주소 일치, MCP 리소스 호스트와 관리자 인가 호스트 간 오리진 분리, `/oauth/authorize` 경로 규칙을 일관되게 검증합니다.

### 보안 강화
- **MCP Origin 및 스로틀 격리**: 비허용 `Origin`·크로스 사이트 fetch 메타데이터 요청을 토큰 검증과 분리해 즉시 `403 ORIGIN_REJECTED`로 거부하고, Bearer 토큰이 없는 요청은 스로틀에서 제외하며 미등록 호스트 스로틀 범위를 격리했습니다.
- **브라우저 세션 전용 OAuth 관리 및 동의 감사 기록 (`V22`)**: `/api/oauth/**` 전 엔드포인트와 `/api/environment`의 OAuth 키 변경을 재인증이 완료된 대화형 소유자 브라우저 세션으로 제한하고, 동의 승인·거부를 감사 로그에 원자적으로 기록합니다.
- **DCR 및 긴급 일괄 무효화 강화**: 허용 해제 DCR 호스트의 거절 시 외부 리다이렉트를 차단하고 인가 코드 교환에서도 허용 호스트를 재검증하며, DCR 클라이언트 이름 제어·서식 문자 선행 검증과 호스트·사유 유니코드 검증을 강화하고 **전체 연결 끊기**가 대기 동의 → 미소비 인가 코드 → 활성 토큰 패밀리 순으로 원자적 일괄 무효화하도록 개선했습니다.
- **Windows 덮어쓰기 NTFS 보안 메타데이터 보존**: Windows 대상 `overwrite=true` 업로드 시 리파스 포인트 검증과 백업 롤백을 포함한 Win32 `ReplaceFile` 교체를 적용해 명시적 NTFS DACL, 소유자, 무결성 레이블, 생성 시각을 보존합니다.

### 변경사항
- **OAuth 주소 교차 검증 및 진단 개선**: 기동 설정과 런타임 변경에 3종 URL 교차 검증을 통일하고 DCR 리다이렉트 호스트 거절 시 경고 로그와 `error_description`을 추가했습니다.
- **의존성 검증 및 CI 안정화**: `java/gradle/verification-metadata.xml`의 모든 해석 산출물 `sha256` 체크섬을 완결하고 BOM 버전을 `java/gradle.properties`에서 분리해 버전 변경 시 CI 캐시 무효화를 방지했으며, 워크플로 지수 백오프 재시도와 `CONTRIBUTING(.ko).md` 갱신 절차를 반영했습니다.

### 버그 수정
- **활성 동적 클라이언트 보존 (`V22`)**: 최초 승인 시각 추적으로 정상 승인 이력이 있는 활성 DCR 클라이언트를 정리 대상에서 보존합니다.
- **관리자 콘솔 OAuth UX 및 컨테이너 테스트 호환성**: 토큰 로그인 리다이렉트 시 `?tab=` 쿼리 파라미터를 보존하고, 관리자 OAuth 꺼짐 안내 문구와 클라이언트 문서 제목을 정리했으며 Linux OverlayFS 테스트 호환성을 개선했습니다.

## [4.5.1] - 2026-12-12

> `v4.5.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.5.1.ko.md](docs/releases/v4.5.1.ko.md)([English](docs/releases/v4.5.1.md))에서 확인할 수 있습니다.

### 변경사항
- **OAuth 관리 화면 탭 구성**: `/oauth` 화면의 항목을 설정·서버 화면과 같은 알약 탭(켜기·끄기와 주소, 토큰 정책, 클라이언트, 연결, 서명 키)으로 나눴습니다. 대기 중인 동의 요청과 관리자 OAuth 꺼짐 안내는 탭 위에 계속 보이고, 작업 후에도 보던 탭이 유지되며, `/oauth?tab=<이름>`으로 탭을 바로 열 수 있습니다.
- **문서**: OAuth(OIDC·HTTPS) 안내와 환경변수 편집기 안내가 새 탭 이름과 `/oauth?tab=` 링크를 가리키도록 고쳤고, OAuth 안내에는 내부 설계 결정 번호를 더 이상 적지 않습니다.

### 버그 수정
- **어떤 MCP 호스트 이름에서도 동작하는 고정 MCP 토큰**: v4.4.0부터 MCP 포트는 `Host`가 루프백, `BRIDGE_ADMIN_ORIGIN` 호스트, (OAuth가 켜졌을 때) `BRIDGE_OAUTH_PUBLIC_URL` 호스트 중 어느 것도 아니면 토큰을 확인하기 전에 `403 ORIGIN_REJECTED`로 거부했습니다. 그래서 문서의 Caddy 구성처럼 리버스 프록시가 공개 MCP 이름을 넘기는 설치는 OAuth 없이 v4.3.x에서 올리면 고정 토큰 클라이언트가 모두 끊겼습니다. 이제 유효한 `BRIDGE_MCP_TOKEN` 또는 `BRIDGE_MCP_AGENT_TOKENS` 값을 가진 요청은 v4.4.0 이전처럼 호스트와 관계없이 받습니다. 토큰이 없거나 틀린 요청, OAuth 액세스 토큰 요청, 인증 없는 `/health`는 계속 허용된 호스트에서만 받습니다.
- **OAuth가 꺼져 있을 때의 MCP 공개 주소**: OAuth를 끄면(또는 MCP OAuth가 꺼진 혼합 상태면) MCP 포트가 `BRIDGE_OAUTH_PUBLIC_URL` 호스트로 온 모든 요청을 `403 ORIGIN_REJECTED`로 거부하던 문제를 고쳤습니다. v4.5.0부터 `/oauth` 탭에서 OAuth를 실행 중에 끌 수 있고 그 선택이 재시작 뒤에도 유지되므로, 한 번의 클릭으로 고정 토큰 클라이언트까지 원격 MCP 접속이 모두 끊겼습니다. 이제 공개 호스트는 모든 모드에서 허용됩니다. OAuth가 꺼져 있으면 문서대로 OAuth 엔드포인트는 `404`로 답하고, 고정 `BRIDGE_MCP_TOKEN`은 계속 동작합니다.

## [4.5.0] - 2026-12-12

> `v4.5.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.5.0.ko.md](docs/releases/v4.5.0.ko.md)([English](docs/releases/v4.5.0.md))에서 확인할 수 있습니다.

### 업그레이드 및 호환성 안내
- `/oauth` 탭에서 바꾼 `BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED`와 세 OAuth 주소는 관리형 오버라이드 파일에 기록되며, 이 파일이 `opermand.env`의 값보다 우선합니다. 어떤 경우에도 OAuth를 꺼 두려면 `opermand.env`에 `BRIDGE_OAUTH_FORCE_OFF=true`를 설정하세요.
- 루프백이 아닌 `https` 호스트로 리다이렉트하는 기존 DCR 클라이언트는 그 호스트를 `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`(설정 · ENV 또는 `/oauth` 정책 양식)에 추가할 때까지 새 인가를 받지 못합니다. 이미 발급된 토큰은 그대로 동작합니다.

### 보안 강화
- **동적 클라이언트 등록 보안 강화**: DCR 클라이언트는 새 런타임 키 `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`에 정확한 `https` 호스트가 등록된 경우에만 그 호스트로 리다이렉트할 수 있고 그 밖에는 루프백 주소만 허용합니다(등록·인가·승인 때 모두 검사). DCR `client_name`은 64자 이하로 제한하고 제어·서식·양방향 문자를 거부하며, 승인 결정은 화면에 보인 `consentId`에 묶여 다르면 `409 OAUTH_CONSENT_CHANGED`로 거절하고 아무것도 소비하지 않습니다. 대기 중 승인 요청은 프로세스 잠금 아래 클라이언트마다 16개로 제한하고 DCR 클라이언트 상한도 원자적으로 확인하며, 한 번도 승인되지 않은 DCR 클라이언트는 등록 24시간 뒤 폐기합니다. 승인 카드는 DCR 이름을 확인되지 않은 자칭 이름으로 표시하고 리다이렉트 호스트를 크게 보여 주며 승인 버튼에 그 호스트를 적습니다.

### 신규 기능
- **관리자 콘솔에서 OAuth 켜기·일시 중지·끄기와 주소 관리 (`V21`)**: `/oauth` 탭에 OAuth 켜기·끄기 카드를 추가했습니다. 재시작 없이 켜짐·일시 중지·꺼짐을 바꾸고, OAuth가 꺼져 있을 때 세 주소를 편집하며, 대기 중인 동의와 DCR 클라이언트 사용량을 보여 주고, 대기 중인 동의 비우기·안 쓰는 클라이언트 정리·모두 끊기(사유 필수)를 제공합니다. 모든 작업은 재인증이 필요하고 감사 이벤트(`oauth-state-changed`, `oauth-pending-consents-cleared`, `oauth-unused-dcr-cleaned`, `oauth-all-grants-revoked`)를 남기며, 카드는 OAuth가 꺼져 있어도 동작합니다. 새 키: 콘솔이 기록하는 `BRIDGE_OAUTH_PAUSED`, 터미널 전용 `BRIDGE_OAUTH_FORCE_OFF`.

### 변경사항
- 동의가 거절되었거나 비워졌지만 인가 코드를 한 번도 받지 않은 DCR 클라이언트도 24시간 정리 대상(안 쓰는 클라이언트)으로 셉니다.
- **의존성 검증**: 빌드가 받는 모든 의존성의 PGP 서명 옆에 sha256 체크섬을 고정해, 서명 파일을 받지 못해도 빌드 검증이 이어집니다.

## [4.4.0] - 2026-12-11

> `v4.4.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.4.0.ko.md](docs/releases/v4.4.0.ko.md)([English](docs/releases/v4.4.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **명령 문법 허용목록·비링크 파일시스템 검증 및 메모리 키 소거**: POSIX 유틸리티 및 Windows PowerShell cmdlet의 읽기 전용 허용목록을 강제하고 URI·경로 정규화 및 민감 경로 경계를 확대했으며, 비공개 키 디렉터리·비밀 저장소·전송 아티팩트·백업 복원 스트림·서비스 설치 스크립트·`opermand-client` 락/WAL 경로 전반에서 로컬 전용 비링크(심볼릭 링크·Windows NTFS 정션 차단) 검증과 메모리 내 암호화 키·자격증명 즉시 소거를 적용했습니다.
- **OAuth 2.1 토큰 바인딩·전송 계층 상한 및 공급망 서명 검증**: 대상 리소스(`aud`) 바인딩 Ed25519 `at+jwt` 검증, 회전 리프레시 토큰 재사용 탐지 시 패밀리 전체 폐기, 브라우저 바인딩 `__Host-portal-oauth-handoff` 동의 쿠키, MCP HTTP 요청 본문 상한 및 무-DNS IP 리터럴 파싱, X11 sticky-bit 사전 검증과 비다운그레이드 RFB 인증, Gradle PGP 의존성 서명 검증 및 FreeRDP `3.32.2`·컨테이너 다이제스트 고정을 적용했습니다.

### 신규 기능
- **원격 MCP용 내장 OAuth 2.1 서버 및 `/oauth` 관리자 콘솔 (`V20`)**: 정적 `BRIDGE_MCP_TOKEN` 호환성을 유지한 채 선택형 OAuth 2.1 엔드포인트(`/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server`, `/.well-known/jwks.json`, `/oauth/authorize`, `/oauth/token`, `/oauth/revoke`, 선택형 `/oauth/register`), 이식형 `V20__oauth_server.sql` 영속 스키마, 단계적 재인증 연동 소유자 동의 핸드오프, 기밀·공개 클라이언트 등록, 활성 연결 해지, Ed25519 서명 키 회전·은퇴, 7개 운영 정책 키의 실시간 관리를 추가했습니다.
- **원격 데스크톱 상태 API·캔버스 키보드 입력 및 활성 세션 잠금**: `GET /api/desktop/status`, 포커스 해제 제어를 포함한 캔버스 직접 키보드·단축키 입력 전달, 활성 데스크톱 세션 중 대상·언어 전환 잠금을 추가했습니다.

### 변경사항
- **데스크톱 코디네이터 분리·공통 열거형 및 Node 24 빌드 통합**: 원격 데스크톱 세션 조정기와 프레임 단위 RFB 리더를 분리하고 강타입 도메인·웹 열거형을 추출했으며, Node 24 관리자 UI JS 단위 테스트(`jsTest`)와 LCOV 리포트를 Gradle `check`에 통합하고 Java 25·OAuth 2.1 기준에 맞춰 영문·한글 문서를 갱신했습니다.

### 버그 수정
- **데스크톱 종료·만료 집계 분리, 스트리밍 복원 및 교차 플랫폼 락 정리**: 데스크톱 세션의 명시적 종료와 임대 만료 집계를 분리하고 테어링 없는 프레임 스냅샷과 화면 이탈 시 세션 정리를 보장했으며, 롤백 시 DB 백업 스트리밍 복원, Windows NTFS·POSIX 환경에서의 감시 락 채널·데몬 IPC 자원 해제, OAuth 정리 쿼리의 정적 SQL 행 상한 적용을 수정했습니다.

## [4.3.4] - 2026-12-07

> `v4.3.4` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.3.4.ko.md](docs/releases/v4.3.4.ko.md)([English](docs/releases/v4.3.4.md))에서 확인할 수 있습니다.

### 변경사항
- **모바일 카드 인라인 피드백·터치 타깃 및 브라우저 수명주기 동기화**: 대기 카드의 승인·거부 버튼 바로 위에 단계적 재인증(토큰·OIDC `?stepUp=1`), 세션 만료 재로그인, 페이지 새로고침 안내를 인라인으로 배치해 자동 스크롤과 토스트 알림을 제공하고(`/sessions`, `/devices`, `/reconciliation` 가시성 포함), 모바일 승인·거부 버튼을 `44px` 이상(`touch-action: manipulation`)으로 확대했으며, `pageshow`(bfcache) 및 백그라운드 복귀(`visibilitychange`) 세션·CSRF 동기화를 추가했습니다.

### 버그 수정
- **영속 세션 회전 경합 제거 및 iOS WebKit 일관 분류**: 정적 자산, `/api/source-offer`, 다운로드 capability, 로그인/OIDC 엔드포인트에서 영속 쿠키 회전을 제외해 모바일 로드 중 회전 경합과 OIDC 콜백 사전 인증 세션 유실을 방지하고, iOS `AppleWebKit/` standalone/WebView 클라이언트를 `Safari / iOS`로 일관 분류했습니다.
- **유한 1회 CSRF 복구·프록시 HTML 가로채기 감지 및 상호 잠금**: 변경 요청의 `403 CSRF_REJECTED` 시 `GET /api/session` 재조회 후 최대 1회 자동 재시도(만료 세션은 `401 UNAUTHENTICATED`로 정규화 및 상단 배지 동기화)하고, `/api/*`의 `200 text/html` 프록시 로그인 가로채기를 감지했으며, 승인·거부 형제 버튼 상호 잠금, 인라인 토큰 재인증 후 CSRF 갱신, 프롬프트 표시 중 10초 자동 새로고침 일시 정지를 적용했습니다.

## [4.3.3] - 2026-12-07

> `v4.3.3` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.3.3.ko.md](docs/releases/v4.3.3.ko.md)([English](docs/releases/v4.3.3.md))에서 확인할 수 있습니다.

### 보안 강화
- **다중 오리진 MCP 라우트 핀 격리 및 락 조회 파일시스템 검증 (`opermand-client`)**: 도구명 매칭보다 구조화된 서버 식별자를 우선 평가해 `servers` 핀 경계를 fail-closed로 강제하고, 로컬 데몬 락 해제 확인 및 대기자 락 획득 전 조상 디렉터리 포함 심볼릭 링크·Windows NTFS 정션 체인을 검증하도록 강화했습니다.
- **Windows 명령줄 문법 및 내장 데이터베이스 경로 보호 강화**: Windows 명령줄 분석에서 출력 파일 지정 접두사 변형, 이식 POSIX 텍스트·검색 유틸리티의 쓰기·실행 옵션 및 상태 변경·업로드 PowerShell 웹 요청 파라미터를 차단하고, 내장 H2 데이터베이스 및 트레이스 파일을 민감 경로로 분류했습니다.

### 신규 기능
- **전용 `/updates` 관리자 메뉴 및 기본 파비콘**: 릴리즈 상태·수동 확인·릴리즈 노트·2단계 원클릭 자가 업데이트 기능을 사이드바 전용 `/updates` 화면으로 분리하고, `script-src 'self'` CSP를 유지한 채 기본 SVG/ICO 파비콘(`/assets/favicon.svg`, `/favicon.ico`)을 제공합니다.

### 변경사항
- **관리자 UI 중복 옵션 단일 진실 원천(SSOT) 정리**: 전역 용량 기본값은 `/bridge?tab=capacity`, 서버별 재정의는 `/servers?tab=capacity`(대상 편집 시 기존 재정의 값 보존), 실시간 관리자 세션 수명은 `/sessions`, 화면 테마는 `/preferences` 단일 선택기로 일원화하고 상단바를 클릭형 버전 배지로 간소화했으며 기존 프로파일 모드의 비적용 직접 연결 필드를 숨겼습니다.

### 버그 수정
- **데몬 초기화 자원 정리·시퀀스 역전 즉시 반환·커널 대기자 락 (`opermand-client`)**: 데몬 기동 예외 시 획득한 락·채널·IPC 서버·저장소 핸들을 누수 없이 해제하고, 대기자 시퀀스 역전 시 타임아웃 슬라이스 블로킹 없이 즉시 반환하도록 개선했으며, 구식 대기자 PID 파일을 OS 커널 파일 락으로 교체했습니다.

## [4.3.2] - 2026-12-06

> `v4.3.2` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.3.2.ko.md](docs/releases/v4.3.2.ko.md)([English](docs/releases/v4.3.2.md))에서 확인할 수 있습니다.

### 보안 강화
- **명령 정책·비밀 저장소·환경설정 보안 강화**: 다중 인자 명령의 자동 읽기 전용 분류를 축소하고, 자격증명·상태 디렉터리 fail-closed 탐지 및 무제한 붙여쓰기 단축옵션 검사와 POSIX·Windows 명령 문법 쓰기 차단을 확장했으며, 런타임 환경변수 오버라이드 플레이스홀더 구문을 거부하고 비밀 저장소와 클라이언트 경로 해석 전반에 조상 포함 심볼릭 링크·Windows NTFS 정션 차단을 적용했습니다.
- **유한 타임아웃 데몬 IPC 및 엄격한 라우트 격리 (`opermand-client`)**: 로컬 데몬 IPC 소켓에 논블로킹 I/O 타임아웃을 적용하고, 정규화 충돌 라우트 fail-closed 거부·호스트 서버 메타데이터 우선·단일 고정 라우트 기본 폴백 차단을 적용했습니다.

### 버그 수정
- **감시 동시성 원자화 및 대규모 감시열 공정 폴링**: 주체별 감시 슬롯 회계를 원자화하고, 상주 데몬 라우트 폴링을 회전 다중 청크 방식으로 개선해 64건 초과 감시열의 기아를 해소했습니다.
- **데몬 수명주기·사이드카 백오프·호스트 깨우기 안정화 (`opermand-client`)**: 저장소 종료 시 long-poll 대기 스레드 기상과 `daemon --stop` IPC/잠금/프로세스 종료 확인을 추가하고, Antigravity 사이드카 오류·즉시 빈 응답 백오프, 구식 PID 게이트 제거·필수 인증 키 선택 보존, 라우트별 폴링 예외 격리, Codex 깨우기 재시도·만료 리스 회수, Claude Code 단조 시계 대기 및 시퀀스 역전 커서 복구를 반영했습니다.

## [4.3.1] - 2026-12-06

> `v4.3.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.3.1.ko.md](docs/releases/v4.3.1.ko.md)([English](docs/releases/v4.3.1.md))에서 확인할 수 있습니다.

### 보안 강화
- **상주 데몬 라우트별 자격 격리**: 감시 라우트에 명시적 `tokenFile` 또는 `tokenEnv`가 선언된 경우 상주 완료 데몬이 전역 토큰 환경변수로 폴백하지 않도록 차단했습니다.

### 신규 기능
- **무창 데몬 수명주기 제어 및 깨우기 진단 기록 (`opermand-client`)**: 인증된 로컬 IPC 종료 명령 `opermand-client daemon --stop`, `--watch-config` 구성 시 `SessionStart` 무창 백그라운드 데몬 자동 기동(Windows `javaw.exe`), 상주 데몬 깨우기 경로의 `watchers/last-wake.json` 원자적 상태 기록을 추가했습니다.

### 변경사항
- **조건변수 기반 Antigravity 사이드카 릴레이 및 매니페스트 정렬**: Antigravity 사이드카 릴레이를 1초 폴링에서 조건변수 신호 기반 long-poll `claim_wake`로 전환하고 기동 시 클래스 선로딩·오류 시 즉시 리스 반납·일시 발송 실패 제한 재시도를 적용했으며, `hooks/antigravity-sidecar.json`을 `restart_policy: "always"` 규격으로 갱신했습니다.

### 버그 수정
- **Claude Code 다중 슬라이스 `--wait`·`mcp_server` 매칭 및 Codex 라우트 정규화 매칭**: 상주 데몬 `wait_next`를 단조 시계 마감까지 30초 슬라이스로 반복 호출해 Claude Code `--wait` 훅의 60초 조기 종료를 수정하고, Claude Code `v2.1.274+` 객체형 `mcp_server.name` 추출과 Codex MCP 도구명의 하이픈/언더스코어 정규화 서버 매칭을 추가했습니다.

## [4.3.0] - 2026-12-06

> `v4.3.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.3.0.ko.md](docs/releases/v4.3.0.ko.md)([English](docs/releases/v4.3.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **명령 정책·비밀 저장소·세션 재인증 보안 강화**: 읽기 전용 명령 분류, 경로 경계 검증, 명령 이름 기반 자동 승인 완전성 검사를 강화하고, 로컬 암호화 대상 비밀 파일의 읽기 심볼릭 링크 차단·크기 상한 검증·원자적 쓰기 교체를 적용했으며, 재인증 시 영속 세션 단계적 승격 검증 후에만 세션 상태가 갱신·유지되도록 보강하고, 상주 데몬 로컬 IPC 인증과 클라이언트 서브프로세스 스트림·환경변수 위생을 강화했습니다.

### 신규 기능
- **비동기 다중 작업 일괄 감시 (`POST /api/operations/watch`)**: 장기 폴링 관찰을 논블로킹 `DeferredResult`로 전환하고, 단일 대기 슬롯에서 최대 64개 작업을 감시하는 권한 범위 제한형 일괄 감시 API(`Cache-Control: no-store`, 주체별 동시성 상한, 지연 응답 전 주체 재검증, 대상 리비전 변경 이후 종료 스냅샷 전달 포함)를 추가했습니다.
- **상주 완료 감시 데몬 및 Antigravity 사이드카 릴레이 (`opermand-client`)**: 선택형 `opermand-client daemon`(OS `FileLock`, CRC32C WAL, `fsync` 스냅샷, 인증된 로컬 IPC, `v4.2.2` 이하 서버 자동 폴백), 무자격증명 `opermand-client relay --host antigravity` 및 `hooks/antigravity-sidecar.json`, Claude Code 단조 증가 `afterSeq` 대기 커서, Codex `--resume` 정렬, `files copy`/`files move` 훅 추출을 추가했습니다.

### 변경사항
- **도구별 MCP 아키텍처 및 SHA-256 설명 게이트**: 전체 24개 MCP 도구를 도구별 전용 클래스로 분리하고 와이어 응답에서 제외되는 `descriptionSha256` 무결성 게이트, 아키텍처 강제 규칙, `:opermand-web:inspectMcpToolDescription`, 전체 24개 도구 1:1 계약 점검(`artifact-chunk`, `ui-read-command-output` 기본 `maxBytes`) 및 영·한 클라이언트 문서 동기화를 완료했습니다.

### 버그 수정
- **환경설정 파일 작은따옴표 복원 및 삭제된 오버라이드 격리**: 환경설정 파일 파싱 시 POSIX 작은따옴표 이스케이프를 무손실로 복원하고, 관리형 오버라이드 모드에서 삭제된 키 조회 시 기동 시점 런타임 오버라이드 소스를 제외하도록 수정했습니다.

## [4.2.2] - 2026-12-04

> `v4.2.2` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.2.2.ko.md](docs/releases/v4.2.2.ko.md)([English](docs/releases/v4.2.2.md))에서 확인할 수 있습니다.

### 신규 기능
- **전 호스트 유휴 세션 완료 깨우기 (`CompletionWaker`)**: 종료 상태(`COMPLETED`, `FAILED`, `CANCELLED`, `DENIED`, `EXPIRED`, `UNKNOWN`) 공지를 수신함에 커밋한 뒤 Codex(`codex queue --thread`)와 Antigravity(프로젝트 일치 검증 기반 `agentapi send-message`)에 불투명 완료 마커를 전달하고, Claude Code는 `PostToolUse`에서 중복 방지된 `asyncRewake` 대기자를 재무장합니다.

### 변경사항
- **네이티브 호스트 훅 계약 정렬**: `hooks/antigravity.json`의 `PostToolUse`를 `matcher`/`hooks` 그룹 구조로 갱신하고, `tool_response` 없이 Antigravity camelCase `conversationId`·`toolCall.args`(`operationKey`)를 파싱하며, `mcp:<server>:<tool>` 라우팅과 호스트별 공식 출력 스키마(Antigravity `injectSteps`/`Stop`, Claude Code·Codex `hookSpecificOutput.additionalContext`/`Stop` `block`)를 적용했습니다.

### 버그 수정
- **신규 설치 분리 워처 기동 수정**: 수신함 디렉터리가 아직 없을 때도 `HookLauncher`가 분리 워처를 기동하기 전에 작업 디렉터리를 먼저 생성하도록 수정했습니다.

## [4.2.1] - 2026-12-03

> `v4.2.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.2.1.ko.md](docs/releases/v4.2.1.ko.md)([English](docs/releases/v4.2.1.md))에서 확인할 수 있습니다.

### 보안 강화
- **라우트별 자격 격리 및 경로 안전성**: `tokenFile`/`tokenEnv`가 명시된 라우트의 전역 토큰 폴백 차단, `--token-env` 변수명 검증, 감시 설정 내 리터럴 시크릿 키 거부, 설정·토큰·`cloudflared` 심볼릭 링크 차단을 적용했습니다.
- **장치 토큰 완료 관찰 경계 분리**: `/devices`에서 발급한 활성 장치 토큰이 소유자/MCP 작업의 메타데이터 전용 완료 감시(`GET /api/{id}?observe=1`, `GET /api/operations/by-key`)를 수행할 수 있도록 허용하면서 명령 원문 조회(`observe=1` 미지정 `GET /api/{id}`)와 타 장치 작업 격리는 그대로 유지했습니다.

### 신규 기능
- **다중 오리진 `completion-watch.json` 라우팅 및 Cloudflare Access 지원 (`opermand-client`)**: `--watch-config` / `OPERMAND_WATCH_CONFIG`, `--route`, `--token-env`, 커스텀 MCP 별칭 매칭과 완료 감시·파일 업로드용 `--cloudflared` / `OPERMAND_CLOUDFLARED` / `CF_ACCESS_CLIENT_ID`+`CF_ACCESS_CLIENT_SECRET` Access 헤더 지원(HTTP 302 자동 재조회 포함)을 추가했습니다.
- **상용 라이선스 및 기여 정책 문서화**: `CONTRIBUTING.md`/`CONTRIBUTING.ko.md`(외부 PR 미수령·단독 저작권)와 `ADDITIONAL-TERMS`·`README`의 상용 라이선스 고지를 추가했습니다.

### 버그 수정
- **관찰 응답 파싱 및 훅 회복성 개선**: `HttpOperationObserver`에서 생략 가능한 불리언 필드(`waitTimedOut`, `retryable`)를 안전하게 처리하고, `PostToolUse` 훅에서 손상된 `completion-watch.json`이 호스트 훅 전체를 실패시키지 않도록 개선했습니다.

## [4.2.0] - 2026-12-03

> `v4.2.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.2.0.ko.md](docs/releases/v4.2.0.ko.md)([English](docs/releases/v4.2.0.md))에서 확인할 수 있습니다.

### 신규 기능
- **클라이언트 서버 완료 감시 및 자동 알림 (`opermand-client`)**: `HttpOperationObserver` · `OperationWatcher`로 `GET /api/{id}?observe=1` 및 `/api/operations/by-key`를 최종 상태까지 long-poll하고, Claude Code · Codex · Antigravity `PostToolUse` 훅에서 토큰 인자 비노출·중복 방지 백그라운드 감시기를 자동 기동하며, 훅 알림에 `summary` 안내를 추가하고 `CompletionInbox`에 스레드·프로세스 파일 잠금을 적용했습니다.

### 변경사항
- **MCP 도구 계약 및 핸들러 정렬**: 전체 24개 MCP 도구를 전수 점검해 `submit.json` `required`에 `expectedTargetRevision` 추가, `observe`(`waitMs`/`cursor`/`maxBytes`)·`artifact-read`(`offsetBytes`)·`show-file-transfer`(`direction`) 핸들러 검증 일치, `files.json` `overwrite`/`elevate` 기본값 명시, 구버전 `portal-files` 명칭의 `opermand-client` 교체 및 스키마·`WireFormat` 정규식 `$` 통일을 반영했습니다.

## [4.1.0] - 2026-12-03

> `v4.1.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.1.0.ko.md](docs/releases/v4.1.0.ko.md)([English](docs/releases/v4.1.0.md))에서 확인할 수 있습니다.

### 신규 기능
- **관리형 런타임 환경설정 오버라이드**: `/etc/opermand/opermand.env`의 `root` 전용 권한을 유지한 채 `<BRIDGE_DATA_DIR>/opermand-overrides.env` 기반으로 `/api/environment*` 편집기를 기본 활성화하고(`RuntimeEnvOverrideLoader` · `EnvironmentEditorCondition`), 편집 가능 키만 엄격히 필터링해 로드·실효 값 표시·백업·롤백·재시작을 통합했습니다.
- **`/bridge` 필(pill) 탭 환경설정 UI/UX 개편**: 5개 카테고리 필 탭, 키보드 로빙 `tabindex`, 전체 탭 통합 검색, `<select>` 컨트롤, 기본값 안내, 시간/바이트 실시간 환산 미리보기, 탭별 변경 배지, 하단 고정 저장·재시작 바, 인라인 Step-Up 프롬프트를 추가했습니다.

### 변경사항
- **`/servers` 전역 동시성·용량 읽기 전용화**: `/servers` → 동시성·용량 탭의 전역 값을 읽기 전용 요약 카드(`/bridge` 이동 링크 포함)로 전환해 전역 설정 중복 편집을 제거하고 대상별 재정의에 집중하도록 정리했습니다.

## [4.0.1] - 2026-12-03

> `v4.0.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.0.1.ko.md](docs/releases/v4.0.1.ko.md)([English](docs/releases/v4.0.1.md))에서 확인할 수 있습니다.

### 버그 수정
- **감독 재시작 비-데몬 종료 처리**: 자가 업데이트·환경설정 재시작 시 컨텍스트 정리와 `System.exit`를 독립된 멱등 비-데몬 스레드(`JvmShutdownHandler`)에서 실행해 웹·DB 스레드 종료로 JVM 종료 코드가 `75` 대신 `0`으로 떨어지지 않도록 수정했습니다.

## [4.0.0] - 2026-12-03

> `v4.0.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v4.0.0.ko.md](docs/releases/v4.0.0.ko.md)([English](docs/releases/v4.0.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **Write-Only 암호화 대상 자격증명 보관소 및 단계적 재인증**: UI에서 입력한 SSH 개인키·비밀번호·패스프레이즈를 `<dataDir>/target-secrets/`에 AES-256-GCM으로 암호화 저장(DB 칼럼·API 응답 비노출)하고, 모든 `/api/targets/manage/**` 변경·SSH 연결 테스트에 `OWNER` + 단계적 재인증을 강제하며 자기 참조 및 순환 점프 호스트 체인을 차단했습니다.

### 신규 기능
- **동적 대상 서버 관리 및 실시간 Hot-Reload**: `V18__managed_targets.sql` DB 영속화, 재시작 없는 `LiveTargetRegistry` 원자적 교체, 하이브리드 자격증명 해석(`CompositeSshCredentialSource`), SSH 핸드셰이크 연결 테스트(`MinaSshConnectionTester`), 대상 세션 풀 즉시 제거 및 `/servers` 관리 UI를 추가했습니다.

### 제거됨
- **에이전트 CLI 기능 (호환성 변경)**: `/api/agent-cli*` 엔드포인트, `AGENT_CLI_*` 작업 유형, 관리자 콘솔 에이전트 CLI 탭 및 `agent_cli_request` 테이블(`V17__remove_agent_cli.sql`)을 제거했습니다.

## [3.5.0] - 2026-12-03

> `v3.5.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.5.0.ko.md](docs/releases/v3.5.0.ko.md)([English](docs/releases/v3.5.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **원자적 세션 회전 및 단계적 재인증 바인딩**: 세션 토큰 회전·활동 갱신·재인증 갱신 시 미폐기·미만료 패밀리를 원자적으로 검증하고, OIDC 단계적 재인증을 인가 `state`에 바인딩했으며, 원격 데스크톱 `open`·`input`·`authenticate` 액션에 단계적 재인증 검증을 강제했습니다.
- **명령·동기화 검사 경계 강화**: 미인용 와일드카드 토큰을 fail-closed 차단하고, 읽기 전용 비교·검색 도구의 재귀 디렉터리 옵션·약어를 제한했으며, 동기화 도구 검사를 명시적 안전 플래그 허용 목록 방식으로 강화했습니다.

### 신규 기능
- **전용 `/sessions` 관리자 세션 콘솔**: 브라우저 세션 만료 정책 설정과 활성 세션 목록 관리·해제를 독립된 `/sessions` 화면으로 분리해 영·한 UI로 제공합니다.

### 개선 및 변경
- **마이그레이션 선행 설정 검증 확장 및 문서 표기 정렬**: 주요 서버 설정 빈 전체가 DB 마이그레이션 전에 검증되도록 순서를 확장하고 문서·패키징 메타데이터의 내장 스키마 마이그레이션 표기를 통일했습니다.

### 버그 수정
- **데스크톱 세션 회수 및 전송 키 동시성 수정**: 유휴 데스크톱 세션 회수 시 세션 I/O 락 내부에서 최신 만료 시각과 활성 여부를 재검증하도록 수정하고, 동시 중복 전송 키 등록 시 역방향 맵 고아 엔트리 잔류를 방지했습니다.

## [3.4.3] - 2026-12-03

> `v3.4.3` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.4.3.ko.md](docs/releases/v3.4.3.ko.md)([English](docs/releases/v3.4.3.md))에서 확인할 수 있습니다.

### 수정됨
- **기존 `profiles.toml` 업그레이드 호환성 복원**: `[defaults]` 및 레거시 프로필 키(`group`, `role`, `announceAgent`, `timeout`, `maxChars`, `maxOutputBytes`, `approvalPolicy`, `session*`, `commandQuotaPerDay`, `transfer*`)를 폐기 경고와 함께 정상 수용하되 미등록 키와 타입 불일치는 계속 엄격히 거부하도록 복원했습니다.
- **DB 마이그레이션 전 설정 선검증 순서 보장**: `ExpandOnStart` 스키마 마이그레이션 실행 전 대상·프로필 설정을 먼저 검증하도록 초기화 순서를 강제해 설정 오류 시 DB 선적용으로 인한 롤백 충돌을 차단했습니다.

## [3.4.2] - 2026-12-02

> `v3.4.2` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.4.2.ko.md](docs/releases/v3.4.2.ko.md)([English](docs/releases/v3.4.2.md))에서 확인할 수 있습니다.

### 보안 강화
- **실시간 세션 검증 및 단계적 재인증 강화**: 주체 재검증 시 저장소에서 활성 세션 패밀리를 직접 재확인하고, OIDC `iat` 폴백을 서버 발급 단계적 재인증 흐름으로 제한했으며, 환경설정·기기 토큰·명령 정책 API 단계적 재인증 및 토큰 로그인 쿼리 문자열 선제 거부를 적용했습니다.
- **명령·경로·패키징 하드닝**: 민감 설정·프로세스·상대/와일드카드 경로 검사, 재귀 검색 및 동기화 옵션 분류, Windows 드라이브 루트 거부, Linux/Debian 설치 스크립트 심볼릭 링크 방어를 강화했습니다.

### 개선 및 변경
- **SQL 집계, 상한 캐시 및 문서 동등성**: 대상별 자동화 지표 집계를 SQL 상태별 그룹 집계로 전환하고, 로그인 제한·전송 추적 맵에 LRU/TTL 상한과 만료 데스크톱 세션 주기적 회수를 추가했으며 `docs/` 영·한 1:1 대칭을 완비했습니다.

### 수정됨
- **만료 사유 저장, 자가 업데이트 롤백 및 문서 정렬**: 내장 스키마 `V16`으로 `EXPIRED` 세션 폐기 사유 저장을 지원하고, 자가 업데이트 재시작 거절·예외 시 자동 롤백 및 백업 정리·`RestartPreventExitStatus=78`을 반영했으며 README `/health` 예시와 스키마 표기를 정정했습니다.

## [3.4.1] - 2026-12-02

> `v3.4.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.4.1.ko.md](docs/releases/v3.4.1.ko.md)([English](docs/releases/v3.4.1.md))에서 확인할 수 있습니다.

### 수정됨
- **`auth_time` 미제공 OIDC 공급자의 로그인 및 단계적 재인증(`?stepUp=1`) 수정**: Google OIDC 등 `prompt=login&max_age=0` 요청에서도 ID 토큰에 `auth_time` 클레임을 포함하지 않는 공급자를 위해, `auth_time`이 생략된 경우에만 ID 토큰 `iat`를 인증 시각으로 폴백 사용하고, 명시적 `auth_time`이 존재하는 경우에는 항상 이를 최우선으로 검증하며, 미래 시각 편차는 서버 시각으로 클램프하도록 수정했습니다. 이로써 정상 재인증 시 발생하던 `403 OWNER_REAUTH_REQUIRED` 오류를 해결했습니다.

## [3.4.0] - 2026-12-02

> `v3.4.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.4.0.ko.md](docs/releases/v3.4.0.ko.md)([English](docs/releases/v3.4.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **토큰 탈취 내성 영구 관리자 브라우저 세션**: DB에 SHA-256 해시만 저장되는 256비트 회전 불투명 쿠키(`__Host-portal-admin`) 세션을 도입해 재시작 후에도 만료 전 세션을 안전하게 복원하며, 클라이언트 패밀리 바인딩, 토큰 재사용 감지 시 전체 패밀리 즉시 폐기, CSRF 동기화, 하향 정책 TTL(`15분–30일`) 즉시 적용, 단계적 재인증 속도 제한 및 OIDC `prompt=login`/`max_age=0` 검증을 강화했습니다.
- **역할·클라이언트·명령 검사 하드닝**: 관리자 역할별 데스크톱 세션 주체 격리를 강화하고, 클라이언트 CLI의 argv 토큰 전달 및 비루프백 평문 `http://` 업로드를 금지했으며, 완료 수신함의 Windows 재분석 지점·소유자 전용 ACL 검증, 아카이브·동기화 명령 분류, CI 컨테이너 다이제스트 고정 및 컴파일러 린트 억제 제거를 완료했습니다.

### 신규 기능
- **원클릭 자가 업데이트**: 고정 출처의 `SHA256SUMS.txt`·실행 매니페스트 검증, 활성 작업 게이트, 롤백 마커 기록 및 감독기 기반 종료 코드 `75` 재시작을 수행하는 `GET /api/version`·`POST /api/version/update`와 Bridge UI 원클릭 업데이트 확인 흐름을 추가했습니다.
- **세션 만료 정책 및 활성 기기 관리 UI**: 환경설정 화면에서 세션 유지 기간(`15분–30일`)을 지정하고 활성 세션 목록 조회·개별 기기 해제·전체 기기 로그아웃(`POST /api/session/policy`, `/api/session/revoke`, `/api/session/revoke-all`)을 수행할 수 있습니다.
- **패키징 및 클라이언트 CLI 정렬**: `opermand-client` 자동 시작 `register`/`unregister` 하위 명령을 연결하고 Linux 설치 스크립트의 Java 25 이상 검증 및 `.deb` 체크섬 포함을 정렬했습니다.

### 수정됨
- **모바일 이력 페이지 반응형 UI 및 동작 수정**: `390px`/`360px` 모바일 뷰포트에서 깨지던 `/history` 필터 바, `.responsive-table` 카드 라벨, 페이지네이션 분리, 상세 인스펙터 헤더 레이아웃을 수정하고, 청크 업로드 응답 필드·파이프 훅 표준입력 처리·거부(`/deny`) 재인증 재시도·단일 `<h1>` 접근성 구조를 바로잡았습니다.

## [3.3.0] - 2026-12-02

> `v3.3.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.3.0.ko.md](docs/releases/v3.3.0.ko.md)([English](docs/releases/v3.3.0.md))에서 확인할 수 있습니다.

### 보안 강화
- **SSH 호스트 키 기본 검증 모드 `strict` 전환**: `BRIDGE_HOST_KEY_MODE` 기본값을 `tofu`에서 `strict`로 변경하고 `insecure` 모드를 기동 시 거부하도록 강화했습니다. 사전 등록된 `known_hosts` 또는 명시적 `tofu` 설정이 필요합니다.
- **에이전트별 MCP 토큰 및 관리자 역할 토큰 분리**: 기존 `BRIDGE_MCP_TOKEN` 호환성을 유지하면서 에이전트별 식별·격리를 지원하는 `BRIDGE_MCP_AGENT_TOKENS`(`agentId=token`)와 선택적 `BRIDGE_OPERATOR_TOKEN`(`OPERATOR`)·`BRIDGE_VIEWER_TOKEN`(`VIEWER`) 역할 분리 및 민감 관리자 작업의 단계적 재인증을 추가했습니다.
- **Linux 대상 전송 경로 격리 및 설치 스크립트 강화**: Linux 대상 `allowedRoot` 경로 제한 검증을 추가하고 Windows 패키징 설치·제거 스크립트의 심볼릭 링크·재분석 지점 및 예약 장치명 방어를 강화했습니다.

### 신규 기능
- **`opermand-client.jar` 실행 패키지 및 훅 매니페스트**: `opermand-client` 실행용 Boot JAR 및 완료 수신함·3.3.0 클라이언트 훅/플러그인 매니페스트를 추가했습니다.
- **SHA 고정·최소 권한 CI/릴리즈 워크플로**: 커밋 SHA 고정과 최소 권한을 적용한 패키징 스모크 및 릴리즈 워크플로를 추가하고 Debian/RPM 패키지를 Java 25 런타임 요구사항에 맞게 정렬했습니다.

### 변경됨
- **공통 유틸리티 통합 및 배선 단순화**: 스트리밍 SHA-256 계산을 `opermand-domain`으로 통합하고, 원격 SSH Python 소스 수신기에 Jackson `JsonMapper`를 적용했으며, 이벤트·프로필·어셈블리 배선 단순화, ArchUnit 예외 삼킴 차단, 주석 정리 시 기존 expand 마이그레이션 체크섬 호환 처리를 반영했습니다.

## [3.2.2] - 2026-12-02

> `v3.2.2` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.2.2.ko.md](docs/releases/v3.2.2.ko.md)([English](docs/releases/v3.2.2.md))에서 확인할 수 있습니다.

### 수정됨
- **OIDC 관리자 브라우저 세션 주체 인식 수정**: 소유자 권한과 유효한 `sub` 클레임을 가진 OIDC 로그인 세션을 작업 상세 조회, 기기 토큰 관리, 원격 데스크톱, 파일 전송·스테이징 엔드포인트 전반에서 정상 인식하도록 수정해 처리 이력에서 `상세 보기` 등을 호출할 때 `UNAUTHENTICATED` 오류가 발생하던 문제를 해결했습니다.

## [3.2.1] - 2026-12-02

> `v3.2.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.2.1.ko.md](docs/releases/v3.2.1.ko.md)([English](docs/releases/v3.2.1.md))에서 확인할 수 있습니다.

### 주요 변경 사항
- **작업 대시보드 및 결과 불명 내비게이션 단순화**: 작업(`/`) 화면의 중복된 최근 요청 목록을 제거하고 승인 대기 카드를 전체 너비로 확장했으며, 정상 상태(`결과 불명` 0건)에서는 사이드바의 결과 불명 정리 메뉴를 숨기도록 개선했습니다.
- **서버·정책 탭 전환 UI 및 기기 토큰 범위 안내 명확화**: `/servers`의 섹션 버튼을 WAI-ARIA 기반 실제 탭 인터페이스로 교체해 활성 패널만 전환 표시하고, `/devices` 상단에 기기 토큰(`pdt1.<id>.<secret>`)의 목적·허용/차단 범위·미발급 조건 안내를 추가했습니다.
- **우아한 종료(Graceful Drain) 실행 안정성 개선**: 루트 애플리케이션 컨텍스트 종료 시 신규 큐 실행 claim을 즉시 중단하고 진행 중인 SSH 작업이 안전하게 완료될 때까지 대기한 뒤 전송 풀을 정리하도록 개선했습니다.

### 변경됨
- **작업(`/`) 화면 정비**: 승인 대기 검토, 요약 지표(0건 시 결과 불명 카드 숨김) 및 처리 이력 바로가기 링크 중심으로 재구성했습니다.
- **서버 및 정책(`/servers`) 실제 탭 UI**: 키보드 방향키(`ArrowLeft`/`ArrowRight`/`Home`/`End`) 및 `tabindex` 이동을 지원하는 5종 탭 전환 UI로 개편했습니다.
- **결과 불명 정리 메뉴 조건부 표시**: 확인되지 않은 작업이 0건인 정상 운영 중에는 사이드바에서 메뉴를 숨기고, 실제 미확인 작업이 발생한 경우에만 배지·배너와 함께 표시합니다.
- **기기 토큰(`/devices`) 용도 안내 박스**: 로컬 클라이언트·훅 인증 목적과 관리자 API 차단 범위, 웹 승인만 사용 시 발급 불필요 여부를 명시했습니다.

### 수정됨
- **종료 중 조기 전송 풀 해제 방지**: 루트 컨텍스트 종료 시 실행 중인 작업이 최대 15초 동안 정상 정리될 때까지 대기해 정상 재시작 과정에서 작업이 결과 불명으로 남는 현상을 방지했습니다.

## [3.2.0] - 2026-12-01

> `v3.2.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.2.0.ko.md](docs/releases/v3.2.0.ko.md)([English](docs/releases/v3.2.0.md))에서 확인할 수 있습니다.

### 주요 변경 사항
- **관리자 콘솔 UI/UX 전면 개편**: 모든 화면에 일관된 페이지 헤더, 비색상 보조 지표 점(indicator)을 포함한 상태 배지, `Escape` 닫기·초점 복귀를 지원하는 상세 패널, 승인 대기·결과 불명 사이드바 실시간 배지를 도입해 정보 계층과 조작 흐름을 정비했습니다.
- **접근성 · 테마 정확도 · 모바일 내비게이션 개선**: 다크 OS 환경에서 명시적 라이트 테마가 어둡게 유지되던 문제와 다크 모드 주 버튼 WCAG AA 명암 대비(4.5:1 이상)를 수정하고, 동작 줄이기(`prefers-reduced-motion`), 전체 포커스 링, 한국어 IME 조합 중 Enter 방어 및 모바일 가로 탭 내비게이션을 적용했습니다.
- **비동기 경합 차단 및 운영 편의성 강화**: 빠른 화면 전환·필터 변경·상세 보기 시 늦은 응답이 현재 화면을 덮어쓰지 않도록 차단하고, 자동 새로고침 중 대상 드롭다운을 보존하며, 이력 이전/다음 페이지 이동·명령어 미리보기 열 및 서버 패널 부분 장애 격리를 추가했습니다.

### 추가됨
- **공통 UI 프리미티브 및 실시간 피드백**: `mountInspectorPanel`, 토스트 알림(`#toast-region`), 경로 전환 라이브 안내(`#route-announcer`), 일회성 기기 토큰 복사 버튼, 로그인 토큰 표시/숨기기 토글, 화면 설정 테마 선택 카드를 추가했습니다.
- **처리 이력 명령어 미리보기 및 페이지네이션**: `명령어 / 경로` 미리보기 열, 커서 스택 기반 이전/다음 페이지 이동, 전체 필터 라벨링 및 날짜 범위 역전 검증을 추가했습니다.
- **Playwright 접근성·시각 회귀 테스트 확장**: 다크 모드 주 버튼 대비 검증, 다크 OS 내 라이트 테마 오버라이드 검증, 상세 패널 `Escape` 닫기 및 데스크톱/모바일 뷰포트 넘침 검증을 추가했습니다.

### 변경됨
- **서버 · 명령 정책 · 원격 데스크톱 배치 개선**: `/servers` 상단 섹션 점프 바 추가, 원격 데스크톱 및 Agent CLI 전체 폭 배치, 정책 저장 직후 리비전 갱신, 1단계 미리보기·동의 확인 전 저장 버튼 비활성화, 대상 규칙 삭제 2단계 확인, 이력 가져오기 시 누락 대상 규칙 자동 생성을 반영했습니다.
- **브리지 환경설정 및 용어 통일**: 편집 가능 키와 읽기 전용 키를 분리하고 변경 건수 배지 및 재시작 폴링 타임아웃 재시도 버튼을 추가했으며, `never_ran` 정리 상태(`미실행`)와 한/영 UI 용어를 일관되게 정비했습니다.

### 수정됨
- **테마·대비·상세 패널 비동기 race 수정**: 다크 OS 미디어 쿼리의 라이트 오버라이드 누락을 수정하고, `views.js` 내 중복 DOM 유틸을 제거했으며, 원격 데스크톱 입력 실패 시 연쇄 `observe`가 오류 배너를 덮어쓰던 문제와 닫힌 상세 패널이 지연 응답으로 다시 열리던 경합을 수정했습니다.

## [3.1.0] - 2026-12-01

> `v3.1.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.1.0.ko.md](docs/releases/v3.1.0.ko.md)([English](docs/releases/v3.1.0.md))에서 확인할 수 있습니다.

### 주요 변경 사항
- **무의존 OS 키체인 지원**: Windows 자격 증명 관리자(Java 25 FFM) 및 Linux Secret Service(`secret-tool`)에서 `keychain://` 비밀 참조를 외부 라이브러리 없이 직접 조회합니다.
- **관리자 콘솔 워크플로 완성 및 이중언어 MCP 카드**: 실시간 작업 콘솔 폴링, 대상별 시각 명령 정책 편집기, POSIX/PowerShell 명령줄 일괄 가져오기, 이력 날짜·대상 필터 및 상세 드로어, `TEXT`/`JSON` 출력 형식 전환과 한/영 대화형 MCP Apps 카드를 제공합니다.
- **데스크톱 MCP 도구 실시간 연동 및 OS 패키징**: MCP 데스크톱 제어 도구와 관리형 Xvnc 엔드포인트 해석을 데스크톱 세션 조정기에 연결하고, Debian(`.deb`), RPM(`.spec`), Windows 서비스(`procrun`) 패키징 스크립트를 추가했습니다.
- **보안 및 경계 검증 강화**: 대화형 UI 도구의 소유자 역할(`ROLE_OWNER`) 분리, POSIX/Windows 명령 문법 및 읽기 전용 민감 경로 검사 강화, 소유자별 데스크톱 lease 격리, Admin·MCP·OIDC 속도 제한의 프록시 헤더 신뢰 opt-in 기본값 적용, X11 사전점검 진단 경로 비노출, Gradle SHA-256 의존성 무결성 검증을 적용했습니다.

### 보안
- **대화형 UI 채널 및 소유자 격리**: 대화형 승인 UI 도구와 다운로드 티켓 발급에 인증된 소유자 역할을 요구하고, 승인·전송 작업 전반에서 소유 주체 일치 및 전송 매개변수의 정확한 정수 범위를 검증합니다.
- **명령 문법 및 민감 경로 분류 강화**: POSIX·Windows 명령 문법의 권한 래퍼 및 옵션 결합 검사를 확대하고, 환경변수 출력 명령을 읽기 전용 자동 승인 목록에서 제외하며, 따옴표·경로 정규화를 반영한 민감 경로 검사를 적용했습니다.
- **소유자별 데스크톱 lease 강제**: 영속 데스크톱 lease에 소유 주체를 전파하고 상태 조회·종료 전 소유자 일치를 우선 확인합니다.
- **프록시 헤더 신뢰 opt-in 및 사전점검 경로 비노출**: 명시적 opt-in(`opermand.admin.trust-proxy=true` 또는 Spring 전달 헤더 전략)이 없으면 인증 속도 제한에서 전달 헤더를 무시하고, X11 사전점검 진단 메시지에 고정 라벨을 사용해 서버 로컬 경로 노출을 차단합니다.
- **빌드 무결성 고정**: Gradle 빌드 및 런타임 의존성의 SHA-256 체크섬 검증 메타데이터를 고정했습니다.

### 추가됨
- **OS 키체인 어댑터**: `--enable-native-access=ALL-UNNAMED` 매니페스트 속성과 함께 Windows 자격 증명 관리자·Linux `secret-tool` 어댑터를 추가했습니다.
- **관리자 콘솔 편의 기능**: 모듈화된 작업 콘솔 실시간 폴링, 요청/출력/소스 상세 검사, 시각 명령 정책 편집기, 브라우저 측 명령줄 규칙 가져오기, 이력 원클릭 규칙 가져오기, 용량/데스크톱/Agent CLI 패널, ECMA-402 로케일 포맷팅을 추가했습니다.
- **실시간 MCP 데스크톱 도구 연동**: `desktop-open`, `desktop-status`, `desktop-observe`, `desktop-input`, `desktop-close`와 원격 Xvnc 엔드포인트 해석기를 공유 데스크톱 세션 조정기에 연결했습니다.
- **Linux·Windows OS 패키징**: 비루트 `opermand` 계정과 강화된 systemd 유닛을 포함한 Debian·RPM 패키지 빌더 및 로케일 독립 SID 전용 ACL을 적용하는 Windows `procrun` 서비스 설치/제거 스크립트를 추가했습니다.

### 변경됨
- **비공개 파일 저장소 통합 및 이식형 마이그레이션**: 아티팩트·출력·첨부 파일의 안전한 저장 로직을 공유 `PrivateFileVault`로 통합하고, 원본 마이그레이션 체크섬을 변경하지 않는 실행 시점 방언별 DDL 변환을 추가했습니다.
- **도메인 컴포넌트 스캔 및 동시성 테스트 보강**: 무상태 도메인 클래스에 Spring 컴포넌트 스캔을 적용하고, 저장소 동시성 테스트에서 결정론적 DB 잠금 대기 검증을 사용하도록 개선했습니다.

### 수정됨
- **MCP 카드 다국어화 및 사전점검 회복성**: 출력 조회 뷰의 `format` 매개변수 연동을 수정하고, X11 사전점검 진단 사유가 200자 길이 제한에서도 온전히 보존되도록 개선했으며, 링크·정션 파일시스템 테스트가 환경에 따라 무음 통과하지 않도록 보완했습니다.

## [3.0.1] - 2026-12-01

> `v3.0.1` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.0.1.ko.md](docs/releases/v3.0.1.ko.md)([English](docs/releases/v3.0.1.md))에서 확인할 수 있습니다.

### 주요 변경 사항
- **브라우저 언어 자동 적용 및 전환기**: 첫 방문 시 브라우저 언어에 따라 한국어(`ko`) 또는 영어(`en`)를 자동 적용하며, 상단바와 화면 설정에서 `자동` / `한국어` / `English`를 영구 선택할 수 있습니다.
- **관리 웹 UI 전체 다국어화**: 탐색 메뉴, 배너, 상태·버전 배지, 9개 관리 화면 전체, 시간·작업 상태·종류 표기 및 API `Accept-Language` 헤더를 모두 한국어·영어로 통일했습니다.

### 추가됨
- **브라우저 다국어 모듈 (`assets/i18n.js`)**: 브라우저 언어 감지, `opermand.lang` 저장, 영문·한글 동등 사전, 현지화 포맷터를 추가했습니다.
- **상단바 언어 선택기 (`#topbar-lang`)**: 로그인 전·후 모든 화면에서 즉시 전환할 수 있고 화면 설정 및 `languagechange` 이벤트와 실시간 동기화됩니다.

### 수정됨
- **모바일 넘침 및 입력 안정성 보완**: 좁은 화면에서 긴 48자리 작업 ID 카드 넘침 방지, 표 가로 스크롤 래퍼, 한글 IME 조합 중 Enter 오동작 차단 및 요청 중 버튼 중복 클릭 방지를 적용했습니다.

## [3.0.0] - 2026-12-01

> `v3.0.0` 상세 영문·한글 릴리즈 노트는 [docs/releases/v3.0.0.ko.md](docs/releases/v3.0.0.ko.md)([English](docs/releases/v3.0.0.md))에서 확인할 수 있습니다.

### 주요 변경 사항
- **Java 25 / Spring Boot 4 멀티모듈 서버**: 도메인, 저장소, SSH/SFTP, 데스크톱, 웹, 마이그레이션, 클라이언트 계층을 분리한 Java 25 기반 서버로 전면 재구축했습니다.
- **MCP 3.0 도구 계약**: 명령 실행·파일 배치·데스크톱 lease 전반에 `operationKey`를 표준화하고, 선택형 UI 도구 접두사를 `opermand_`로 정비하며 결정론적 명령 정책 평가를 적용했습니다.
- **심층 방어 보안 강화**: 비루트 컨테이너 기본값, 주체별 파일 전송·데스크톱 lease 격리, 최소 토큰 엔트로피 강제, 범위별 인증 속도 제한, 무결성 검증 기반 환경설정 편집을 도입했습니다.
- **라이선스 전환(`AGPL-3.0-or-later`)**: `3.0.0`부터 `AGPL-3.0-or-later` 라이선스를 적용하고 설정 가능한 대응 소스 제공 고지(`BRIDGE_SOURCE_URL`)를 지원합니다.

### 업그레이드 및 호환성 안내
- **런타임**: Opermand `3.0.0`은 Java 25가 필요합니다(빌드 시 `JDK 25`, 실행 시 `JRE 25` 또는 `docker/Dockerfile.java` 이미지).
- **MCP 계약 3.0**: 업그레이드 후 MCP 클라이언트에서 캐시된 도구 목록을 새로고침해야 합니다. `files`와 `desktop-open`에 `operationKey`가 필수화되었으며, 선택형 UI 도구는 기본 비활성화(`BRIDGE_UI_ENABLED=false`, 접두사 `opermand_`)입니다.
- **제거된 환경변수**: 기존 Cloudflare Access 헤더 키(`BRIDGE_ACCESS_*`), 모델 보조 평가 키(`BRIDGE_JEV_*`, `JEV_API_KEY`, `BRIDGE_COMMAND_AUTOMATION`), `BRIDGE_OIDC_OWNER_EMAILS`, `BRIDGE_OIDC_JWKS_URL`, `BRIDGE_AUDIT_PATH`, `BRIDGE_TRANSFER_ROOT`가 제거되었습니다. 대신 `BRIDGE_ADMIN_AUTH_MODE`(`token` 또는 `BRIDGE_OIDC_OWNER_SUBJECT` 기반 `oidc`)와 `BRIDGE_DATA_DIR`을 사용하세요.
- **토큰 요건**: `BRIDGE_MCP_TOKEN`과 `BRIDGE_ADMIN_TOKEN`은 각각 최소 16자 이상이어야 하며 서로 달라야 합니다.

### 추가됨
- **멀티모듈 Java 25 아키텍처**: `opermand-domain`, `opermand-app`, `opermand-store`, `opermand-ssh`, `opermand-desktop`, `opermand-web`, `opermand-migrate`, `opermand-server`, `opermand-client` 모듈을 신설했습니다.
- **관리자 웹 포털 기능 강화**: OIDC 로그인, 장치 토큰 관리, 중단 작업 정합성 복구(reconciliation), 대응 소스 URL 푸터 표시(`BRIDGE_SOURCE_URL`)를 추가했습니다.
- **관리형 RFB 데스크톱 어댑터**: 관리형 X11 세션과 함께 순수 Java RFB 데스크톱 세션 지원을 추가했습니다.
- **레거시 이력 마이그레이션 도구**: 원본 증빙을 보존하는 결정론적 스키마 마이그레이션 및 이력 이전 유틸리티를 추가했습니다.

### 변경됨
- **결정론적 명령 정책**: 외부 모델 호출 없이 대상별 허용·금지 규칙으로 명령 승인을 일관되게 판정합니다.
- **통합 영속 저장소**: 데이터베이스, 감사 기록, 임시 전송 저장소를 `BRIDGE_DATA_DIR` 아래로 통합했습니다.
- **컨테이너 런타임 이미지**: 비루트(`10001:10001`) 및 `BRIDGE_UI_ENABLED=false` 기본값이 적용된 Java 25 멀티스테이지 컨테이너 이미지(`docker/Dockerfile.java`)를 제공합니다.

### 제거됨
- **Cloudflare Access 헤더 모드**: 내장 `token` 및 `oidc` 관리자 인증 모드로 대체했습니다.
- **모델 보조 명령 평가(Jev)**: 결정론적 명령 정책 체계로 통합하면서 제거했습니다.

### 보안
- **주체별 격리**: 임시 파일 전송 객체와 데스크톱 lease를 소유 주체 단위로 격리해 관리자 및 MCP 경계 전반에서 교차 접근을 차단합니다.
- **자격증명 및 엔드포인트 강화**: 최소 16자 이상의 서로 다른 MCP/관리자 토큰을 강제하고, 외부 Vault 엔드포인트에 `https://`와 평탄한 mount 이름만 허용합니다.
- **범위별 인증 속도 제한**: 신뢰된 루프백 프록시 해석을 바탕으로 로그인, 관리자 Bearer, MCP 인증 엔드포인트에 범위별 속도 제한을 적용했습니다.
- **안전한 로컬 파일 처리**: 환경설정 파일 편집 시 소유자 전용 권한 검증, 크기 상한, 심볼릭 링크 거부, 낙관적 HMAC revision 검증을 적용합니다.
- **엄격한 도구 입력 검증**: 프로토콜 범위 밖의 수치 매개변수를 실행 전에 엄격하게 거부합니다.

## [2.4.2] - 2026-11-09

### 수정됨
- **데스크톱 세션**: 임시 작업 공간 권한이 제한된 환경에서도 관리형 Linux 데스크톱 세션이 안정적으로 시작되도록 개선했습니다.
- **설치 및 배포**: 설치·배포 과정에서 데스크톱 런타임에 필요한 공용 임시 디렉터리 권한을 보존하도록 보완했습니다.
- **관리자 웹 UI**: 데스크톱 세션 시작 실패 시 한국어·영어 다국어 오류 메시지를 표시하도록 수정했습니다.

## [2.4.1] - 2026-11-09

### 변경됨
- **관리자 및 승인 카드 UI**: 관리자 포털과 승인 카드의 레이아웃 가독성, 반응형 구성, 승인 흐름을 개선했습니다.
- **완료 알림 전달**: 호스트별 완료 훅 동작을 활성 에이전트 세션에 맞게 다듬었습니다.

### 수정됨
- **완료 자동 감시**: 백그라운드 완료 깨우기 및 종료 상태 관측 시 발생하던 경계 사례를 수정했습니다.

## [2.4.0] - 2026-11-08

### 추가됨
- **통합 `portal-files` CLI**: 파일 전송, 환경 진단, 완료 감시 기능을 단일 클라이언트 진입점으로 통합했습니다.
- **릴리즈 버전 확인**: 관리자 포털에서 최신 릴리즈 여부를 확인하는 기능을 추가했습니다.
- **서브에이전트 훅 격리**: 서브에이전트 완료 훅 이벤트를 상위 세션과 분리했습니다.

### 변경됨
- **완료 프로토콜**: 벤더 독립적 ACK를 도입하고, 활성 턴 중 완료 대기를 일시 정지하며, 종료 상태 관측 후 중복 감시를 억제했습니다.

### 수정됨
- **클라이언트 재설치 및 유지보수 복구**: 누락된 로컬 마켓플레이스 디렉터리 복구와 유지보수 잠금 전환 처리를 개선했습니다.

## [2.3.3] - 2026-11-06

### 수정됨
- **Windows 파일 다운로드**: ACL이나 소유권을 변경하지 않고 대상 SSH 계정의 실제 읽기 권한을 적용하도록 수정했습니다.
- **이력 이전 검증**: 배치 기록 전 전체 원본의 키·ID·내용 충돌을 사전 검증하도록 수정했습니다.
- **SSH 출력 종료 처리**: 느린 출력 저장 중 명령이 종료되어도 SSH 출력 채널을 끝까지 정리하도록 보완했습니다.

### 보안
- **최소 권한 파일 읽기**: Windows 파일 다운로드가 대상 SSH 계정의 파일시스템 권한을 초과하지 않도록 강화했습니다.

## [2.3.2] - 2026-11-06

### 추가됨
- **버전별 클라이언트 설치기**: 기본 읽기 전용 계획(dry-run), TEST/PROD 실행기, Codex·Claude Code·Antigravity 네이티브 훅 등록을 자동화했습니다.
- **Claude Code 마켓플레이스 업그레이드**: 무관한 플러그인과 설정을 보존하는 공식 CLI 업그레이드 흐름을 추가했습니다.

### 수정됨
- **다국어 및 데스크톱 입력 경합**: 번역 카탈로그 상속 키 오류와 로케일 서식을 수정하고, 화면 갱신 중 초안·포커스 보존, FIFO 입력 직렬화, 로그아웃 시 원격 연결 선종료를 적용했습니다.

## [2.3.0] - 2026-11-06 (프리릴리스)

> 정식 릴리즈 `2.3.2`로 대체되었습니다.

### 추가됨
- 버전별 클라이언트 설치 자동화, 로케일 서식 개선, 데스크톱 입력 경합 보호를 도입했습니다.

## [2.2.1] - 2026-11-06

### 추가됨
- **완료 훅 및 영속 수신함**: 모델 밖 완료 감시, 로컬 SQLite 수신함, Codex·Claude Code 대상 명시적 receipt/claim ACK를 추가했습니다.

### 수정됨
- **2.x 업그레이드 연속성**: 기존 데이터와 자격증명을 보존하면서 후속 정식 2.x 버전을 정상 인식하도록 배포 검사를 수정했습니다.

## [2.0.0] - 2026-11-05

### 추가됨
- **벤더 독립 2.0 MCP 계약**: 영속 작업 ID(`targets`, `submit`, `observe`), Linux/Windows 여러 줄·장시간·동시 명령 실행, UUID 기반 직접 HTTPS 파일 전송, 관리형 Linux X11·Windows RDP 데스크톱 제어 도구를 도입했습니다.

## [1.7.5] - 2026-11-02

### 수정됨
- **MCP 출력 스키마 호환성**: `get-client-setup` 출력 스키마가 JSON Schema draft-07과 2020-12 양쪽에서 모두 유효하도록 수정했습니다.

## [1.7.4] - 2026-11-02

### 추가됨
- **능력 기반 클라이언트 안내 및 로컬 진단**: 공급자 중립 `get-client-setup` 도구와 단계별 로컬 `doctor` 진단을 추가했습니다.

[미발행]: https://github.com/jaeseongs95/Opermand/compare/v4.5.4...develop
[4.5.4]: https://github.com/jaeseongs95/Opermand/compare/v4.5.3...v4.5.4
[4.5.3]: https://github.com/jaeseongs95/Opermand/compare/v4.5.2...v4.5.3
[4.5.2]: https://github.com/jaeseongs95/Opermand/compare/v4.5.1...v4.5.2
[4.5.1]: https://github.com/jaeseongs95/Opermand/compare/v4.5.0...v4.5.1
[4.5.0]: https://github.com/jaeseongs95/Opermand/compare/v4.4.0...v4.5.0
[4.4.0]: https://github.com/jaeseongs95/Opermand/compare/v4.3.4...v4.4.0
[4.3.4]: https://github.com/jaeseongs95/Opermand/compare/v4.3.3...v4.3.4
[4.3.3]: https://github.com/jaeseongs95/Opermand/compare/v4.3.2...v4.3.3
[4.3.2]: https://github.com/jaeseongs95/Opermand/compare/v4.3.1...v4.3.2
[4.3.1]: https://github.com/jaeseongs95/Opermand/compare/v4.3.0...v4.3.1
[4.3.0]: https://github.com/jaeseongs95/Opermand/compare/v4.2.2...v4.3.0
[4.2.2]: https://github.com/jaeseongs95/Opermand/compare/v4.2.1...v4.2.2
[4.2.1]: https://github.com/jaeseongs95/Opermand/compare/v4.2.0...v4.2.1
[4.2.0]: https://github.com/jaeseongs95/Opermand/compare/v4.1.0...v4.2.0
[4.1.0]: https://github.com/jaeseongs95/Opermand/compare/v4.0.1...v4.1.0
[4.0.1]: https://github.com/jaeseongs95/Opermand/compare/v4.0.0...v4.0.1
[4.0.0]: https://github.com/jaeseongs95/Opermand/compare/v3.5.0...v4.0.0
[3.5.0]: https://github.com/jaeseongs95/Opermand/compare/v3.4.3...v3.5.0
[3.4.3]: https://github.com/jaeseongs95/Opermand/compare/v3.4.2...v3.4.3
[3.4.2]: https://github.com/jaeseongs95/Opermand/compare/v3.4.1...v3.4.2
[3.4.1]: https://github.com/jaeseongs95/Opermand/compare/v3.4.0...v3.4.1
[3.4.0]: https://github.com/jaeseongs95/Opermand/compare/v3.3.0...v3.4.0
[3.3.0]: https://github.com/jaeseongs95/Opermand/compare/v3.2.2...v3.3.0
[3.2.2]: https://github.com/jaeseongs95/Opermand/compare/v3.2.1...v3.2.2
[3.2.1]: https://github.com/jaeseongs95/Opermand/compare/v3.2.0...v3.2.1
[3.2.0]: https://github.com/jaeseongs95/Opermand/compare/v3.1.0...v3.2.0
[3.1.0]: https://github.com/jaeseongs95/Opermand/compare/v3.0.1...v3.1.0
[3.0.1]: https://github.com/jaeseongs95/Opermand/compare/v3.0.0...v3.0.1
[3.0.0]: https://github.com/jaeseongs95/Opermand/compare/v2.4.2...v3.0.0
[2.4.2]: https://github.com/jaeseongs95/Opermand/compare/v2.4.1...v2.4.2
[2.4.1]: https://github.com/jaeseongs95/Opermand/compare/v2.4.0...v2.4.1
[2.4.0]: https://github.com/jaeseongs95/Opermand/compare/v2.3.3...v2.4.0
[2.3.3]: https://github.com/jaeseongs95/Opermand/compare/v2.3.2...v2.3.3
[2.3.2]: https://github.com/jaeseongs95/Opermand/compare/v2.3.0...v2.3.2
[2.3.0]: https://github.com/jaeseongs95/Opermand/compare/v2.2.1...v2.3.0
[2.2.1]: https://github.com/jaeseongs95/Opermand/compare/v2.0.0...v2.2.1
[2.0.0]: https://github.com/jaeseongs95/Opermand/compare/v1.7.5...v2.0.0
[1.7.5]: https://github.com/jaeseongs95/Opermand/compare/v1.7.4...v1.7.5
[1.7.4]: https://github.com/jaeseongs95/Opermand/compare/v1.7.3...v1.7.4
