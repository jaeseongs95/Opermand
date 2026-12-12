# Cloudflare 없는 HTTPS와 OIDC 로그인

[English](oidc-https.md) | **한국어** · [README](../README.ko.md)

`3.0.0`+의 `oidc` 관리자 인증은 Caddy로 공개 HTTPS를 종료하고 OAuth2 Proxy로 OIDC 로그인을 처리합니다. Opermand는 전달된 ID 토큰의 서명, issuer, client ID, 유효기간, 단일 소유자 계정 식별자(`sub`)를 독립적으로 검증합니다. 기본 `token` 모드도 유지됩니다(구형 `access` 모드와 승인 패스키는 제거됨).

ID 공급자(IdP)에 confidential OIDC 클라이언트를 만들고 관리자 호스트의 단일 콜백 URL `https://<관리자호스트>/oauth2/callback`을 등록하세요. ID 토큰에는 `sub`, `iat`, `exp` 및 유효한 issuer/audience 클레임이 포함되어야 합니다. client ID와 issuer는 Opermand와 OAuth2 Proxy에서 정확히 일치시켜야 합니다. OAuth2 Proxy가 `code`/`state`/`nonce`/PKCE와 브라우저 세션을 처리하며, Opermand는 `BRIDGE_OIDC_ISSUER`의 OIDC 검색 문서(`/.well-known/openid-configuration`)에서 서명 키를 자동 조회하고 토큰 내부의 `jku`·`x5u` 헤더는 따르지 않습니다.

> **중요 (`3.0.0`+):** `BRIDGE_OIDC_JWKS_URL`과 `BRIDGE_OIDC_OWNER_EMAILS`는 `3.0.0`에서 제거되어 기동 시 `LegacyKeyGuard`가 거부합니다. 대신 `BRIDGE_OIDC_ISSUER`(JWKS 자동 검색)와 `BRIDGE_OIDC_OWNER_SUBJECT`(정확한 `sub` 식별자)를 설정하세요.

복수 audience가 포함된 토큰은 `BRIDGE_OIDC_CLIENT_ID`와 일치하는 `azp`가 필요합니다. 지원 서명 알고리즘은 `RS256`과 `ES256`이며, `sub`가 `BRIDGE_OIDC_OWNER_SUBJECT`와 일치하지 않는 토큰은 거부합니다.

## `/etc/opermand/opermand.env` 갱신

Caddy와 OAuth2 Proxy 및 콜백 URL을 준비한 뒤 SSH 관리자 콘솔을 열어 둔 상태에서 `/etc/opermand/opermand.env`([설치 워크플로](install-workflow.ko.md))를 백업합니다. 관리자 콘솔에서 유지보수 모드를 설정하고 아래 OIDC 변수를 추가한 뒤 `opermand.service`를 재시작하여 비인증 `401` 및 OIDC 헬스 응답을 확인한 다음 유지보수를 해제하세요.

Google 로그인은 OAuth 클라이언트 유형을 웹 애플리케이션으로 등록하고 정확한 리디렉션 URI로 `https://<관리자호스트>/oauth2/callback`을 지정하세요. `BRIDGE_OIDC_ISSUER`에 `https://accounts.google.com`을 설정하면 Google 검색 문서에서 `jwks_uri`를 자동으로 조회하며, `BRIDGE_OIDC_OWNER_SUBJECT`에 소유자 Google 계정의 정확한 `sub` 값을 고정합니다. OIDC 클라이언트 시크릿은 프록시 전용 비밀 파일(또는 직접 OIDC 흐름이 필요한 경우 `/etc/opermand/opermand.env`의 `BRIDGE_OIDC_CLIENT_SECRET`)에만 보관하세요.

JVM 서비스 ENV 로더와 systemd가 동일한 값을 읽도록 OIDC 값을 일관되게 인용하고 `/etc/opermand/opermand.env` 전체 크기를 64 KiB 이하로 유지하세요.

```dotenv
BRIDGE_ADMIN_AUTH_MODE=oidc
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
BRIDGE_OIDC_ISSUER=https://idp.example.com/realms/portal
BRIDGE_OIDC_CLIENT_ID=portal-client
BRIDGE_OIDC_OWNER_SUBJECT=owner-subject-id
```

## 리버스 프록시 구성

`LoadCredential`과 `DynamicUser`를 사용하는 전용 systemd 유닛을 구성하고, 프록시 시크릿은 `root` 소유 `0700`/`0600` 자격 디렉터리에, Caddy 인증서 상태는 별도 `StateDirectory`에 보관하세요(Caddy 관리자 API·QUIC·액세스 로그 비활성화 권장).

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

Opermand 포트(`39124` / `39125`)와 OAuth2 Proxy 루프백 포트(`4180`)는 외부 직접 노출 없이 `127.0.0.1`에만 바인딩하세요.

## 런타임 동작 및 검증 경계

- Caddy는 관리자 요청을 루프백 OAuth2 Proxy로 전달하고, 프록시는 검증된 ID 토큰을 `Authorization` 헤더로 Opermand에 전달합니다. MCP 트래픽은 별도로 `39124` 포트로 전달되며 `BRIDGE_MCP_TOKEN`이 계속 필요합니다. 유효한 고정 MCP 토큰을 가진 요청은 프록시가 넘기는 `Host`와 관계없이 받고, 토큰이 없는 요청은 루프백, `BRIDGE_ADMIN_ORIGIN` 호스트, `BRIDGE_OAUTH_PUBLIC_URL` 호스트로 와야 하며 그렇지 않으면 `403 ORIGIN_REJECTED`를 받습니다.
- 상태 변경 POST 요청의 엄격한 `Origin` 검사와 일회성 파일 다운로드 자격 검증은 그대로 유지됩니다.
- 관리자 콘솔은 SSO로 자동 연결되며 정적 관리자 토큰 입력란을 숨깁니다. 로그아웃 시 `/oauth2/sign_out`으로 이동하므로 실제 IdP 세션 종료 동작을 통합 환경에서 확인하세요.
- OIDC 인증 활성화만으로 명령·`sudo`·파일 자동승인 정책이 켜지지는 않습니다.
- 공개 CA 발급에는 실제 DNS와 도달 가능한 `80`/`443` TLS 경로가 필요하므로, 로컬·합성 토큰 검사와 실제 공개 HTTPS·공급자 로그인 검증을 구분하세요.

계약 근거: [OIDC ID 토큰 검증](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation), [OAuth2 Proxy 설정](https://oauth2-proxy.github.io/oauth2-proxy/configuration/overview/), [Caddy HTTPS](https://caddyserver.com/docs/automatic-https/), [Google OpenID Connect](https://developers.google.com/identity/openid-connect/openid-connect), [Google 검색 문서](https://accounts.google.com/.well-known/openid-configuration).

## 원격 MCP용 내장 OAuth 2.1

HTTPS를 통해 원격 MCP 클라이언트에 `/mcp` 엔드포인트를 공개할 때, Opermand는 기존 정적 Bearer 토큰 호환성을 유지하면서 내장 OAuth 2.1 인가 서버(PKCE `S256`, RFC 8707 `resource` 지표, RFC 9728 Protected Resource Metadata, RFC 8414 Authorization Server Metadata, Ed25519 JWKS, RFC 7009 토큰 폐기, 선택적 RFC 7591 DCR)로 동작할 수 있습니다.

`/etc/opermand/opermand.env`에 서명 키 폴더를 한 번 설정하고(이 값은 터미널 전용입니다) `opermand.service`를 재시작합니다. 아래의 나머지 5개 값은 여기서 설정해도 되고, 나중에 관리자 콘솔 `/oauth` 탭에서 재시작 없이 설정해도 됩니다.

```dotenv
BRIDGE_OAUTH_ENABLED=true
BRIDGE_OAUTH_PUBLIC_URL=https://mcp.example.com/mcp
BRIDGE_OAUTH_AUTHORIZATION_URL=https://approve.example.com/oauth/authorize
BRIDGE_OAUTH_KEY_DIRECTORY=/var/lib/opermand/oauth-keys
BRIDGE_ADMIN_OAUTH_ENABLED=true
BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL=https://mcp.example.com/mcp
```

- MCP 호스트(`mcp.example.com`)에서는 `/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server`, `/.well-known/jwks.json`, `/oauth/token`, `/oauth/revoke`, `/oauth/register`, `/mcp`를 라우팅하고, 소유자 관리자 호스트(`approve.example.com`)에서는 `/oauth/authorize`와 `/oauth`를 제공합니다.
- **OAuth 켜기·일시 중지·끄기**: `/oauth` 화면의 **켜기·끄기와 주소** 탭(`/oauth?tab=control`)에서 **켜짐**, **일시 중지**, **꺼짐**을 재시작 없이 바꿀 수 있으며, 재인증이 필요하고 감사 이벤트(`oauth-state-changed`)가 남습니다. **일시 중지**는 기존 연결과 리프레시는 그대로 두고 새 인가, 동의 승인, DCR 등록, 인가 코드 교환을 `temporarily_unavailable`로 거부합니다. 대기 중인 동의를 거절하는 것은 계속 됩니다. **꺼짐**은 OAuth 엔드포인트에 `404`로 답하고 OAuth 베어러 토큰을 거부하지만 클라이언트·연결·키 데이터는 남겨 둡니다. 어느 모드에서든 `BRIDGE_OAUTH_PUBLIC_URL`의 호스트로 온 요청은 계속 받으므로, 공개 주소에서 고정 `BRIDGE_MCP_TOKEN`을 쓰는 클라이언트는 OAuth가 꺼져 있어도 계속 동작합니다. 켤 때는 세 주소를 다시 검사하고, 서명 키가 아직 없으면 첫 키를 만듭니다. 세 주소(`BRIDGE_OAUTH_PUBLIC_URL`, `BRIDGE_OAUTH_AUTHORIZATION_URL`, `BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL`)는 OAuth가 꺼져 있을 때만 바꿀 수 있습니다. 변경 내용은 관리형 오버라이드 파일에 `BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED`, `BRIDGE_OAUTH_PAUSED`와 세 주소로 저장되며, ENV 편집기가 꺼져 있으면 다음 재시작 전까지만 적용되고 카드에 그렇게 표시됩니다. MCP OAuth와 관리자 OAuth가 서로 다르게 설정된 상태는 모드를 고를 때까지 **혼합**으로 표시됩니다.
- **터미널 전용 스위치**: `BRIDGE_OAUTH_KEY_DIRECTORY`와 `BRIDGE_OAUTH_FORCE_OFF=true`는 서버의 ENV 파일에서만 설정할 수 있습니다. 강제 끄기는 오버라이드 파일이나 관리자 콘솔 설정과 관계없이 OAuth를 꺼 두며, 콘솔에서는 해제할 수 없습니다.
- **비상·용량 작업**: 같은 카드에 대기 중인 동의와 동적 등록 클라이언트 수를 상한과 함께 보여 주고, **대기 중인 동의 비우기**(살아 있는 대기 동의를 모두 거절), **안 쓰는 클라이언트 정리**(살아 있는 동의가 없고 인가 코드나 토큰을 한 번도 받지 않은 DCR 클라이언트 폐기), **모두 끊기**(활성 연결 전부 폐기, 200자 이하 사유가 필요하며 감사 로그에 남음)를 제공합니다. 모두 재인증이 필요하고 감사 이벤트가 남습니다.
- 클라이언트 등록, 활성 연결, Ed25519 서명 키 회전 및 런타임 정책 키 8개(`BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS`, `BRIDGE_OAUTH_HANDOFF_TTL_SECONDS`, `BRIDGE_OAUTH_DCR_ENABLED`, `BRIDGE_OAUTH_DCR_MAX_CLIENTS`, `BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS`, `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`)는 관리자 콘솔 `/oauth` 화면의 **토큰 정책**, **클라이언트**, **연결**, **서명 키** 탭에서 관리할 수 있습니다. 각 탭은 `/oauth?tab=policy`, `clients`, `connections`, `keys`로 바로 열 수 있습니다. 대기 중인 동의 요청은 탭 위에 표시됩니다.
- 동적 클라이언트 등록(DCR) 보호 장치: DCR 클라이언트는 정확한 `https` 호스트가 `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`(쉼표 구분, 최대 32개, 와일드카드 없음)에 있을 때만 그 호스트로 리다이렉트할 수 있고, 비워 두면 루프백 주소만 허용합니다. 이 검사는 등록할 때와 인가·승인할 때 다시 합니다. DCR `client_name`은 64자 이하이며 제어·서식·양방향 문자를 거부하고, 승인 카드에서는 "확인되지 않은 자칭 이름"으로 표시하며 리다이렉트 호스트를 크게 보여 주고 승인 버튼에 그 호스트를 적습니다. 승인·거절 요청에는 화면에 보인 `consentId`가 함께 가며, 그사이 브라우저의 대기 요청이 바뀌었으면 `409 OAUTH_CONSENT_CHANGED`로 답하고 아무것도 소비하지 않습니다. 대기 중 승인 요청은 전체 상한과 별도로 클라이언트마다 16개로 제한하고, 한 번도 승인되지 않은 DCR 클라이언트는 등록 24시간 뒤 백그라운드 정리 작업이 폐기합니다.
