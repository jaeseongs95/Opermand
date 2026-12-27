# HTTPS without Cloudflare and OIDC sign-in

**English** | [한국어](oidc-https.ko.md) · [README](../README.md)

`oidc` administrator authentication in `3.0.0`+ uses Caddy for public HTTPS termination and OAuth2 Proxy for OIDC sign-in. Opermand independently verifies the forwarded ID token's signature, issuer, client ID, validity period, and single owner account subject (`sub`). The default `token` mode is also retained (legacy `access` mode and approval passkeys were removed).

Create a confidential OIDC client in your identity provider and register a single callback URL on the administrator host: `https://<admin-host>/oauth2/callback`. The ID token must include `sub`, `iat`, `exp`, and valid issuer/audience claims. Match the client ID and issuer identically in both Opermand and OAuth2 Proxy. OAuth2 Proxy handles `code`/`state`/`nonce`/PKCE and browser sessions, while Opermand resolves signing keys automatically via the OIDC discovery document (`/.well-known/openid-configuration`) published by `BRIDGE_OIDC_ISSUER` and never follows `jku` or `x5u` headers in tokens.

> **Important (`3.0.0`+):** `BRIDGE_OIDC_JWKS_URL` and `BRIDGE_OIDC_OWNER_EMAILS` were removed in `3.0.0` and are rejected at startup by `LegacyKeyGuard`. Configure `BRIDGE_OIDC_ISSUER` (automatic JWKS discovery) and `BRIDGE_OIDC_OWNER_SUBJECT` (exact `sub` identifier) instead.

Tokens with multiple audiences require an `azp` matching `BRIDGE_OIDC_CLIENT_ID`. Supported signing algorithms are `RS256` and `ES256`, and tokens whose `sub` does not match `BRIDGE_OIDC_OWNER_SUBJECT` are rejected.

## Updating `/etc/opermand/opermand.env`

After preparing Caddy and OAuth2 Proxy with the callback URL, preserve other existing entries in `/etc/opermand/opermand.env` (see [Installation Workflow](install-workflow.md)) while keeping an SSH administrator terminal open. Back up the existing ENV file, set maintenance mode in the Admin Console, add the OIDC variables below, restart `opermand.service`, and verify unauthenticated `401` and OIDC health responses before releasing maintenance.

For Google sign-in, register an OAuth Web application client with `https://<admin-host>/oauth2/callback` as the exact authorized redirect URI, use `https://accounts.google.com` as `BRIDGE_OIDC_ISSUER` (Opermand fetches `jwks_uri` automatically from Google's discovery document), and pin your exact Google account `sub` in `BRIDGE_OIDC_OWNER_SUBJECT`. Store the OIDC client secret only in the proxy-dedicated secret file (or `BRIDGE_OIDC_CLIENT_SECRET` in `/etc/opermand/opermand.env` if required by direct OIDC flows).

Quote OIDC values consistently so both the JVM service ENV loader and systemd read identical values, and keep total `/etc/opermand/opermand.env` size under 64 KiB.

```dotenv
BRIDGE_ADMIN_AUTH_MODE=oidc
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
BRIDGE_OIDC_ISSUER=https://idp.example.com/realms/portal
BRIDGE_OIDC_CLIENT_ID=portal-client
BRIDGE_OIDC_OWNER_SUBJECT=owner-subject-id
```

## Reverse proxy configuration

Configure dedicated systemd units with `LoadCredential` and `DynamicUser`, keeping proxy secrets in `root`-owned `0700`/`0600` credential files and Caddy certificate state in a dedicated `StateDirectory` (with Caddy admin API, QUIC, and access logs disabled).

Reference inline `Caddyfile`:

```caddyfile
approve.example.com {
    reverse_proxy 127.0.0.1:4180
}

mcp.example.com {
    reverse_proxy 127.0.0.1:39124
}
```

Reference inline `oauth2-proxy.cfg` snippet:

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

Keep Opermand ports (`39124` / `39125`) and the OAuth2 Proxy loopback port (`4180`) bound to `127.0.0.1` without direct public exposure.

## Runtime behavior and verification boundaries

- Caddy forwards administrator requests to loopback OAuth2 Proxy, which forwards the verified ID token to Opermand in `Authorization`. MCP traffic forwards separately to port `39124` and still requires `BRIDGE_MCP_TOKEN`. A request with a valid static MCP token is accepted whatever `Host` the proxy forwards; requests without one must arrive on loopback, the `BRIDGE_ADMIN_ORIGIN` host or the `BRIDGE_OAUTH_PUBLIC_URL` host, or they get `403 ORIGIN_REJECTED`.
- Exact `Origin` checks on state-changing POST requests and single-use download credentials remain enforced.
- The Admin Console connects automatically via SSO and hides the static administrator token input; signing out redirects to `/oauth2/sign_out`. Verify full IdP session termination in your real identity provider.
- Enabling OIDC authentication does not enable command, `sudo`, or file auto-approval policies.
- Public CA issuance requires real DNS and reachable `80`/`443` TLS paths; distinguish local or synthetic token checks from live public HTTPS and real provider sign-in.

Contract references: [OIDC ID Token Validation](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation), [OAuth2 Proxy Configuration](https://oauth2-proxy.github.io/oauth2-proxy/configuration/overview/), [Caddy Automatic HTTPS](https://caddyserver.com/docs/automatic-https/), [Google OpenID Connect](https://developers.google.com/identity/openid-connect/openid-connect), [Google Discovery Document](https://accounts.google.com/.well-known/openid-configuration).

## Built-in OAuth 2.1 for Remote MCP

When exposing the MCP endpoint (`/mcp`) to remote MCP clients over HTTPS, Opermand can operate as an OAuth 2.1 authorization server without changing existing static bearer-token compatibility. Supported standards include PKCE `S256`, RFC 8707 `resource` indicators, RFC 9728 Protected Resource Metadata, RFC 8414 Authorization Server Metadata, Ed25519 JWKS, RFC 7009 revocation, and optional RFC 7591 DCR.

Set the signing key folder once in `/etc/opermand/opermand.env` (it stays terminal-only) and restart `opermand.service`. The other five values below can be set here, or later from the Admin Console's `/oauth` tab without a restart:

```dotenv
BRIDGE_OAUTH_ENABLED=true
BRIDGE_OAUTH_PUBLIC_URL=https://mcp.example.com/mcp
BRIDGE_OAUTH_AUTHORIZATION_URL=https://approve.example.com/oauth/authorize
BRIDGE_OAUTH_KEY_DIRECTORY=/var/lib/opermand/oauth-keys
BRIDGE_ADMIN_OAUTH_ENABLED=true
BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL=https://mcp.example.com/mcp
```

- Route `/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server`, `/.well-known/jwks.json`, `/oauth/token`, `/oauth/revoke`, `/oauth/register`, and `/mcp` on the MCP host (`mcp.example.com`), and keep `/oauth/authorize` and `/oauth` on the owner Admin host (`approve.example.com`).
- **Turning OAuth on, pausing it, turning it off**: the **On/off & addresses** tab of the `/oauth` page (`/oauth?tab=control`) switches between **On**, **Paused** and **Off** live, with step-up re-authentication and an audit event (`oauth-state-changed`). **Paused** keeps existing connections and refresh working but refuses new authorizations, consent approvals, DCR registrations and authorization-code exchanges with `temporarily_unavailable`; denying a pending consent still works. **Off** answers `404` on the OAuth endpoints and refuses OAuth bearer tokens; clients, connections and keys are kept. In every mode the server keeps accepting requests addressed to the host of `BRIDGE_OAUTH_PUBLIC_URL`, so clients that use the static `BRIDGE_MCP_TOKEN` on the public address keep working while OAuth is off. Turning OAuth on checks the three addresses again and creates the first signing key if none exists yet. The three addresses (`BRIDGE_OAUTH_PUBLIC_URL`, `BRIDGE_OAUTH_AUTHORIZATION_URL`, `BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL`) can be changed only while OAuth is off. Changes are saved to the managed override file as `BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED`, `BRIDGE_OAUTH_PAUSED` and the three addresses; with the ENV editor disabled they apply until the next restart and the card says so. A setting where MCP OAuth and admin OAuth differ is shown as **Mixed** until you pick a mode.
- **Terminal-only switches**: `BRIDGE_OAUTH_KEY_DIRECTORY` and `BRIDGE_OAUTH_FORCE_OFF=true` can only be set in the server's ENV file. Force-off keeps OAuth off whatever the override file or the admin console says, and the console can't lift it.
- **Emergency and capacity actions**: the same card shows pending consents and dynamically registered clients against their limits, and offers **Clear pending consents** (denies every live pending consent), **Remove unused clients** (revokes DCR clients that have no live consent and never received an authorization code or token) and **Disconnect all** (revokes every active connection; a reason of up to 200 characters is required and kept in the audit log). Each needs step-up re-authentication and leaves an audit event.
- Manage clients, active connections, Ed25519 signing keys, and the eight runtime policy keys (`BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS`, `BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS`, `BRIDGE_OAUTH_HANDOFF_TTL_SECONDS`, `BRIDGE_OAUTH_DCR_ENABLED`, `BRIDGE_OAUTH_DCR_MAX_CLIENTS`, `BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS`, `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS`) from the Admin Console's `/oauth` page, in its **Token policy**, **Clients**, **Connections** and **Signing keys** tabs. Open a tab directly with `/oauth?tab=policy`, `clients`, `connections` or `keys`. A pending consent request is shown above the tabs.
- Dynamic client registration (DCR) safeguards: DCR clients may only use loopback redirect URIs unless their exact `https` host is listed in `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS` (comma separated, up to 32, no wildcards); this is checked at registration and again at authorization and approval. A DCR `client_name` is limited to 64 characters without control, format or bidirectional characters, and the consent card labels it as an unverified self-declared name, shows the redirect host prominently and names that host on the approval button. Each approve/deny decision carries the `consentId` that was shown; if the browser's pending request changed meanwhile, the API answers `409 OAUTH_CONSENT_CHANGED` and consumes nothing. Pending consents are capped at 16 per client in addition to the global cap, and DCR clients that never completed an approval are revoked 24 hours after registration by the background prune job.
