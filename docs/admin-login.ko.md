# 관리자 로그인

[English](admin-login.md) | **한국어** · [README](../README.ko.md)

기본 관리자 인증은 `token` 모드(`BRIDGE_ADMIN_AUTH_MODE=token`)입니다. 선택적인 `oidc` 모드(`BRIDGE_ADMIN_AUTH_MODE=oidc`)는 서명된 OIDC ID 토큰을 검증해 단일 소유자 계정(`sub`)으로 Spring Security 관리자 세션을 엽니다. Opermand는 **토큰**과 **OIDC** 두 방식만 지원하며, 구형 `access` 모드, `/api/session/start`, 승인용 패스키(passkey)는 3.0.0에서 제거되었습니다.

## 인증 모드 구성

1. **토큰 방식 (`token`, 기본값)**:
   - 관리자 로그인 화면에서 `BRIDGE_ADMIN_TOKEN`으로 로그인합니다.
   - 승인 및 설정 변경 POST 요청은 CSRF 및 정확한 `Origin` 검증을 거칩니다.
2. **OIDC 방식 (`oidc`)**:
   - 역방향 프록시(예: Caddy + OAuth2 Proxy) 또는 OIDC 클라이언트에서 `https://관리자호스트/oauth2/callback`을 등록합니다.
   - 서버 환경에 `BRIDGE_OIDC_ISSUER`, `BRIDGE_OIDC_CLIENT_ID`, 단일 소유자 식별자 `BRIDGE_OIDC_OWNER_SUBJECT`를 설정합니다(서명 키는 `BRIDGE_OIDC_ISSUER` 검색 문서에서 자동 조회합니다; [OIDC HTTPS 안내](oidc-https.ko.md) 참고).
   - 서버는 서명(`RS256`·`ES256`), issuer, client audience/`azp`, 만료 시각, 정확한 단일 소유자 계정을 직접 검증합니다. 서명 없는 헤더나 승인용 별도 패스키는 사용하지 않습니다.

## 로그아웃과 복구

- 화면 오른쪽 위의 **로그아웃**은 현재 Spring Security 관리자 브라우저 세션(`HttpOnly; Secure; SameSite=Strict`)만 서버에서 폐기하고 로컬 로그아웃 화면으로 이동합니다. 원격 MCP 토큰이나 이미 승인된 작업은 취소·재실행되지 않습니다.
- 재로그인하면 설정된 `token` 또는 `oidc` 경로로 새 관리자 세션을 시작합니다.
- 잠김 문제가 있으면 진행 중인 승인/전송을 마친 뒤 관리자 터미널에서 백업된 환경 설정으로 복원하고 서비스를 재시작하세요.
