# Governance & Verification Principles

**English** | [한국어](GOVERNANCE.ko.md)

This document defines repository governance, change ownership, and verification boundaries for **Opermand**.

## Change & Contribution Governance

- **Maintainer & Copyright Policy**: Project direction, release signing, and security triage are managed by the repository maintainer. Contributions follow [CONTRIBUTING.md](CONTRIBUTING.md).
- **Architecture & Security Boundaries**: Core domain, application, desktop, SSH, storage, web, and client module boundaries are documented in [Architecture](docs/architecture.md) and automatically enforced via `:opermand-arch-checks`.
- **Fail-Closed Defaults**: Administrator authentication (`token` / `oidc`), MCP per-agent scoping, strict SSH host key verification (`BRIDGE_HOST_KEY_MODE=strict`), owner-only private storage, and command/path safety policies are enforced fail-closed by default.

## Verification Evidence Discipline

- **Exact Build & Test Scope**: All release and security claims require concrete command output tied to the current repository revision across unit tests, Java architecture checks, Admin UI Node 24 JS unit tests, Playwright UI integration tests, real Linux/Windows OpenSSH execution tests, OS packaging smoke checks, and SonarQube quality gate verification.
- **No Extrapolation Across Environments**: Synthetic fixtures or mock transport checks do not substitute for live OpenSSH execution, live OIDC provider login, or real OS desktop rendering/input checks. Each capability is reported only at the scope actually executed and observed.
- **Coordinated Security Disclosure**: Security vulnerabilities are reported privately through [SECURITY.md](SECURITY.md) rather than public issues or public documentation.
