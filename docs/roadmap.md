# Follow-up work and enhancements

**English** | [한국어](roadmap.ko.md) · [README](../README.md)

This document summarizes completed milestones and planned long-term enhancements. Implementation, automated local checks, and live environment verification are kept strictly distinct, and unobserved environments are never counted as complete.

## Completed milestones

| Item | Summary |
| --- | --- |
| Downloads | Separation of server staging, device saving, and agent receipt; card and signed-in browser save paths; per-target auto-approval |
| Request status | Breakdown of currently retained requests by status and range, distinct from SSH connection status and cumulative totals |
| Approval history | Dedicated History tab and inclusive date-range filtering (local timezone), showing 20 items per page newest-first while preserving expanded requests and output state |
| Admin display language | Auto-detect, Korean, and English selection with browser persistence; raw commands/outputs and server policies preserved |
| Settings screen | Dedicated `/settings` route and Settings tab; key choices for upload, download, `sudo`, and policy auto-approval always visible |
| Command management | Left-hand command grid with search, filter, scroll, and sticky header, paired with right-hand detail editor and selective command-line import ([usage guide](command-line-import.md)) |
| Command auto-approval | Bypass when every command in the command line is pre-registered; full evaluation if any command is unregistered; separate `sudo` permission |
| Saved output reading | Explicit tool to read stored results without re-running the command |
| Secret management | External read-only secret integration and local encrypted/owner-only secret stores without placing raw secrets in logs or tool arguments |
| Environment editor & restart | Editing supported fields, backups, optimistic revision checks, restarts, and startup-failure rollback |
| Real GUI desktop | Pure Java RFB 3.8 desktop control (`xvnc` on Linux and `rfb` over pinned SSH loopback; optional native RDP input deferred) ([desktop guide](desktop.md)) |

Download completion means the server prepared the file; it does not imply final save or receipt on every client.

## Long-term enhancements and open scopes

### 1. Browser notifications for pending approvals

When a pending approval request is registered in the administrator portal, optionally notify via a browser notification so clicking navigates directly to that request's details.

- Notify only when the user enables notifications and grants browser permission; clearly display denied, revoked, and unsupported states while keeping the existing approval flow unchanged.
- Suppress duplicate notifications for the same request and distinguish target server and request type. Never include raw command text, file contents, or credentials in OS notifications.
- Clicking navigates only to inspect the request and never approves or executes automatically. Clearly handle expired sessions and already-processed requests.
- Keep in-page notifications (while the portal tab is open) and Web Push notifications (while the browser is closed) as separate support scopes.

### 2. Installation & deployment automation

- Maintain the [installation workflow](install-workflow.md) across Linux (systemd/Debian/RPM), Windows (`prunsrv`), and container runtimes with clean reinstall, rollback, and startup-failure recovery preserving existing policies, requests, saved outputs, and secrets.
- Keep external DNS, tunnel provisioning, and OAuth/SSO account onboarding clearly separated from local server installation.

### 3. Provider-independent HTTPS & OIDC

- Support [HTTPS & token access without Cloudflare](non-cloudflare-https.md) and [generic OIDC reverse-proxy authentication](oidc-https.md) with independent ID token verification (`issuer`, `client`, signature, pinned owner `sub` claim via `BRIDGE_OIDC_OWNER_SUBJECT`) and strict separation from static admin-token fallback.

### 4. Multi-target administration

- Manage multiple registered targets on a single Opermand server ([multi-target guide](multi-targets.md)) with per-target drafts, inactive policy preservation, and request isolation. Federation across separately installed independent server instances remains out of scope.

### 5. External orchestrator integration

- Confirm upstream common contracts and runtime integration manifests before wiring external orchestrators; do not substitute synthetic fixtures for live runtime verification.

### 6. Per-platform client file delivery

- Verify file staging and client receipt across supported MCP hosts and client platforms without fabricating URLs from opaque IDs or bypassing authentication.

### 7. Container & multi-architecture runtimes

- Continue verifying non-root, read-only root, dropped capabilities, and `no-new-privileges` container deployments across `amd64` and `arm64`, keeping Docker socket access out of the service container.

### 8. Explicit source execution & deterministic policy verification

- Maintain explicit `python-source-v1` source-bound execution in `opermand-ssh` and deterministic command policy rules in `opermand-domain` (see [historical design notes](jev-request-design.md)).
- Preserve per-target policies, `deny`/`sudo` constraints, in-memory source lifetime, and duplicate-execution protections across upgrades without forcing global thresholds.

### 9. Connection stability & re-authentication

- Continue diagnosing MCP/OAuth/proxy session expiration, network interruption, and host connection pool recovery without lowering authentication or approval boundaries and without automatically re-executing completed or unknown-outcome requests.

### 10. CLI approval & download workflows

- Enable listing pending approvals, inspecting targets and execution payloads, approving/rejecting, querying results, and downloading server-staged files from headless CLI sessions without exposing keys or tokens in shell history or logs.
- Keep approval, execution, server staging, and local saving strictly separated, and never auto-retry executions whose outcome is unknown.

### 11. Physical mobile device scope

- Responsive desktop and mobile viewport checks are verified via automated browser testing (Chromium, Firefox, WebKit); physical iOS/Android device and mobile Safari touch testing remain outside the standard automated scope.
