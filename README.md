# Opermand

**English** | [한국어](README.ko.md)

> Vendor-neutral MCP server for audited SSH command execution, out-of-context file transfer, and managed OS desktop control with human-in-the-loop approval.

[![Java real OpenSSH](https://img.shields.io/github/actions/workflow/status/jaeseongs95/Opermand/java-openssh.yml?branch=develop&label=Java%20OpenSSH&style=flat-square)](https://github.com/jaeseongs95/Opermand/actions/workflows/java-openssh.yml)
[![Release](https://img.shields.io/github/v/release/jaeseongs95/Opermand?style=flat-square)](https://github.com/jaeseongs95/Opermand/releases)
[![License](https://img.shields.io/badge/license-AGPL--3.0--or--later-blue?style=flat-square)](LICENSE)

```mermaid
flowchart LR
    Agent["Agent / MCP Host"] -->|MCP over HTTPS| Server["Opermand Server (Java 25)"]
    Owner["Owner Browser"] -->|Admin Portal HTTPS| Server
    Client["File Transfer Client"] -->|Direct HTTPS / UUID Staging| Server
    Server -->|Pinned SSH / SFTP| Targets["Linux & Windows Targets"]
    Server -->|Managed X11 / RFB| Desktops["Remote OS Desktops"]
```

## Features
- **Audited Command Execution**: Submit multiline Linux shell commands, Windows PowerShell commands, and explicit Python scripts with persistent operation IDs (`targets`, `submit`, `observe`), deterministic command policy rules, and configurable per-target queues and concurrency limits.
- **Out-of-Context File Transfer**: Stage files via direct HTTPS with private UUID references (`files copy`, `files move`, `files stat`, `files remove`) so binary payloads never pass through model context as base64.
- **Managed OS Desktop Control**: Open scoped desktop leases to observe frames, send keyboard/pointer input, and close sessions on configured Linux X11 or RFB targets.
- **Administrator Web Portal**: Attach, edit, toggle, test connectivity, and detach SSH targets dynamically without restarting, review pending approvals, manage command policies and capacity overrides, issue/revoke device tokens, inspect execution history, and reconcile interrupted operations.
- **Java 25 Multi-Module Server**: Built on Java 25 and Spring Boot 4 with H2-backed durable state, built-in expand/contract schema migrations, optional HashiCorp Vault secret resolution, and OIDC or token-based administrator authentication.

## Prerequisites
- **Server Runtime**: Java 25 (JDK 25 to build from source; JRE 25 or Docker to run).
- **SSH Targets**: Linux or Windows OpenSSH servers with pinned host keys (`tofu` or `strict` mode).
- **Optional**: Docker (for container builds via [docker/Dockerfile.java](docker/Dockerfile.java)), HashiCorp Vault over HTTPS, or an OIDC identity provider.

## Installation

### Build from source (Java 25)

```bash
git clone https://github.com/jaeseongs95/Opermand.git
cd Opermand/java
./gradlew --no-daemon :opermand-server:bootJar
```

### Build container image

```bash
docker build -f docker/Dockerfile.java -t opermand:4.3.4 .
```

## Quickstart

Generate two distinct high-entropy tokens (at least 16 characters each) and start the server on loopback:

```bash
export BRIDGE_MCP_TOKEN="replace-with-strong-mcp-token-32-chars"
export BRIDGE_ADMIN_TOKEN="replace-with-strong-admin-token-32-chars"
export BRIDGE_DATA_DIR="/var/lib/opermand"
java -jar java/opermand-server/build/libs/opermand-server.jar
```

Or run the container image as an unprivileged user (`10001:10001`):

```bash
docker run --rm -p 127.0.0.1:39124:39124 -p 127.0.0.1:39125:39125 \
  -e BRIDGE_MCP_TOKEN="replace-with-strong-mcp-token-32-chars" \
  -e BRIDGE_ADMIN_TOKEN="replace-with-strong-admin-token-32-chars" \
  -v opermand-data:/var/lib/opermand \
  opermand:4.3.4
```

Verify local health:

```bash
curl -fsS http://127.0.0.1:39124/health
```

Expected response:

```json
{"status":"UP"}
```

Connect your MCP client to `http://127.0.0.1:39124/mcp` (published behind protected HTTPS in production), refresh the tool list, and execute a command:

1. Call `targets({})` to retrieve enabled targets, their `revision`, and capabilities.
2. Call `submit` with a unique `operationKey`:

```json
{
  "kind": "command",
  "operationKey": "quickstart-hostname-0001",
  "target": "<target-id>",
  "expectedTargetRevision": "<revision-from-targets>",
  "command": "hostname"
}
```

3. Call `observe` with the returned `data.id` until the operation reaches a terminal state:

```json
{
  "id": "<request-id>",
  "waitMs": 0,
  "includeOutput": true
}
```

## Configuration

Core environment variables supported by Opermand 4.3.4:

| Env Var | Required | Default | Description |
| --- | :---: | --- | --- |
| `BRIDGE_MCP_TOKEN` | Yes | — | Primary bearer token for MCP clients (minimum 16 characters; must differ from `BRIDGE_ADMIN_TOKEN`) |
| `BRIDGE_MCP_AGENT_TOKENS` | No | `""` | Optional comma-separated `agentId=token` entries for per-agent MCP owner isolation (minimum 16 characters per token) |
| `BRIDGE_ADMIN_TOKEN` | Token mode | — | Administrator token when `BRIDGE_ADMIN_AUTH_MODE=token` (minimum 16 characters; `OWNER` role) |
| `BRIDGE_OPERATOR_TOKEN` | No | — | Optional scoped `OPERATOR` Admin API token for inspect/approve/deny operations (minimum 16 characters) |
| `BRIDGE_VIEWER_TOKEN` | No | — | Optional read-only `VIEWER` Admin API token (minimum 16 characters) |
| `BRIDGE_ADMIN_AUTH_MODE` | No | `token` | Administrator authentication mode (`token` or `oidc`) |
| `BRIDGE_ADMIN_ORIGIN` | No | `""` | Public `https://` origin of the administrator portal |
| `BRIDGE_MCP_PORT` | No | `39124` | Local listening port for the MCP endpoint |
| `BRIDGE_ADMIN_PORT` | No | `39125` | Local listening port for the administrator web portal and API |
| `BRIDGE_DATA_DIR` | No | Platform default | Durable storage directory for database, staged transfers, and audit logs |
| `BRIDGE_HOST_KEY_MODE` | No | `strict` | SSH host key verification mode (`strict` or `tofu`; pre-populate `known_hosts` or set `tofu` for first-connect onboarding) |
| `BRIDGE_UI_ENABLED` | No | `false` | Enables optional MCP Apps UI tools (`BRIDGE_UI_TOOL_PREFIX`, default `opermand_`) |
| `BRIDGE_TRANSFER_MAX_BYTES` | No | `67108864` | Maximum size per transferred file (64 MiB default) |
| `BRIDGE_TRANSFER_BUDGET_BYTES` | No | `536870912` | Shared staging storage budget across targets (512 MiB default) |
| `BRIDGE_VAULT_URL` | No | `""` | Optional `https://` HashiCorp Vault endpoint for secret references (`BRIDGE_VAULT_MOUNT`, default `secret`) |
| `BRIDGE_SOURCE_URL` | No | `""` | Optional `https://` Corresponding Source URL shown in the Admin UI footer and MCP instructions |

> **Upgrading from 2.x or 3.x**: Opermand `4.0.0` removes the legacy Agent CLI endpoints (`/api/agent-cli*`), `AGENT_CLI_*` operation kinds, Admin Console tab, and `agent_cli_request` table (`V17` migration), and introduces DB-backed dynamic SSH target server management (`V18`) with live hot-reload, hybrid credentials plus AES-256-GCM write-only vault storage, and live SSH connection testing from `/servers`. See [v4.0.0 Release Notes](docs/releases/v4.0.0.md), [v3.5.0 Release Notes](docs/releases/v3.5.0.md), [v3.4.3 Release Notes](docs/releases/v3.4.3.md), [v3.4.2 Release Notes](docs/releases/v3.4.2.md), [v3.4.1 Release Notes](docs/releases/v3.4.1.md), [v3.4.0 Release Notes](docs/releases/v3.4.0.md), [v3.3.0 Release Notes](docs/releases/v3.3.0.md), [v3.2.2 Release Notes](docs/releases/v3.2.2.md), [v3.2.1 Release Notes](docs/releases/v3.2.1.md), [v3.2.0 Release Notes](docs/releases/v3.2.0.md), [v3.1.0 Release Notes](docs/releases/v3.1.0.md), [v3.0.1 Release Notes](docs/releases/v3.0.1.md), [v3.0.0 Release Notes](docs/releases/v3.0.0.md), and [CHANGELOG.md](CHANGELOG.md) before upgrading.

## Security Model
- **Strict Separation of Boundaries**: MCP authentication, administrator authentication (`token` or `oidc`), target SSH account permissions, and optional remote desktop credentials are enforced independently.
- **Principal Isolation & Fail-Closed Defaults**: Transfer objects and desktop leases are scoped to their owning principal, optional UI tools default to disabled (`BRIDGE_UI_ENABLED=false`), container images run as non-root (`10001:10001`), and external secret stores require `https://`.
- **Rate Limiting & Safe Storage**: Authentication endpoints enforce scoped rate limits, and private files and environment updates enforce owner-only permissions and optimistic revision checks.
- **Vulnerability Reporting**: Do not report security issues in public GitHub issues. See [SECURITY.md](SECURITY.md) for private reporting and supported versions.

## Documentation

| Document | Description |
| --- | --- |
| [CHANGELOG](CHANGELOG.md) | Version history and upgrade summary ([한국어](CHANGELOG.ko.md)) |
| [v4.3.4 Release Notes](docs/releases/v4.3.4.md) | Latest 4.3.4 mobile approval/denial stability: race-free static-asset persistent session handling, iOS WebKit fingerprint alignment, bounded CSRF recovery, proxy HTML-intercept detection, bfcache/background sync, and inline per-card step-up/re-login prompts with 44px touch targets ([한국어](docs/releases/v4.3.4.ko.md)) |
| [v4.3.3 Release Notes](docs/releases/v4.3.3.md) | 4.3.3 dedicated `/updates` Admin UI menu, duplicate option SSOT consolidation, SVG/ICO favicons, cross-origin MCP route pinning, Windows command-grammar & embedded DB path hardening, and kernel-backed daemon lock/waiter fixes ([한국어](docs/releases/v4.3.3.ko.md)) |
| [v4.3.2 Release Notes](docs/releases/v4.3.2.md) | 4.3.2 command/path/environment and filesystem boundary hardening, atomic watch slots and multi-chunk polling fairness, and bounded daemon IPC, strict route matching, and cross-host wake lifecycle fixes ([한국어](docs/releases/v4.3.2.ko.md)) |
| [v4.3.1 Release Notes](docs/releases/v4.3.1.md) | 4.3.1 long-polling Antigravity sidecar relay, headless daemon lifecycle (`SessionStart` & `daemon --stop`), multi-slice Claude `--wait` & `mcp_server` matching, Codex server normalization, and daemon route credential isolation ([한국어](docs/releases/v4.3.1.ko.md)) |
| [v4.3.0 Release Notes](docs/releases/v4.3.0.md) | 4.3.0 async multiplexed `POST /api/operations/watch`, resident completion daemon & Antigravity sidecar relay, per-tool 24-tool MCP SHA-256 gate, and security/reliability hardening ([한국어](docs/releases/v4.3.0.ko.md)) |
| [v4.2.2 Release Notes](docs/releases/v4.2.2.md) | 4.2.2 cross-host idle completion wakeup (`CompletionWaker`), native Claude Code/Codex/Antigravity hook contracts, and fresh-install watcher fix ([한국어](docs/releases/v4.2.2.ko.md)) |
| [v4.2.0 Release Notes](docs/releases/v4.2.0.md) | 4.2.0 automatic client completion watcher & agent notifications (Claude Code, Codex, Antigravity) and 24-tool MCP contract alignment ([한국어](docs/releases/v4.2.0.ko.md)) |
| [v4.0.0 Release Notes](docs/releases/v4.0.0.md) | 4.0.0 dynamic target server management (`V18`), encrypted write-only vault, and Agent CLI removal (`V17`) ([한국어](docs/releases/v4.0.0.ko.md)) |
| [v3.5.0 Release Notes](docs/releases/v3.5.0.md) | 3.5.0 dedicated `/sessions` console, session/step-up/command hardening, and concurrency fixes ([한국어](docs/releases/v3.5.0.ko.md)) |
| [v3.4.3 Release Notes](docs/releases/v3.4.3.md) | 3.4.3 legacy `profiles.toml` upgrade compatibility & pre-migration validation hotfix ([한국어](docs/releases/v3.4.3.ko.md)) |
| [v3.4.2 Release Notes](docs/releases/v3.4.2.md) | 3.4.2 session, auth, command, SQL/LRU, installer hardening, and bilingual docs parity ([한국어](docs/releases/v3.4.2.ko.md)) |
| [v3.4.1 Release Notes](docs/releases/v3.4.1.md) | 3.4.1 OIDC `iat` fallback fix for providers omitting `auth_time` ([한국어](docs/releases/v3.4.1.ko.md)) |
| [v3.4.0 Release Notes](docs/releases/v3.4.0.md) | 3.4.0 persistent rotating admin sessions, one-click self-update, mobile History layout, and hardening ([한국어](docs/releases/v3.4.0.ko.md)) |
| [v3.3.0 Release Notes](docs/releases/v3.3.0.md) | 3.3.0 security hardening, strict host key default, scoped MCP tokens, and client packaging ([한국어](docs/releases/v3.3.0.ko.md)) |
| [v3.2.2 Release Notes](docs/releases/v3.2.2.md) | 3.2.2 OIDC browser session authorization fix for inspection and transfer APIs ([한국어](docs/releases/v3.2.2.ko.md)) |
| [v3.2.1 Release Notes](docs/releases/v3.2.1.md) | 3.2.1 Admin Console tabbed Servers view, Work cleanup, Device Token guide, and shutdown drain ([한국어](docs/releases/v3.2.1.ko.md)) |
| [v3.2.0 Release Notes](docs/releases/v3.2.0.md) | 3.2.0 Admin Console UI/UX overhaul, accessibility, and mobile navigation ([한국어](docs/releases/v3.2.0.ko.md)) |
| [v3.1.0 Release Notes](docs/releases/v3.1.0.md) | 3.1.0 OS keychain, console workflows, desktop MCP, packaging, and hardening ([한국어](docs/releases/v3.1.0.ko.md)) |
| [v3.0.1 Release Notes](docs/releases/v3.0.1.md) | 3.0.1 Admin UI localization and ergonomics fixes ([한국어](docs/releases/v3.0.1.ko.md)) |
| [v3.0.0 Release Notes](docs/releases/v3.0.0.md) | Detailed 3.0.0 highlights and 2.x upgrade guide ([한국어](docs/releases/v3.0.0.ko.md)) |
| [Security Policy](SECURITY.md) | Supported versions and private vulnerability reporting ([한국어](SECURITY.ko.md)) |
| [Contributing Policy](CONTRIBUTING.md) | Sole-copyright contribution policy and maintainer verification commands ([한국어](CONTRIBUTING.ko.md)) |
| [Client Installation](docs/client-install.md) | PC client setup, multi-origin `completion-watch.json`, and 3-host completion hooks ([한국어](docs/client-install.ko.md)) |
| [Architecture](docs/architecture.md) | System components and trust boundaries ([한국어](docs/architecture.ko.md)) |
| [Administrator Sign-In](docs/admin-login.md) | Token and OIDC browser authentication ([한국어](docs/admin-login.ko.md)) |
| [MCP Tool Contract](docs/mcp-tools.md) | Public tool schemas, operation states, and error codes ([한국어](docs/mcp-tools.ko.md)) |
| [Targets & Windows Guide](docs/multi-targets.md) | Multi-target profiles and [Windows OpenSSH setup](docs/windows-targets.md) ([한국어](docs/multi-targets.ko.md)) |
| [Desktops & Secrets](docs/desktop.md) | Managed GUI setup and [secret references](docs/secret-management.md) ([한국어](docs/desktop.ko.md)) |
| [GitHub Releases](https://github.com/jaeseongs95/Opermand/releases) | Published release archives and checksums |

## Development

```bash
cd java
./gradlew --no-daemon check checkDependencyLicenses
```

To run the optional headless Chromium UI integration suite against a local Playwright browser cache:

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

## License

Opermand (version 3.0.0 and later) is licensed under the [GNU Affero General Public License, version 3 or (at your option) any later version](LICENSE) (`AGPL-3.0-or-later`), subject to the Section 7 additional terms and Section 13 Corresponding Source offer notice in [ADDITIONAL-TERMS.en.md](ADDITIONAL-TERMS.en.md) ([한국어](ADDITIONAL-TERMS.ko.md)).

A separate commercial license is available from the copyright holder (`Jaeseong Song`). To preserve sole copyright ownership for dual licensing, this repository does not accept external pull requests or code contributions; see [CONTRIBUTING.md](CONTRIBUTING.md) ([한국어](CONTRIBUTING.ko.md)).

Releases up to and including `2.4.2` were published under the MIT License; MIT terms continue to apply only to copies of those previously published releases. Files carrying their own notices (`native/freerdp-input/` and `java/gradle/wrapper/`, `Apache-2.0`) retain their respective licenses.
