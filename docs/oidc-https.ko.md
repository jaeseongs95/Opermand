# Cloudflare 없는 HTTPS와 OIDC 로그인

3.0.0의 `oidc` 관리자 인증은 Caddy의 공개 HTTPS 종료와 OAuth2 Proxy의 OIDC 로그인을 사용한다. 중계기는 전달된 ID 토큰의 서명·issuer·client ID·유효기간·단일 소유자 계정(`sub`)을 별도로 확인한다. 기본 `token` 방식도 유지한다(구형 `access` 모드와 승인용 패스키는 제거됨). 아직 실제 공개 CA 발급·공개 DNS·외부 SSO 로그인을 검증한 결과는 아니다.

로그인 공급자에 confidential OIDC client를 만들고 관리자 호스트의 `https://관리자호스트/oauth2/callback` 하나를 등록한다. ID 토큰에 `sub`, `iat`, `exp`, `email`, `email_verified=true`가 있어야 한다. client ID와 issuer는 중계기·프록시에서 정확히 일치시킨다. 프록시가 code/state/nonce/PKCE와 브라우저 세션을 처리하며 중계기는 클라이언트 비밀값이나 브라우저 쿠키를 보관하지 않는다. 공급자 로그인·동의를 실제로 확인하기 전에는 SSO 검증 완료로 기록하지 않는다.

관리자 터미널에서 기존 ENV의 다른 항목을 보존하며 다음 공개 설정을 추가한다. `JWKS_URL`은 공급자가 게시한 정확한 HTTPS 주소이며 토큰의 `jku`·`x5u`를 따라가지 않는다. 여러 audience가 있는 토큰은 이 client ID와 일치하는 `azp`도 필요하다. 지원 서명은 RS256·ES256이며 이메일이 검증되지 않았거나 owner 목록에 없으면 거부한다.

프록시·callback을 준비한 뒤에는 SSH 관리자 콘솔을 열어 둔 상태에서 `/etc/opermand/opermand.env`([설치·업데이트 안내](install-workflow.ko.md))를 백업하고 관리자 UI에서 유지보수를 예약한 뒤 아래 OIDC 환경 변수를 반영해 `opermand`를 재시작한다. 재시작 후 OIDC health와 비인증 `401` 응답을 확인한다. health 성공이 실제 공급자 로그인 성공을 보장하지는 않는다.

Google 로그인은 OAuth 클라이언트 유형을 웹 애플리케이션으로 등록하고, 승인된 리디렉션 URI에 실제 관리자 호스트의 `/oauth2/callback`을 정확히 등록한다. issuer는 `https://accounts.google.com`, JWKS는 Google discovery 문서의 `jwks_uri`를 사용한다. 공개 client ID는 Google에서 발급한 값을 사용하며 관리자 화면·프록시·중계기에 동일하게 맞춘다. client secret은 프록시 전용 비밀 파일에만 보관한다. 다른 사람의 계정도 허용하는 Google 동의 화면 설정과 별개로 이 포털은 정확한 owner 이메일 목록을 다시 검사한다. 실제 Google 계정 동의·callback·로그아웃 검증은 별도이며, 합성 Google 형식의 client ID 검사는 그 증거가 아니다.

네이티브 프록시 unit은 systemd `LoadCredential`과 `DynamicUser`를 사용한다. OIDC client secret은 공개 JSON이나 중계기 ENV에 두지 않고 root 소유 `0700` 자격 디렉터리 아래 `0600` 전용 비밀 파일로 격리한다. Caddy 인증서 상태는 별도 `StateDirectory`에 보존하고 Caddy 관리자 API·QUIC·로그는 끈다. 검증된 Caddy·OAuth2 Proxy 공식 바이너리(`root` 소유·`0755`·SHA-256 검증), 공개 80/443 경로, DNS·방화벽·callback 충돌 여부를 확인한 승인된 대상에만 전용 systemd unit을 배치한다.

설정이나 기동에 실패하면 실패한 경로를 임의로 덮어쓰지 말고 백업된 ENV와 서비스 로그를 먼저 확인한다. 합성 unit 검사는 실제 systemd·공개 HTTPS·공급자 SSO 검증을 대신하지 않는다.

JVM 서비스 ENV 로더와 systemd가 같은 값을 읽을 수 있도록 OIDC 값을 일관되게 인용한다. 단일 따옴표·이중 따옴표·역슬래시가 함께 섞여 두 형식에서 안전하게 표현할 수 없는 값은 사용하지 않는다. 이후 설정·복구가 막히지 않도록 전체 `/etc/opermand/opermand.env` 크기도 64 KiB 이하로 유지한다.

```dotenv
BRIDGE_ADMIN_AUTH_MODE=oidc
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
BRIDGE_OIDC_ISSUER=https://idp.example.com/realms/portal
BRIDGE_OIDC_JWKS_URL=https://idp.example.com/realms/portal/protocol/openid-connect/certs
BRIDGE_OIDC_CLIENT_ID=portal-client
BRIDGE_OIDC_OWNER_SUBJECT=owner-subject-id
```

Caddy 리버스 프록시에서 관리자/MCP 호스트명을 지정하고 OAuth2 Proxy 설정에서 공개 issuer, client ID, callback URL을 일치시킵니다. 프록시 비밀 파일은 프록시 서비스 계정만 읽을 수 있게 제한하고 토큰·비밀값은 채팅·인자·로그에 남기지 마세요.

인라인 `Caddyfile` 참고 예:

```caddyfile
approve.example.com {
    reverse_proxy 127.0.0.1:4180
}

mcp.example.com {
    reverse_proxy 127.0.0.1:39124
}
```

인라인 `oauth2-proxy.cfg` 참고 스니펫:

```ini
provider = "oidc"
oidc_issuer_url = "https://idp.example.com/realms/portal"
client_id = "portal-client"
redirect_url = "https://approve.example.com/oauth2/callback"
upstreams = [ "http://127.0.0.1:39125/" ]
email_domains = [ "*" ]
pass_authorization_header = true
set_authorization_header = true
skip_provider_button = true
cookie_secure = true
cookie_samesite = "strict"
```

중계기 포트(`39124` / `39125`)와 OAuth2 Proxy 루프백 포트는 `127.0.0.1`에 바인딩해 외부 직접 노출을 차단하세요.

Caddy는 관리자 요청을 loopback OAuth2 Proxy로 전달하고 프록시가 검증된 ID 토큰을 `Authorization`으로 중계기에 전달한다. 중계기 관리자 포트와 OAuth2 Proxy 포트를 외부에 직접 노출하지 않는다. MCP 호스트는 기존 MCP 포트에 별도로 전달하며 MCP 토큰은 계속 필요하다. 관리자 SSO 토큰과 유지보수용 관리자 토큰은 서로 대신할 수 없다. 승인 POST의 정확한 Origin 검사와 파일 다운로드의 로그인·일회성 자격 검사는 유지된다.

화면은 SSO로 자동 연결하고 관리자 토큰 입력을 숨긴다. 로그아웃은 프록시의 `/oauth2/sign_out`으로 이동한다. 공급자 자체의 로그인 세션 종료와 이미 발급된 ID 토큰의 만료는 별개이므로 공급자의 전체 로그아웃 동작은 실제 통합에서 확인한다. 명령·sudo·파일·모델 자동승인 정책은 이 인증 설정만으로 켜지지 않는다.

공개 CA 발급에는 실제 DNS와 Caddy가 처리할 외부 TLS 경로가 필요하다. 현재 서버의 기존 터널·포트·인증서를 이 예제만으로 교체하지 않는다. 합성 서명·로컬 HTTPS 검사와 실제 공개 인증서·실제 계정 SSO를 구분한다.

계약 근거: [OIDC ID 토큰 검증](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation), [OAuth2 Proxy 설정](https://oauth2-proxy.github.io/oauth2-proxy/configuration/overview/), [Caddy HTTPS](https://caddyserver.com/docs/automatic-https/).

Google 계약: [OpenID Connect와 클라이언트 등록](https://developers.google.com/identity/openid-connect/openid-connect), [발견 문서](https://accounts.google.com/.well-known/openid-configuration).
