# Connecting without Cloudflare

[한국어](non-cloudflare-https.ko.md) · [README](../README.md)

The server's default administrator authentication is `token`. You can connect MCP and the administrator UI through an HTTPS reverse proxy without Cloudflare Access or Cloudflare Tunnel. Commands and files on this path still follow the existing owner approval policies.

Install from the server's administrator terminal using the actual administrator HTTPS origin:

```bash
python3 scripts/portal.py install --admin-origin https://approve.example.com --dry-run
sudo python3 scripts/portal.py install --admin-origin https://approve.example.com
```

HTTPS termination and certificates are prepared in the production environment. The MCP host forwards to the loopback MCP port (default `39124`), and the administrator host forwards to the loopback administrator port (default `39125`). The reverse proxy must preserve `Authorization` and `Origin`, and the administrator origin must match `BRIDGE_ADMIN_ORIGIN` exactly. Use clients that validate the certificate trust chain and hostname.

Configure the MCP token in the MCP client's connection settings, and use a separate administrator token or OIDC sign-in for the administrator UI. Tokens are managed in the server's secret configuration and are never passed in URLs or command-line arguments. Under `BRIDGE_ADMIN_AUTH_MODE=token`, external sign-in headers do not substitute for the administrator token. SSO uses the [OIDC authentication path](oidc-https.md), and real provider sign-in requires separate verification.

Policies are saved in the administrator UI. Command registration, `sudo`, upload, download, and model auto-approval remain independent settings and are not enabled merely because the HTTPS connection succeeds. Download links also continue to enforce request approval and single-use credentials.

For local reproduction, run `test/non-cloudflare-container-test.sh` in an isolated Linux container. It creates a synthetic CA and certificates for both hosts to perform real TLS verification, and tests admin/MCP token separation, forged headers, mismatched `Origin`, manual approval, real SSH and binary file round trips, single-use links, and proxy failures. Do not install this CA on real servers or user devices.

Local CA checks do not mean that public certificate issuance, public DNS, external proxy products, or real SSO sign-in have been completed. Check the separate local verification records for execution results.
