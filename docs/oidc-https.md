# HTTPS without Cloudflare and OIDC sign-in

[한국어](oidc-https.ko.md) · [README](../README.md)

`oidc` administrator authentication in 3.0.0 uses Caddy for public HTTPS termination and OAuth2 Proxy for OIDC sign-in. The bridge separately verifies the forwarded ID token's signature, issuer, client ID, validity period, and single owner account (`sub`). The default `token` mode is also retained (legacy `access` mode and approval passkeys have been removed). This does not yet represent verified results for real public CA issuance, public DNS, or external SSO sign-in.

Create a confidential OIDC client in your identity provider and register a single callback URL on the administrator host: `https://<admin-host>/oauth2/callback`. The ID token must include `sub`, `iat`, `exp`, `email`, and `email_verified=true`. Match the client ID and issuer identically in both the bridge and the proxy. The proxy handles `code`/`state`/`nonce`/PKCE and browser sessions, while the bridge stores neither client secrets nor browser cookies. Do not record SSO verification as complete before actually verifying provider sign-in and consent.

From the administrator terminal, preserve other existing entries in the ENV file and add the following public settings. `JWKS_URL` must be the exact HTTPS URL published by the provider; the bridge does not follow `jku` or `x5u` in the token. Tokens with multiple audiences also require an `azp` matching this client ID. Supported signatures are `RS256` and `ES256`, and tokens are rejected if the email is unverified or not in the owner list.

After preparing the proxy and callback, native installations can use the existing configuration connection tool. The commands below prompt only for issuer, JWKS, public client ID, and exact owner email, and do not accept a client secret. `--dry-run` displays the plan only. Actual execution backs up the existing ENV, schedules maintenance, restarts the service, and checks OIDC health and unauthenticated `401` responses. On failure, it restores the original ENV only if the configuration has not been modified since. Run this while keeping an SSH administrator console open, and keep the displayed backup path. A passing health check does not guarantee that real provider sign-in succeeds.

```bash
python3 scripts/portal.py connect oidc --dry-run
sudo python3 scripts/portal.py connect oidc
```

For Google sign-in, register the OAuth client type as a Web application and register `/oauth2/callback` on the actual administrator host as an exact authorized redirect URI. Use `https://accounts.google.com` as the issuer and `jwks_uri` from Google's discovery document for JWKS. Use the public client ID issued by Google and keep it identical across the administrator UI, proxy, and bridge. Store the client secret only in the proxy-dedicated secret file. Regardless of Google consent screen settings that may permit other users' accounts, this portal re-checks the exact owner email list. Actual Google account consent, callback, and sign-out verification are separate; testing with a synthetic Google-format client ID is not evidence of them.

The installation files for the native proxy can be prepared first with the tool below. Specify `name`, `adminHostname`, `mcpHostname`, `issuer`, `clientId`, and `owners` in the JSON, and do not include secrets. Ports can be specified with the optional `adminPort`, `mcpPort`, and `proxyPort` fields, defaulting to `39125`, `39124`, and `4180`, respectively. Keep any existing Cloudflare callback intact and verify the scope of adding a separate OIDC callback.

```bash
python3 scripts/prepare-oidc-proxy.py --config /etc/ssh-portal-oidc-public.json --dry-run
sudo python3 scripts/prepare-oidc-proxy.py --config /etc/ssh-portal-oidc-public.json --prepare
```

Actual preparation prompts twice with hidden input in a Linux `root` terminal for the existing client secret and creates a fresh `/var/lib/ssh-portal-oidc/<name>` directory. If hidden input is unavailable, it aborts rather than falling back to plain input. Place the public JSON in a `root`-owned, write-restricted path as well. Secret and preparation files are `0600`, the dedicated directory is `0700`, and existing paths are not overwritten. A failed incomplete directory is left for investigation and is not marked as ready. This step does not install or start services, nor does it configure ENV, DNS, or OAuth registration.

The two generated units use systemd `LoadCredential` and `DynamicUser`. Caddy certificate state is preserved in a separate `StateDirectory`, and the Caddy admin API, QUIC, and logs are not enabled. Subsequent installation must verify dedicated paths for validated Caddy 2.11.7 and OAuth2 Proxy 7.15.5 binaries, open public `80`/`443` reachability, and exact DNS and callback configuration. Preparation readiness does not mean installation, certificate issuance, or real sign-in success.

The dedicated service installer first regenerates and compares the preparation files from the public config and validates the permissions and format of the secret files. It does not install merely because a readiness marker file exists. If preparation failed due to hidden input or storage errors, check protected files and exit status before proceeding. Current automated binary validation is limited to Caddy 2.11.7 and OAuth2 Proxy 7.15.5 for Linux amd64; it aborts before execution on ARM.

```bash
# Default run displays the plan only.
python3 scripts/install-oidc-proxy.py --config /etc/ssh-portal-oidc-public.json
# Specify official executables owned by root with mode 0755. File size and SHA-256 are also checked separately.
sudo python3 scripts/install-oidc-proxy.py --config /etc/ssh-portal-oidc-public.json --install --caddy-binary /root/oidc-bin/caddy --proxy-binary /root/oidc-bin/oauth2-proxy
sudo python3 scripts/install-oidc-proxy.py --config /etc/ssh-portal-oidc-public.json --remove
```

Installation creates only new dedicated units and startup symlinks and never overwrites existing services, units, or links. Because actual startup can use public ports `80`/`443`, run it only on approved targets where DNS, firewall rules, Google callbacks, and conflicts with existing web servers have been checked. An installation state of `SERVICES_ACTIVE_LOGIN_UNVERIFIED` indicates only that the processes started; real public certificates and Google sign-in must still be verified separately. Connecting the existing bridge ENV is handled in the preceding `connect oidc` step.

Removal stops only its own services after checking the file identifiers, actual contents, service paths, and drop-in settings recorded in the installation state. ENV, prepared secrets, certificate state, and the shared versioned binary cache are preserved. Normal rollback on startup failure cleans up the dedicated units, but if rollback is uncertain due to untracked partial files, external changes, or command timeouts, it leaves the protected `installation.json` in place and requires manual inspection. Do not repeatedly overwrite and re-run over a failed installation path. Synthetic service checks or unit parser success in this tool do not substitute for real systemd, public HTTPS, or Google sign-in verification.

The configuration tool quotes OIDC values so Node and systemd read the same values. Any value containing single quotes, double quotes, or backslashes in a combination that cannot be safely represented in both formats is rejected before saving. If the total ENV exceeds 64KiB, the file replacement is also rejected before writing so subsequent configuration and recovery are not blocked. The quoting style of existing secret values is not altered.

```dotenv
BRIDGE_ADMIN_AUTH_MODE=oidc
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
BRIDGE_OIDC_ISSUER=https://idp.example.com/realms/portal
BRIDGE_OIDC_JWKS_URL=https://idp.example.com/realms/portal/protocol/openid-connect/certs
BRIDGE_OIDC_CLIENT_ID=portal-client
BRIDGE_OIDC_OWNER_SUBJECT=owner-subject-id
```

Set the two DNS hostnames in the [Caddy example](../deploy/oidc/Caddyfile) and replace the public issuer, client ID, and callback in the [OAuth2 Proxy example](../deploy/oidc/oauth2-proxy.cfg). Write the exact owner email addresses one per line in `/etc/ssh-portal-oidc/owners`. Keep the proxy client secret and 32-byte cookie secret separately in the file paths referenced by the examples. Allow only the proxy service account to read secret files, and never put tokens, keys, or secret file contents into chat, command-line arguments, or logs. Confirm the target and recovery conditions before installing real files or services.

The configuration examples were parsed offline with the official Caddy 2.11.7 and OAuth2 Proxy 7.15.5 binaries with networking disabled. This check neither exposes services publicly nor issues certificates. If you changed the bridge's default ports, update the loopback upstream ports in the examples to match the actual values.

Caddy forwards administrator requests to the loopback OAuth2 Proxy, and the proxy forwards the verified ID token to the bridge in `Authorization`. Do not expose the bridge administrator port or OAuth2 Proxy port directly to the outside. The MCP host forwards separately to the existing MCP port, and the MCP token is still required. Administrator SSO tokens and maintenance administrator tokens cannot substitute for one another. Exact `Origin` checks on approval POSTs and sign-in plus single-use credential checks on file downloads remain enforced.

The UI connects automatically via SSO and hides the administrator token input. Signing out redirects to the proxy's `/oauth2/sign_out`. Ending the provider's own login session and expiring already-issued ID tokens are separate, so verify the provider's full sign-out behavior in real integration. Command, `sudo`, file, and model auto-approval policies are not enabled by this authentication configuration alone.

Public CA issuance requires real DNS and an external TLS path that Caddy can handle. Do not replace existing tunnels, ports, or certificates on a current server using these examples alone. Distinguish synthetic signing and local HTTPS checks from real public certificates and real account SSO.

Contract references: [OIDC ID Token Validation](https://openid.net/specs/openid-connect-core-1_0.html#IDTokenValidation), [OAuth2 Proxy Configuration](https://oauth2-proxy.github.io/oauth2-proxy/configuration/overview/), [Caddy Automatic HTTPS](https://caddyserver.com/docs/automatic-https/).

Google contracts: [OpenID Connect and client registration](https://developers.google.com/identity/openid-connect/openid-connect), [Discovery document](https://accounts.google.com/.well-known/openid-configuration).
