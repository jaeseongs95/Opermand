# Connecting without Cloudflare

**English** | [한국어](non-cloudflare-https.ko.md) · [README](../README.md)

The server's default administrator authentication is `token`. You can connect MCP and the administrator UI through an HTTPS reverse proxy without Cloudflare Access or Cloudflare Tunnel. Commands and files on this path still follow the existing owner approval policies.

Configure the administrator HTTPS origin in `/etc/opermand/opermand.env` (see [the installation workflow](install-workflow.md)) before starting `opermand`:

```dotenv
BRIDGE_ADMIN_ORIGIN=https://approve.example.com
```

HTTPS termination and certificates are prepared in the production environment. The MCP host forwards to the loopback MCP port (default `39124`), and the administrator host forwards to the loopback administrator port (default `39125`). The reverse proxy must preserve `Authorization` and `Origin`, and the administrator origin must match `BRIDGE_ADMIN_ORIGIN` exactly. Use clients that validate the certificate trust chain and hostname.

Configure the MCP token in the MCP client's connection settings, and use a separate administrator token or OIDC sign-in for the administrator UI. Tokens are managed in the server's secret configuration and are never passed in URLs or command-line arguments. Under `BRIDGE_ADMIN_AUTH_MODE=token`, external sign-in headers do not substitute for the administrator token. SSO uses the [OIDC authentication path](oidc-https.md), and real provider sign-in requires separate verification.

Policies are saved in the administrator UI. Command registration, `sudo`, upload, download, and model auto-approval remain independent settings and are not enabled merely because the HTTPS connection succeeds. Download links also continue to enforce request approval and single-use credentials.

For local verification, run the Java security integration suite and the embedded-TLS Playwright suite:

```bash
./gradlew --no-daemon :opermand-server:test --tests "*AdminAndMcpSecurityIntegrationTest"
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

These tests verify loopback MCP/admin port isolation, Bearer and device-token separation, forged-header rejection, `Origin` and CSRF enforcement, cookie attributes, and browser admin flows behind an embedded TLS reverse proxy.

Local and embedded verification does not mean that public certificate issuance, public DNS, external reverse proxy products, or live OIDC provider sign-in have been completed; verify those components separately in the target environment.
