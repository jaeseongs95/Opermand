# 거버넌스 및 검증 원칙

[English](GOVERNANCE.md) | **한국어**

이 문서는 **Opermand** 저장소의 변경 거버넌스, 책임 경계 및 검증 증빙 원칙을 정의합니다.

## 변경 및 기여 거버넌스

- **유지관리자 및 저작권 정책**: 프로젝트 방향, 릴리즈 서명 및 보안 분류는 저장소 유지관리자가 총괄하며, 기여 절차는 [CONTRIBUTING.ko.md](CONTRIBUTING.ko.md)를 따릅니다.
- **아키텍처 및 보안 경계**: 도메인·애플리케이션·데스크톱·SSH·저장소·웹·클라이언트 모듈 간 책임과 경계는 [아키텍처 안내](docs/architecture.ko.md)에 정의되며 `:opermand-arch-checks`로 자동 검증합니다.
- **Fail-Closed 기본값**: 관리자 인증(`token` / `oidc`), 에이전트별 MCP 토큰 격리, 엄격한 SSH 호스트 키 검증(`BRIDGE_HOST_KEY_MODE=strict`), 소유자 전용 파일 저장 및 명령/경로 안전 정책은 기본적으로 차단 우선(fail-closed)으로 동작합니다.

## 검증 증빙 원칙

- **정확한 빌드·시험 범위**: 모든 릴리즈 및 보안 주장은 현행 커밋 기준으로 실행된 단위 테스트, Java 아키텍처 검사, Node 24 기반 관리자 UI JS 단위 테스트, Playwright UI 통합 테스트, Linux/Windows 실서버 OpenSSH 실행 테스트, OS 패키징 스모크 및 SonarQube Quality Gate 결과를 근거로 제시합니다.
- **환경 간 과장 금지**: 모의(mock) 전송이나 합성 픽스처 통과 결과를 실 OpenSSH 실행, 외부 OIDC 공급자 로그인 또는 실제 OS 데스크톱 렌더링/입력 성공으로 확장 해석하지 않습니다. 각 기능은 실제로 관측·실행된 범위로만 보고합니다.
- **책임 있는 취약점 공개**: 보안 취약점은 공개 이슈나 공개 문서가 아닌 [SECURITY.ko.md](SECURITY.ko.md)에 정의된 비공개 경로를 통해 제보·처리합니다.
