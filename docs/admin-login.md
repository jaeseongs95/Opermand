# Administrator sign-in

**English** | [한국어](admin-login.ko.md) · [README](../README.md)

Token authentication (`BRIDGE_ADMIN_AUTH_MODE=token`) remains the default. Optional `oidc` mode (`BRIDGE_ADMIN_AUTH_MODE=oidc`) verifies a signed OIDC ID token and binds the administrator browser session to a single verified owner subject (`sub`). Opermand supports **token** and **OIDC** administrator authentication only; legacy `access` mode, `/api/session/start`, and approval passkeys were removed in 3.0.0.

## Authentication modes

1. **Token mode (`token`, default)**:
   - Administrators sign in on the login page using `BRIDGE_ADMIN_TOKEN`.
   - Browser state holds only the Spring Security session or explicitly submitted token; approval and management POSTs enforce CSRF and exact `Origin` checks.
2. **OIDC mode (`oidc`)**:
   - Configure an OIDC confidential client or reverse-proxy login flow (for example Caddy + OAuth2 Proxy) pointing to `https://YOUR_ADMIN_HOST/oauth2/callback`.
   - Configure `BRIDGE_OIDC_ISSUER`, `BRIDGE_OIDC_CLIENT_ID`, and the single owner subject `BRIDGE_OIDC_OWNER_SUBJECT` (signing keys are discovered automatically from `BRIDGE_OIDC_ISSUER`; see [OIDC HTTPS guide](oidc-https.md)).
   - The server verifies JWT signature (`RS256` / `ES256`), issuer, client audience/`azp`, expiration, and exact owner identity. Unsigned identity headers and email-only allowlists are never trusted, and approval does not require a separate passkey.

## Sign-out and recovery

- **Sign out** revokes the server-side Spring Security administrator session (`HttpOnly; Secure; SameSite=Strict`) and redirects to the local signed-out screen without revoking remote MCP bearer tokens or active approved operations.
- Re-authentication opens a fresh administrator login session against the configured `token` or `oidc` provider. Previously approved work is neither cancelled nor replayed.
- If locked out, restore the pre-change `.env` backup from the administrator terminal and restart the service after active jobs/transfers finish.
