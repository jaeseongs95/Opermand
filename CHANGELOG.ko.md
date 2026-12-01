# 변경 이력 (Changelog)

[English](CHANGELOG.md) | **한국어**

**Opermand**(구 SSH Approval Portal)의 모든 주요 변경 사항을 이 문서에 기록합니다.

본 문서는 [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/) 및 [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html) 규격을 따릅니다.

## [미발행]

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

[미발행]: https://github.com/jaeseongs95/Opermand/compare/v3.1.0...develop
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
