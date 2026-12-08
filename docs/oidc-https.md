# HTTPS without Cloudflare and OIDC sign-in

[한국어](oidc-https.ko.md) · [README](../README.md)

`oidc` administrator authentication in 3.0.0 uses Caddy for public HTTPS termination and OAuth2 Proxy for OIDC sign-in. The bridge separately verifies the forwarded ID token's signature, issuer, client ID, validity period, and single owner account (`sub`). The default `token` mode is also retained (legacy `access` mode and approval passkeys have been removed). This does not yet represent verified results for real public CA issuance, public DNS, or external SSO sign-in.

Create a confidential OIDC client in your identity provider and register a single callback URL on the administrator host: `https://<admin-host>/oauth2/callback`. The ID token must include `sub`, `iat`, `exp`, `email`, and `email_verified=true`. Match the client ID and issuer identically in both the bridge and the proxy. The proxy handles `code`/`state`/`nonce`/PKCE and browser sessions, while the bridge stores neither client secrets nor browser cookies. Do not record SSO verification as complete before actually verifying provider sign-in and consent.

From the administrator terminal, preserve other existing entries in the ENV file and add the following public settings. `JWKS_URL` must be the exact HTTPS URL published by the provider; the bridge does not follow `jku` or `x5u` in the token. Tokens with multiple audiences also require an `azp` matching this client ID. Supported signatures are `RS256` and `ES256`, and tokens are rejected if the email is unverified or not in the owner list.

After preparing Caddy and OAuth2 Proxy with the callback URL, preserve other existing entries in `/etc/opermand/opermand.env` (see [the installation workflow](install-workflow.md)) while keeping an SSH administrator console open. Back up the existing ENV file, set maintenance mode in the admin UI, update the OIDC variables below, restart `opermand`, and verify unauthenticated `401` and OIDC health responses before releasing maintenance. A passing health check does not guarantee that real provider sign-in succeeds.

For Google sign-in, register the OAuth client type as a Web application and register `/oauth2/callback` on the actual administrator host as an exact authorized redirect URI. Use `https://accounts.google.com` as the issuer and `jwks_uri` from Google's discovery document for JWKS. Use the public client ID issued by Google and keep it identical across the administrator UI, proxy, and bridge. Store the client secret only in the proxy-dedicated secret file. Regardless of Google consent screen settings that may permit other users' accounts, this portal re-checks the exact owner email list. Actual Google account consent, callback, and sign-out verification are separate; testing with a synthetic Google-format client ID is not evidence of them.

The native proxy units use systemd `LoadCredential` and `DynamicUser`. Prepare dedicated secret files (`0600`) in a `root`-owned `0700` credential directory without storing the OIDC client secret in public JSON or server ENV files, and store Caddy certificate state in a separate `StateDirectory` with Caddy admin API, QUIC, and access logs disabled. Validate verified Caddy and OAuth2 Proxy binary versions, open `80`/`443` reachability, DNS records, and exact callback registration before enabling traffic.

Use dedicated systemd units and validated official executables (`root`-owned `0755`, SHA-256 verified) only after checking DNS, firewall rules, OAuth callbacks, and port `80`/`443` conflicts with existing web servers. Connecting the existing bridge ENV is handled by updating `/etc/opermand/opermand.env` under maintenance mode.

If configuration or unit startup fails, keep backups intact and inspect logs before retrying so existing tunnels, ports, or ENV backups are not overwritten. Synthetic unit checks do not substitute for real systemd, public HTTPS, or provider SSO verification.

Quote OIDC values consistently so both the JVM service ENV loader and systemd read the same values. Any value containing single quotes, double quotes, or backslashes in a combination that cannot be safely represented in both formats is invalid. Keep total `/etc/opermand/opermand.env` size under 64 KiB so configuration reload and recovery are never blocked.

```dotenv
BRIDGE_ADMIN_AUTH_MODE=oidc
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
BRIDGE_OIDC_ISSUER=https://idp.example.com/realms/portal
BRIDGE_OIDC_JWKS_URL=https://idp.example.com/realms/portal/protocol/openid-connect/certs
BRIDGE_OIDC_CLIENT_ID=portal-client
BRIDGE_OIDC_OWNER_SUBJECT=owner-subject-id
```

Configure the two DNS hostnames in your Caddy reverse proxy and the public issuer, client ID, and callback in your OAuth2 Proxy configuration. Keep proxy secrets in files readable only by the proxy service account and never place tokens or secrets into chat or logs.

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

Keep the bridge ports (`39124` / `39125`) and OAuth2 Proxy loopback port bound to `127.0.0.1` without direct public exposure.

Caddy forwards administrator requests to the loopback OAuth2 Proxy, and the proxy forwards the verified ID token to the bridge in `Authorization`. Do not expose the bridge administrator port or OAuth2 Proxy port directly to the outside. The MCP host forwards separately to the existing MCP port, and the MCP token is still required. Administrator SSO tokens and maintenance administrator tokens cannot substitute for one another. Exact `Origin` checks on approval POSTs and sign-in plus single-use credential checks on file downloads remain enforced.

The UI connects automatically via SSO and hides the administrator token input. Signing out redirects to the proxy's `/oauth2/sign_out`. Ending the provider's own login session and expiring already-issued ID tokens are separate, so verify the provider's full sign-out behavior in real integration. Command, `sudo`, file, and model auto-approval policies are not enabled by this authentication configuration alone.

Public CA issuance requires real DNS and an external TLS path that Caddy can handle. Do not replace existing tunnels, ports, or certificates on a current server using these examples alone. Distinguish synthetic signing and local HTTPS checks from real public certificates and real account SSO.

Contract references: [OIDC ID Token Validation](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation), [OAuth2 Proxy Configuration](https://oauth2-proxy.github.io/oauth2-proxy/configuration/overview/), [Caddy Automatic HTTPS](https://caddyserver.com/docs/automatic-https/).

Google contracts: [OpenID Connect and client registration](https://developers.google.com/identity/openid-connect/openid-connect), [Discovery document](https://accounts.google.com/.well-known/openid-configuration).
