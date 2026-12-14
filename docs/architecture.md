# Architecture and Trust Boundaries

**English** | [한국어](architecture.ko.md) · [README](../README.md)

This document describes the modular Java 25 architecture, public MCP contract, storage durability, desktop control boundaries, and verification gates in **Opermand**.

## Java 25 Modules & Layering

| Module (`java/`) | Responsibility | Dependency Boundary |
| --- | --- | --- |
| `opermand-domain` | Operation/approval state transitions, scheduling invariants, command/path rules, digests, and strong value types | Zero direct filesystem, HTTP, database, or host SDK access. |
| `opermand-app` | Application use cases across operations, file staging/transfers, targets, capacity, desktop leases, audit, and storage ports | Orchestrates domain policies and injected ports; zero HTTP/MCP framework dependencies. |
| `opermand-desktop` | Desktop session leases, remote Linux `Xvnc` endpoint coordination, and bounded pure-Java RFB 3.8 client (`io.xpipe:vernacular`) | Depends on domain/app ports and SSH channel forwarding only. |
| `opermand-ssh` | Strict SSH host key verification, connection pooling, command execution, SFTP transfer, and Windows PowerShell helpers | Isolates SSH transport libraries behind application ports. |
| `opermand-store` | Spring Data JDBC repositories, embedded H2 default (or user-supplied JDBC driver such as PostgreSQL), built-in ANSI SQL schema migration runner (`db/expand`), private encrypted secret vault, and artifact storage | Owner-only permissions (`PosixPrivateStorage` / `AclPrivateStorage`), parameterized queries, and transaction boundaries. |
| `opermand-migrate` | Standalone 2.x SQLite → 3.0+ migration CLI (`opermand-migrate.jar`, the only module bundling `sqlite-jdbc`) and settings contract migration checks | Separated from live request serving; depends only on `opermand-store` and `opermand-domain`. |
| `opermand-web` | Spring Web static admin UI assets (`java/opermand-web/src/main/resources/static/`), localization catalog (`assets/i18n.js`), CSRF/Origin guards, and persistent session cookies | Tested via Node 24 JS unit suites and Playwright UI tests. |
| `opermand-server` | Spring Boot 4 composition root, 24 MCP tools + SHA-256 description integrity gate, HTTP APIs, OIDC/token auth, and packaging | Wires all server modules and enforces fail-closed security defaults. |
| `opermand-client` | Distributed `opermand-client.jar` PC uploader, completion inbox, resident batch-watch daemon, Antigravity sidecar relay, and host hooks | Depends only on `opermand-domain` (`SafeFilesystem`, monotonic timers, local IPC). |
| `opermand-arch-checks` | ArchUnit and source rules (`A-DIR`, `A-CYCLE`, `A-ENV`, `A-JSON`, `A-THREAD`, `A-UTIL`, `A-SWALLOWED-CATCH`) | Executed on every Gradle `check` run. |

## MCP Tools & Approval Boundaries

Opermand exposes 24 neutral MCP tools (`contractVersion: "2.0"`):

| Tool group | Contract |
| --- | --- |
| `targets` | Queries target revisions, capabilities, file policies, and execution limits. |
| `submit` | Submits `command`, explicit Python `source`, or `download` pinned to `operationKey` and optional `expectedTargetRevision`. |
| `observe`, `cancel` | Polls operation status/paginated sanitized output and requests cancellation without implicit replay. |
| `artifact-begin`, `artifact-chunk`, `artifact-status`, `artifact-finish`, `artifact-read` | Bounded chunked base64 staging and approved download snapshot reads. |
| `files` | Owner-staged UUID `stat`, `copy`, `move`, and temporary `remove`. |
| `desktop-open`, `desktop-status`, `desktop-observe`, `desktop-input`, `desktop-close` | Framebuffer PNG observation and monotonic sequenced input over SSH `direct-tcpip`. |
| `show-*` & `ui-*` (optional UI flag) | Three card openers and six owner-app-only UI mutation tools with private `_meta.ui` isolation. |

For PC files, the standalone `opermand-client.jar` streams chunks directly over owner-authenticated HTTPS (`/api/artifacts`) and returns only a UUID for `files`; see [Client File Guide](client-files.md) and [MCP Tool Contract](mcp-tools.md).

## Durable Execution, Capacity & File Lifetime

- **Persistent Operations & Scheduler**: Operations progress through explicit durable state transitions before remote dispatch. On restart, in-flight `starting`, `running`, and `terminating` work transitions to `unknown` and is never auto-replayed.
- **Runtime Capacity Overrides**: Global (`queueCapacity`, `maxConcurrency`) and per-target capacity overrides use optimistic revision compare-and-set APIs (`/api/capacity`).
- **Artifacts & Staging Limits**: Single-file upload maximum is 64 MiB (default staging budget 512 MiB, approval TTL 1 hour, download ticket TTL 10 minutes). Historical deployment and migration references remain archived in [Deployment Guide](deployment-180.md).

## Real OS Desktops

The operational remote desktop path is Admin UI or MCP → `opermand-desktop` → pure-Java RFB 3.8 client (`io.xpipe:vernacular` with fail-closed security/dimension bounds) → SSH `direct-tcpip` loopback forward. Operational sessions use pure-Java RFB 3.8 only, connecting to existing loopback RFB sessions or isolated per-lease remote Linux `Xvnc` sessions. The isolated FreeRDP `AGNI` control-channel source under [`native/freerdp-input/`](../native/freerdp-input/README.md) is kept solely as an optional, deferred reference builder for post-3.0 Windows RDP work and is excluded from default JAR, Debian, RPM, and Windows distributions; see [External Programs](external-programs.md) and [Real GUI Desktop](desktop.md).

## Administrator UI, Authentication & Localization

Administrator authentication supports `token` (default) and single-owner `oidc` (`sub`) with Spring Security sessions (`HttpOnly; Secure; SameSite=Strict`). Admin UI localization (`java/opermand-web/src/main/resources/static/assets/i18n.js`) supports Korean (`ko`) and English (`en`) with BCP 47 normalization and `Intl` formatting; see [Internationalization](i18n.md).

## Verification Gates

Verification covers Java unit/integration suites (`./gradlew --no-daemon check checkDependencyLicenses`), ArchUnit architectural checks, Node 24 JS Admin UI tests (`node --test java/opermand-web/src/test/js/*.mjs`, pinned via `.nvmrc`), Playwright browser suites (`:opermand-server:uiPlaywrightTest`), Linux/Windows OpenSSH live server workflows, OS packaging smoke workflows, and SonarQube Quality Gate verification.
