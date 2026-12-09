# Cloudflare 없이 연결하기

[English](non-cloudflare-https.md) | **한국어** · [README](../README.ko.md)

서버의 기본 관리자 인증은 `token`입니다. Cloudflare Access·Tunnel 없이도 HTTPS 역방향 프록시를 통해 MCP와 관리자 화면을 연결할 수 있습니다. 이 경로에서도 명령과 파일은 기존 소유자 승인 정책을 따릅니다.

`opermand`를 시작하기 전에 `/etc/opermand/opermand.env`에 실제 관리자 HTTPS origin을 설정합니다([설치·업데이트 안내](install-workflow.ko.md) 참고):

```dotenv
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
```

HTTPS 종료와 인증서는 운영 환경에서 준비합니다. MCP 호스트는 loopback MCP 포트(기본 39124), 관리자 호스트는 loopback 관리자 포트(기본 39125)로 전달합니다. 역방향 프록시는 `Authorization`과 `Origin`을 보존하며 관리자 origin은 `BRIDGE_ADMIN_ORIGIN`과 정확히 일치해야 합니다. 인증서의 신뢰 체인과 호스트명을 검증하는 클라이언트를 사용합니다.

MCP 클라이언트에는 MCP 토큰을 연결 설정으로 등록하고, 관리자 화면에는 별도의 관리자 토큰 또는 OIDC 로그인을 사용합니다. 토큰은 서버의 시크릿 설정에서 관리하며 URL이나 명령행 인자로 전달하지 않습니다. `BRIDGE_ADMIN_AUTH_MODE=token`에서는 외부 로그인 헤더가 관리자 토큰을 대신하지 않습니다. SSO는 [OIDC 인증 경로](oidc-https.ko.md)를 사용하며 실제 공급자 로그인은 별도 검증이 필요합니다.

정책은 관리자 화면에서 저장합니다. 명령 등록·sudo·업로드·다운로드·모델 자동승인은 기존의 독립 설정이며 HTTPS 연결 성공만으로 활성화되지 않습니다. 다운로드 링크도 요청의 승인과 일회성 자격을 그대로 적용합니다.

로컬 검증에는 Java 보안 통합 테스트와 내장 TLS 역방향 프록시 기반 Playwright 테스트를 실행합니다:

```bash
./gradlew --no-daemon :opermand-server:test --tests "*AdminAndMcpSecurityIntegrationTest"
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

이 테스트는 루프백 MCP·관리자 포트 격리, Bearer·디바이스 토큰 분리, 위조 헤더 차단, `Origin` 및 CSRF 검증, 쿠키 속성, 그리고 내장 TLS 역방향 프록시 뒤의 브라우저 관리자 흐름을 검사합니다.

로컬·내장 검증은 공개 인증서 발급·공개 DNS·외부 역방향 프록시 제품·실제 OIDC 공급자 로그인을 완료했다는 뜻이 아니므로 대상 환경에서 별도로 검증해야 합니다.
