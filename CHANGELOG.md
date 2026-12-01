# Changelog

**English** | [한국어](CHANGELOG.ko.md)

All notable changes to **Opermand** (formerly SSH Approval Portal) are documented in this file.

The format follows [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [3.0.1] - 2026-12-01

> Detailed EN/KO release notes for `v3.0.1` are available in [docs/releases/v3.0.1.md](docs/releases/v3.0.1.md) ([한국어](docs/releases/v3.0.1.ko.md)).

### Highlights
- **Automatic Browser Language Detection & Switcher**: Automatically applies Korean (`ko`) or English (`en`) from browser language settings on first visit while providing persistent `Auto` / `한국어` / `English` selection in the topbar and Preferences view.
- **Complete Admin UI Localization**: Translated navigation, banners, version/session pills, all 9 administration views, timestamps, operation states/kinds, and API `Accept-Language` headers.

### Added
- **Browser i18n Module (`assets/i18n.js`)**: Locale detection, `opermand.lang` persistence, synchronized `en`/`ko` dictionaries, and localized formatting helpers.
- **Pre/Post-Auth Topbar Language Selector**: Always-visible `#topbar-lang` control synchronized with `/preferences` and browser `languagechange` events.

### Fixed
- **Mobile Card Overflow & Input Guards**: Wrapped long 48-character operation IDs on narrow screens, added `.table-wrap` horizontal scrolling, prevented premature Enter submission during Korean IME composition, and locked mutation buttons during requests.

## [3.0.0] - 2026-12-01

> Detailed EN/KO release notes for `v3.0.0` are available in [docs/releases/v3.0.0.md](docs/releases/v3.0.0.md) ([한국어](docs/releases/v3.0.0.ko.md)).

### Highlights
- **Java 25 / Spring Boot 4 Multi-Module Server**: Rebuilt the server platform in Java 25 with modular domain, storage, SSH/SFTP, desktop, web, migration, and client layers.
- **MCP 3.0 Tool Contract**: Standardized operation keys across command execution, file placement, and desktop leases, updated UI tool prefix to `opermand_`, and added deterministic command policy evaluation.
- **Defense-in-Depth Hardening**: Added non-root container defaults, per-principal transfer and desktop lease isolation, minimum token entropy enforcement, scoped authentication rate limiting, and atomic integrity-checked environment editing.
- **License Transition (`AGPL-3.0-or-later`)**: Adopted `AGPL-3.0-or-later` starting from `3.0.0`, including configurable Corresponding Source notices (`BRIDGE_SOURCE_URL`).

### Upgrading & Breaking Changes
- **Runtime**: Opermand `3.0.0` requires Java 25 (`JDK 25` to build, `JRE 25` or the `docker/Dockerfile.java` image to run).
- **MCP Contract 3.0**: Clients must refresh cached MCP tool definitions. `files` and `desktop-open` now require `operationKey`, and optional UI tools default to disabled (`BRIDGE_UI_ENABLED=false`, prefix `opermand_`).
- **Removed Configuration Keys**: Legacy Cloudflare Access header keys (`BRIDGE_ACCESS_*`), model-assisted evaluation keys (`BRIDGE_JEV_*`, `JEV_API_KEY`, `BRIDGE_COMMAND_AUTOMATION`), `BRIDGE_OIDC_OWNER_EMAILS`, `BRIDGE_OIDC_JWKS_URL`, `BRIDGE_AUDIT_PATH`, and `BRIDGE_TRANSFER_ROOT` have been removed. Use `BRIDGE_ADMIN_AUTH_MODE` (`token` or `oidc` with `BRIDGE_OIDC_OWNER_SUBJECT`) and `BRIDGE_DATA_DIR`.
- **Token Requirements**: `BRIDGE_MCP_TOKEN` and `BRIDGE_ADMIN_TOKEN` must each be at least 16 characters and must be distinct.

### Added
- **Multi-Module Java 25 Architecture**: Added dedicated `opermand-domain`, `opermand-app`, `opermand-store`, `opermand-ssh`, `opermand-desktop`, `opermand-web`, `opermand-migrate`, `opermand-server`, and `opermand-client` modules.
- **Administrator Web Portal Enhancements**: Added OIDC sign-in support, device token management, interrupted-operation reconciliation controls, and Corresponding Source footer display (`BRIDGE_SOURCE_URL`).
- **Managed RFB Desktop Adapter**: Added pure-Java RFB desktop session support alongside managed X11 sessions.
- **Legacy History Migration Tooling**: Added deterministic schema migrations and legacy history migration utilities preserving source evidence.

### Changed
- **Deterministic Command Policy**: Command authorization is evaluated strictly by per-target deterministic allow/deny rules without external model calls.
- **Unified Persistent Storage**: Consolidated database, audit records, and staged transfer storage under `BRIDGE_DATA_DIR`.
- **Container Runtime Image**: Added a Java 25 multi-stage container image (`docker/Dockerfile.java`) running as non-root (`10001:10001`) with `BRIDGE_UI_ENABLED=false`.

### Removed
- **Cloudflare Access Header Mode**: Replaced with native `token` and `oidc` administrator authentication modes.
- **Model-Assisted Command Evaluation (Jev)**: Removed in favor of deterministic command policies.

### Security
- **Principal Isolation**: Scoped staged file transfers and desktop leases to their owning principal across admin and MCP boundaries.
- **Credential & Endpoint Hardening**: Enforced minimum 16-character distinct MCP/Admin tokens, HTTPS-only external Vault URLs, and flat Vault mount validation.
- **Scoped Authentication Rate Limiting**: Applied source-scoped throttling across login, bearer admin, and MCP authentication endpoints with trusted loopback proxy resolution.
- **Safe Local File Operations**: Enforced owner-only file permissions, size caps, symlink refusal, and optimistic HMAC revision checks for environment configuration updates.
- **Strict Tool Input Validation**: Validated numeric parameters within exact protocol bounds before dispatch.

## [2.4.2] - 2026-11-09

### Fixed
- **Desktop Sessions**: Improved managed Linux desktop session initialization in environments with restricted temporary workspace permissions.
- **Installer & Deployment**: Preserved shared temporary directory permissions required by desktop runtimes during installation and deployment.
- **Admin Web UI**: Rendered localized Korean and English error messages for desktop startup failures.

## [2.4.1] - 2026-11-09

### Changed
- **Administrator & Card UI**: Refined layout clarity, responsiveness, and workflow ergonomics across the admin portal and approval cards.
- **Completion Delivery**: Aligned host-specific completion hooks with active agent sessions.

### Fixed
- **Completion Auto-Watch**: Resolved edge cases in background completion rewake handling and terminal observation suppression.

## [2.4.0] - 2026-11-08

### Added
- **Unified `portal-files` CLI**: Consolidated file transfer, environment diagnostics, and completion watching into a single client entry point.
- **Release Update Check**: Added version update status checks in the administrator portal.
- **Subagent Hook Isolation**: Isolated subagent completion hook events from parent sessions.

### Changed
- **Completion Protocol**: Made completion acknowledgments vendor-independent, paused waiters during active turns, and suppressed redundant watches after terminal observation.

### Fixed
- **Client Reinstall & Maintenance Recovery**: Improved recovery for missing local marketplace directories and maintenance lock transitions.

## [2.3.3] - 2026-11-06

### Fixed
- **Windows File Downloads**: Enforced target SSH account read permissions without modifying ACLs or ownership.
- **History Import Validation**: Checked key, ID, and content conflicts across the full import source before writing.
- **SSH Output Teardown**: Completed output channel cleanup when commands exit during slow output storage.

### Security
- **Least-Privilege File Reads**: Prevented Windows downloads from exceeding the target SSH account's filesystem permissions.

## [2.3.2] - 2026-11-06

### Added
- **Versioned Client Installer**: Added dry-run-by-default installation, TEST/PROD launchers, and native hook setup for Codex, Claude Code, and Antigravity.
- **Claude Code Marketplace Upgrades**: Added official CLI upgrade flow preserving unrelated plugins and settings.

### Fixed
- **Localization & Desktop Input Races**: Fixed inherited translation keys, unified locale formatting, preserved drafts and focus across screen refreshes, serialized in-flight desktop inputs in FIFO order, and closed remote desktop sessions before logout.

## [2.3.0] - 2026-11-06 (Pre-release)

> Superseded by stable release `2.3.2`.

### Added
- Introduced automated versioned client installation, locale formatting improvements, and desktop input race protections.

## [2.2.1] - 2026-11-06

### Added
- **Completion Hooks & Durable Inbox**: Added out-of-band completion watching, local SQLite inbox storage, and explicit receipt/claim acknowledgments for Codex and Claude Code.

### Fixed
- **2.x Upgrade Continuity**: Fixed deployment version checks to recognize subsequent stable 2.x releases while preserving data and credentials.

## [2.0.0] - 2026-11-05

### Added
- **Vendor-Neutral 2.0 MCP Contract**: Introduced persistent operation IDs (`targets`, `submit`, `observe`), multiline Linux/Windows execution, long-running and concurrent commands, out-of-context direct HTTPS file transfer with UUID staging, and managed Linux X11 / Windows RDP desktop tools.

## [1.7.5] - 2026-11-02

### Fixed
- **MCP Output Schema Compatibility**: Updated `get-client-setup` output schemas for cross-compatibility with both JSON Schema draft-07 and draft 2020-12.

## [1.7.4] - 2026-11-02

### Added
- **Capability-Aware Setup & Diagnostics**: Added vendor-neutral `get-client-setup` guidance and step-by-step local `doctor` diagnostics.

[Unreleased]: https://github.com/jaeseongs95/Opermand/compare/v3.0.1...develop
[3.0.1]: https://github.com/jaeseongs95/Opermand/compare/v3.0.0...v3.0.1
[3.0.0]: https://github.com/jaeseongs95/Opermand/compare/v2.4.2...v3.0.0
[2.4.2]: https://github.com/jaeseongs95/Opermand/compare/v2.4.1...v2.4.2
[2.4.1]: https://github.com/jaeseongs95/Opermand/compare/v2.4.0...v2.4.1
[2.4.0]: https://github.com/jaeseongs95/Opermand/compare/v2.3.3...v2.4.0
[2.3.3]: https://github.com/jaeseongs95/Opermand/compare/v2.3.2...v2.3.3
[2.3.2]: https://github.com/jaeseongs95/Opermand/compare/v2.3.0...v2.3.2
[2.3.0]: https://github.com/jaeseongs95/Opermand/compare/v2.2.1...v2.3.0
[2.2.1]: https://github.com/jaeseongs95/Opermand/compare/v2.0.0...v2.2.1
[2.0.0]: https://github.com/jaeseongs95/Opermand/compare/v1.7.5...v2.0.0
[1.7.5]: https://github.com/jaeseongs95/Opermand/compare/v1.7.4...v1.7.5
[1.7.4]: https://github.com/jaeseongs95/Opermand/compare/v1.7.3...v1.7.4
