# Linux Server Installation and Operations Guide

**English** | [한국어](install-workflow.ko.md) · [README](../README.md)

Opermand 4.x can be installed via a Java 25 executable JAR, Debian/Ubuntu (`.deb`) or RPM (`.rpm`) packages, and a `systemd` service.

## 1. Prerequisites

- Java Runtime Environment (Java 25 or later required)
- A `systemd`-based Linux distribution (Ubuntu 22.04/24.04, Debian 12, RHEL 9, etc.)
- Pre-registered remote target host key file (`known_hosts`): Because the default host key policy is `BRIDGE_HOST_KEY_MODE=strict`, you must pre-register target host public keys in `/var/lib/opermand/known_hosts` or explicitly configure trust settings.

## 2. Package or Script Installation

### A. Build and Install the `.deb` Package (Debian / Ubuntu)

```bash
./packaging/debian/build-deb.sh
sudo dpkg -i build/packages/opermand_*.deb
```

### B. Build and Install the `.rpm` Package (RHEL / Rocky / Fedora)

```bash
./packaging/rpm/build-rpm.sh
sudo dnf install build/packages/opermand-*.rpm
```

### C. Unified Install Script for Generic Linux Distributions

```bash
sudo SHA256_EXPECTED="<64-char-sha256>" bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

On systems with restricted `sudoers` policies that disallow inline environment assignments without `SETENV`, pass the variable through `env` instead:

```bash
sudo env SHA256_EXPECTED="<64-char-sha256>" bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

To run pre-flight verification only, set `DRY_RUN=true`:

```bash
DRY_RUN=true bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

The installation script applies the following security configuration:
- Creates an unprivileged system account (`opermand:opermand`, `/usr/sbin/nologin`)
- Creates the data directory (`/var/lib/opermand`) with owner-only permissions (`0700`, `opermand:opermand`) and the configuration directory (`/etc/opermand`) with `0750` (`root:opermand`) permissions
- Creates the environment variable file (`/etc/opermand/opermand.env`) with owner-only permissions (`0600`)
- Installs the [systemd service definition](../packaging/debian/opermand.service) to `/etc/systemd/system/opermand.service` (with `NoNewPrivileges=yes`, `ProtectSystem=strict`, and `PrivateTmp=yes` enabled)

## 3. Required Environment Variables (`/etc/opermand/opermand.env`)

Before starting the service, populate `/etc/opermand/opermand.env` with unique tokens of at least 16 characters and your target configuration:

- `BRIDGE_MCP_TOKEN`: Default Bearer token for MCP clients
- `BRIDGE_MCP_AGENT_TOKENS`: Per-agent independent MCP token list (`agentId=token,...` format)
- `BRIDGE_ADMIN_TOKEN`: Full-privilege administrator Bearer token or token sign-in key
- `BRIDGE_OPERATOR_TOKEN` *(optional)*: Operator token restricted to approve/deny/reconcile/desktop control
- `BRIDGE_VIEWER_TOKEN` *(optional)*: Read-only viewer token (blocks `/api/environment`, `/api/maintenance/**`, and state-changing requests)
- `BRIDGE_STEP_UP_WINDOW_SECONDS`: Re-authentication window in browser sessions for high-risk approvals (default `900` seconds)
- `BRIDGE_HOST_KEY_MODE`: Host key verification mode (default `strict`, optional `tofu`)
- `BRIDGE_CONFIG_PATH`: Path to the SSH profile TOML file
- `BRIDGE_TARGETS`: JSON array of target hosts (Linux targets can optionally specify an `"allowedRoot"` path restriction)

## 4. Starting the Service and Checking Status

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now opermand.service
sudo systemctl status opermand.service
```

Local health check:

```bash
curl -fsS http://127.0.0.1:39124/health
```

Expected response:

```json
{"status":"UP"}
```
