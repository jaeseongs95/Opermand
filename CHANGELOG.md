# Changelog

**English** | [한국어](CHANGELOG.ko.md)

All notable changes to **Opermand** (formerly SSH Approval Portal) are documented in this file.

The format follows [Keep a Changelog 1.1.0](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [4.5.4] - 2026-12-26

> Detailed EN/KO release notes for `v4.5.4` are available in [docs/releases/v4.5.4.md](docs/releases/v4.5.4.md) ([한국어](docs/releases/v4.5.4.ko.md)).

### Security
- **Command-Policy, OAuth & API Input Hardening**: Expanded fail-closed dynamic-argument inspection in POSIX shell policy parsing, unified Windows denylist matching with hidden-Unicode and linear-time CLIXML hardening, enforced strict HTTPS `__Host-` handoff cookies and earlier browser origin filtering, applied strict JSON integer/array validation across admin and OAuth APIs, and moved OAuth rate limiting ahead of manual JSON parsing while rejecting query-string credentials.
- **Pre-I/O Link-Chain Validation & Credential Hygiene**: Verified raw and normalized ancestor link chains before OS I/O across storage vaults, migration tools, and client filesystem entry points; enforced bearer token validation and exception message redaction across CLI/daemon HTTP transports; scrubbed sensitive inherited environment variables in client child processes; and hardened Windows service script path checks.

### Changed
- **Concurrency, Storage & Lifecycle Reliability**: Separated target post-commit cleanup from database transactions, serialized OAuth signing-key ring updates, added striped JVM + OS file locking and atomic reloads to the attachment keyring, batched large SQL lookup queries, capped retained environment-file backups, ensured Windows services complete asynchronous shutdown reliably, added O(1) bounded inbox compaction in `opermand-client`, and aligned `4.5.4` packaging and bilingual documentation.
- **Build, Wiring & Runtime Boundaries**: Upgraded to Gradle `9.9.4`, Spring Boot `4.1.4`, Spring AI `2.0.4`, Jackson `2.23.1` / `3.3.1`, H2 `2.6.260`, Objenesis `3.6` (test), Tomcat `11.0.30`, and Bouncy Castle `1.87`, and excluded the unused `android-json` transitive dependency; migrated dependency license checks to the parallel-safe `opermand.license-check` convention plugin (`java/build-logic`, per-subproject collection + root aggregation); added opt-in PostgreSQL 18 Docker verification (`:opermand-store:externalDbmsTest`; product JARs and default `./gradlew check` remain H2-only); adopted explicit Spring bean wiring with stricter UTF-8/startup/shutdown/scheduling bounds and cross-platform data-directory colon validation; and renamed templated Windows remote scripts to `.ps1.tmpl` with strict UTF-8 decoding and stream/process disposal.

### Fixed
- **Admin Console, MCP Card & Operational Edge Cases**: Completed frozen enum contracts and prototype-safe lookups in Admin Console scripts, fixed MCP card job-switch resets and upload progress retention across re-renders, guarded OAuth polling/step-up button states and device revocation handling, improved unknown CLI flag and interrupted child-process cleanup, prevented orphan signing keys on bootstrap races, and refined migration recovery and self-update redirect diagnostics.
- **SFTP Cancel, Mobile Viewport & Client Fail-Closed Fixes**: Fixed SFTP cancel close-packet ordering and deduplication (at most one close packet, none after stop grace), kept inline card feedback inside the mobile viewport, and made `opermand-client` fail closed when storage lacks POSIX or ACL support.

## [4.5.3] - 2026-12-14

> Detailed EN/KO release notes for `v4.5.3` are available in [docs/releases/v4.5.3.md](docs/releases/v4.5.3.md) ([한국어](docs/releases/v4.5.3.ko.md)).

### Security
- **OAuth 2.1 Validation, Rate-Limiter Bounds & Bouncy Castle Alignment**: Hardened OAuth JWT segment decoding against malformed inputs, capped dynamic client registration rate-limiter entries, bounded signing-key audit notes, strengthened revocation and policy auditing, and aligned the Bouncy Castle provider to `1.86` across all subprojects.
- **Non-Link File Opens, Local-Path Guards & Ephemeral Secret Zeroization**: Enforced `NOFOLLOW_LINKS` opens and strict UTF-8 decoding across artifact storage, secret stores, migration inputs, backup restores, and client watch/state/inbox paths; added proactive local-path validation for target secret roots; tightened Windows reserved-device and alternate-data-stream checks in service installers; and encoded ephemeral VNC passwords via `CharBuffer` with immediate zeroization.
- **Managed Desktop Teardown Quoting**: Hardened shell quoting for managed remote `Xvnc` teardown commands and enforced typed desktop session states.

### Changed
- **JDK 25 Standard APIs & Architecture Guards**: Replaced OS-name sniffing, null-device wrappers, and external ACL shell invocations with standard JDK 25 filesystem views and capability detection, and extended ArchUnit rules across test/build sources with an explicit native-boundary allowlist.
- **Typed Domain, API & Admin Console Contracts**: Promoted shared authentication and host-key modes to domain enums, extracted typed admin HTTP error code and client IPC/WAL/watch enums, and froze backend-contract and UI-state enums across all Admin Console JavaScript modules.
- **Exception Diagnostics, Hot-Path Performance & CI Release Automation**: Preserved exception causes and attached suppressed cleanup failures end to end, replaced control-flow exceptions in shell grammars and the command-line importer, introduced typed file-size-limit exceptions, precompiled hot-path session/OAuth regular expressions, automated atomic bilingual GitHub Releases with SLSA provenance in `.github/workflows/release.yml`, and aligned bilingual architecture, desktop, external-program, and contributor docs.

### Fixed
- **Admin Console OAuth Styling, Failure Logging & Test Fixtures**: Refined OAuth table wrapping, auxiliary styles, i18n keys, and device observation scope; ensured release-check and output-sink failures log full diagnostics; unified Windows NTFS junction test helpers; and hardened Windows metadata-preserving replacement exit handling and Linux OverlayFS test compatibility.

## [4.5.2] - 2026-12-13

> Detailed EN/KO release notes for `v4.5.2` are available in [docs/releases/v4.5.2.md](docs/releases/v4.5.2.md) ([한국어](docs/releases/v4.5.2.ko.md)).

### Upgrading & Breaking Changes
- Startup automatically applies the `V22` expand migration across all supported databases to record first authorization timestamps on OAuth clients and OAuth consent audit actions.
- All `/api/oauth/**` endpoints and OAuth environment-key updates through `/api/environment` now require an interactive owner browser session with step-up re-authentication (`403 FORBIDDEN` for static bearer tokens).
- Enabling OAuth or saving OAuth addresses enforces consistent MCP resource URLs, origin separation between the MCP resource host and the Admin authorization host, and an `/oauth/authorize` authorization path.

### Security
- **MCP Origin & Throttle Isolation**: Enforced immediate `403 ORIGIN_REJECTED` responses for disallowed `Origin` or cross-site fetch metadata independently of bearer-token checks, excluded requests without a bearer token from throttling, and isolated unlisted-host throttle scopes.
- **Browser-Session-Only OAuth Administration & Consent Audit (`V22`)**: Restricted every `/api/oauth/**` endpoint and OAuth key mutation on `/api/environment` to interactive owner browser sessions with step-up checks, and recorded consent approvals and denials atomically in the audit log.
- **DCR & Emergency Revocation Hardening**: Enforced DCR redirect-host allowlist checks on consent denial (suppressing external redirects when disallowed) and authorization-code exchange, validated DCR client names before whitespace trimming, tightened host allowlist and revocation-reason Unicode validation, and updated **Disconnect all** to revoke pending consents, unconsumed authorization codes, and active token families atomically in forward causal order.
- **Windows NTFS Metadata Preservation on Overwrite**: Replaced existing Windows target files during `overwrite=true` uploads using Win32 `ReplaceFile` with ancestor/target reparse-point checks and backup rollback so explicit NTFS DACLs, owner, mandatory integrity labels, and creation times are preserved.

### Changed
- **OAuth URL Cross-Validation & Diagnostics**: Unified three-way OAuth URL validation across startup and runtime updates and added warning logs and `error_description` details on DCR redirect-host rejection.
- **Dependency Verification & CI Reliability**: Completed pinned `sha256` checksums in `java/gradle/verification-metadata.xml` alongside PGP signatures, decoupled BOM version properties from `java/gradle.properties` to preserve CI Gradle caches across version bumps, added bounded exponential retries across workflows, and updated `CONTRIBUTING(.ko).md`.

### Fixed
- **Active Dynamic Client Retention (`V22`)**: Preserved previously authorized active DCR clients during routine unused-client pruning.
- **Admin Console OAuth UX & Container Test Compatibility**: Preserved `?tab=` query parameters across token login redirects, refined the disabled admin OAuth notice wording, cleaned up client-files documentation headings, and fixed Linux OverlayFS storage test compatibility.

## [4.5.1] - 2026-12-12

> Detailed EN/KO release notes for `v4.5.1` are available in [docs/releases/v4.5.1.md](docs/releases/v4.5.1.md) ([한국어](docs/releases/v4.5.1.ko.md)).

### Changed
- **OAuth Admin Page Tabs**: The `/oauth` page now groups its sections into the same pill tabs as Settings and Servers: On/off & addresses, Token policy, Clients, Connections and Signing keys. A pending consent request and the admin-OAuth-off notice stay above the tabs, the open tab is kept after each action, and `/oauth?tab=<name>` opens a tab directly.
- **Documentation**: The OAuth (OIDC & HTTPS) and environment editor guides now point to the tab names and `/oauth?tab=` links, and the OAuth guide no longer cites internal decision-record numbers.

### Fixed
- **Static MCP Tokens on Any MCP Host Name**: Since v4.4.0 the MCP port refused requests whose `Host` was neither loopback, the `BRIDGE_ADMIN_ORIGIN` host nor (with OAuth on) the `BRIDGE_OAUTH_PUBLIC_URL` host with `403 ORIGIN_REJECTED`, before checking the token. A reverse proxy that forwards the public MCP name, as in the documented Caddy setup, therefore broke every static-token client after upgrading from v4.3.x without OAuth. A request that carries a valid `BRIDGE_MCP_TOKEN` or `BRIDGE_MCP_AGENT_TOKENS` value is now accepted on any host, as before v4.4.0. Requests without a token, with a wrong token or with an OAuth access token, and the unauthenticated `/health`, still need an allowed host.
- **MCP Public Address While OAuth Is Off**: Turning OAuth off (or a Mixed setting with MCP OAuth off) no longer makes the MCP port refuse every request addressed to the `BRIDGE_OAUTH_PUBLIC_URL` host with `403 ORIGIN_REJECTED`. Since v4.5.0 the `/oauth` tab can switch OAuth off at runtime and the choice survives restarts, so one click cut off remote MCP clients, static-token clients included. The public host now stays allowed in every mode: the OAuth endpoints answer `404` while OAuth is off, as documented, and the static `BRIDGE_MCP_TOKEN` keeps working.

## [4.5.0] - 2026-12-12

> Detailed EN/KO release notes for `v4.5.0` are available in [docs/releases/v4.5.0.md](docs/releases/v4.5.0.md) ([한국어](docs/releases/v4.5.0.ko.md)).

### Upgrading & Breaking Changes
- `BRIDGE_OAUTH_ENABLED`, `BRIDGE_ADMIN_OAUTH_ENABLED` and the three OAuth addresses are now written to the managed override file when changed from the `/oauth` tab, and that file overrides the values in `opermand.env`. Set `BRIDGE_OAUTH_FORCE_OFF=true` in `opermand.env` to keep OAuth off regardless.
- Existing DCR clients that redirect to a non-loopback `https` host stop receiving new authorizations until that host is added to `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS` (Settings · ENV or the `/oauth` policy form). Issued tokens keep working.

### Security
- **Dynamic Client Registration Hardening**: Restricted DCR clients to loopback redirect URIs unless the exact `https` host is listed in the new runtime key `BRIDGE_OAUTH_DCR_REDIRECT_HOSTS` (checked at registration, authorization and approval), limited DCR `client_name` to 64 characters without control, format or bidirectional characters, bound each consent decision to the `consentId` the owner was shown (`409 OAUTH_CONSENT_CHANGED` otherwise, nothing consumed), capped pending consents at 16 per client under a process lock alongside an atomic DCR client cap, and revoked DCR clients that never completed an approval 24 hours after registration. The consent card now labels DCR names as unverified, shows the redirect host prominently and names it on the approval button.

### Added
- **OAuth On/Pause/Off and Address Management in the Admin Console (`V21`)**: The `/oauth` tab now has an OAuth on/off card that switches between On, Paused and Off without a restart, edits the three OAuth addresses while OAuth is off, shows pending-consent and DCR-client capacity, and offers Clear pending consents, Remove unused clients and Disconnect all (with a required reason). Every action requires step-up re-authentication and leaves an audit event (`oauth-state-changed`, `oauth-pending-consents-cleared`, `oauth-unused-dcr-cleaned`, `oauth-all-grants-revoked`); the card works even while OAuth is off. New keys: `BRIDGE_OAUTH_PAUSED` (written by the console) and the terminal-only `BRIDGE_OAUTH_FORCE_OFF`.

### Changed
- A DCR client whose consent was denied or cleared, but that never received an authorization code, now counts as unused for the 24-hour cleanup.
- **Dependency Verification**: Pinned a sha256 checksum next to the PGP signature of every dependency the build resolves, so builds stay verifiable when a signature file cannot be downloaded.

## [4.4.0] - 2026-12-11

> Detailed EN/KO release notes for `v4.4.0` are available in [docs/releases/v4.4.0.md](docs/releases/v4.4.0.md) ([한국어](docs/releases/v4.4.0.ko.md)).

### Security
- **Command-Grammar Allowlists, Filesystem Non-Link Guards & Key Zeroization**: Enforced explicit read-only allowlists across POSIX utilities and Windows PowerShell cmdlets, tightened URI/path normalization and sensitive-path boundaries, validated local-only non-link paths (blocking symbolic links and Windows NTFS junctions) across private key directories, secret stores, stored artifacts, restore streams, service installers, and `opermand-client` lock/WAL paths, and zeroized in-memory cryptographic key and credential buffers.
- **OAuth 2.1 Token Binding, Transport Bounds & Supply-Chain Verification**: Enforced audience-bound Ed25519 `at+jwt` tokens, rotating refresh-token replay revocation, and browser-bound `__Host-portal-oauth-handoff` consent cookies; bounded MCP HTTP request body sizes and parsed IP literals without DNS lookups; enforced sticky-bit X11 preflight checks and non-downgrade RFB authentication; and enabled Gradle PGP dependency signature verification with pinned FreeRDP `3.32.2` and container digests.

### Added
- **Built-In OAuth 2.1 Remote MCP Server & `/oauth` Admin Console (`V20`)**: Added opt-in OAuth 2.1 endpoints (`/.well-known/oauth-protected-resource`, `/.well-known/oauth-authorization-server`, `/.well-known/jwks.json`, `/oauth/authorize`, `/oauth/token`, `/oauth/revoke`, and optional `/oauth/register`), portable `V20__oauth_server.sql` schema persistence, owner consent handoff with step-up re-authentication, confidential/public client registration, active connection revocation, Ed25519 key rotation/retirement, and live runtime management for seven operational OAuth policy keys alongside static `BRIDGE_MCP_TOKEN` compatibility.
- **Remote Desktop Status, Canvas Keyboard Input & Active-Session Locks**: Added `GET /api/desktop/status`, direct canvas keyboard and shortcut forwarding with explicit focus-exit controls, and target/language switch locks during active desktop sessions.

### Changed
- **Desktop Coordinator Decomposition, Shared Domain Enums & Node 24 Build Integration**: Decomposed remote desktop coordination and framed RFB readers, extracted strongly typed domain/web enums, wired Node 24 Admin UI JS unit tests (`jsTest`) and LCOV reporting into Gradle `check`, and updated bilingual (`EN`/`KO`) guides for Java 25 and OAuth 2.1.

### Fixed
- **Desktop Close vs. Expiry Accounting, Streaming Restores & Cross-Platform Lock Cleanup**: Separated explicit desktop closure from lease-expiry accounting with tear-free snapshots and route-leave cleanup, streamed rollback database restores safely, guaranteed watcher lock channel and daemon IPC cleanup across Windows NTFS and POSIX filesystems, and used static SQL row limits in OAuth maintenance queries.

## [4.3.4] - 2026-12-07

> Detailed EN/KO release notes for `v4.3.4` are available in [docs/releases/v4.3.4.md](docs/releases/v4.3.4.md) ([한국어](docs/releases/v4.3.4.ko.md)).

### Changed
- **Mobile Inline Card Feedback, Touch Targets & Lifecycle Sync**: Added inline per-card step-up re-authentication, session-expiry sign-in, and reload prompts directly above pending Approve/Deny buttons with automatic `scrollIntoView` and toast notifications (plus improved step-up/error visibility on `/sessions`, `/devices`, and `/reconciliation`), enlarged mobile pending action buttons to `>= 44px` with `touch-action: manipulation`, and added `pageshow` (bfcache) and background-return `visibilitychange` session/CSRF synchronization.

### Fixed
- **Persistent Session Rotation Races & iOS WebKit Classification**: Excluded public static assets, `/api/source-offer`, capability downloads, and login/OIDC endpoints from persistent cookie rotation so mobile page loads and OIDC step-up callbacks never trigger false rotation collisions or invalidate pre-authentication sessions, and classified iOS `AppleWebKit/` standalone/WebView clients consistently with iOS Safari (`Safari / iOS`).
- **Bounded CSRF Recovery, Proxy HTML Detection & Interaction Locking**: Added bounded single-retry CSRF recovery via `GET /api/session` on `403 CSRF_REJECTED` mutations (normalizing expired sessions to `401 UNAUTHENTICATED`), detected `200 text/html` proxy login intercepts on `/api/*`, mutually locked pending Approve/Deny buttons while a decision is in flight, updated the CSRF token after inline token re-authentication, and paused 10-second auto-refresh while an inline card prompt is open.

## [4.3.3] - 2026-12-07

> Detailed EN/KO release notes for `v4.3.3` are available in [docs/releases/v4.3.3.md](docs/releases/v4.3.3.md) ([한국어](docs/releases/v4.3.3.ko.md)).

### Security
- **Multi-Origin MCP Route Pinning & Lock Probing FS Guards (`opermand-client`)**: Prioritized unambiguous structured server identifiers ahead of tool-name matching, enforced route `servers` pin boundaries fail-closed across unconfigured and cross-origin servers, and validated ancestor symbolic-link and Windows NTFS junction chains before probing daemon locks or acquiring waiter locks.
- **Windows Command-Grammar & Embedded Database Path Hardening**: Extended Windows command-line analysis to block additional output-writing flag prefixes, mutating/exec options on ported POSIX text/search utilities, and mutating/upload PowerShell web request parameters, and classified embedded H2 database and trace files as sensitive paths.

### Added
- **Dedicated `/updates` Admin Menu & Built-In Favicons**: Extracted release status, manual checks, release notes, and two-step self-update into a dedicated `/updates` sidebar route with a pending-update badge, and served built-in SVG/ICO favicons (`/assets/favicon.svg`, `/favicon.ico`) while preserving `script-src 'self'` CSP.

### Changed
- **Admin UI Single-Source-of-Truth Consolidation**: Consolidated global capacity defaults under `/bridge?tab=capacity`, per-target capacity overrides under `/servers?tab=capacity` (preserving overrides during target edits), live admin session lifetime under `/sessions`, and theme selection in `/preferences`, while simplifying the topbar to a clickable version pill and hiding non-applicable direct-mode Linux inputs in existing-profile mode.

### Fixed
- **Daemon Initialization Cleanup, Sequence-Inversion Responsiveness & Kernel Waiter Locks (`opermand-client`)**: Released acquired file locks, channels, IPC servers, and store handles cleanly on daemon initialization errors, returned immediately on waiter sequence inversion instead of blocking a full timeout slice, and replaced legacy waiter PID files with OS-kernel file locks.

## [4.3.2] - 2026-12-06

> Detailed EN/KO release notes for `v4.3.2` are available in [docs/releases/v4.3.2.md](docs/releases/v4.3.2.md) ([한국어](docs/releases/v4.3.2.ko.md)).

### Security
- **Command Policy, Secret Storage & Environment Hardening**: Narrowed automatic read-only classification for multi-operand commands, expanded fail-closed credential and state directory coverage with unbounded attached short-option inspection, extended POSIX and Windows command-grammar write guards, rejected placeholder syntax in runtime environment overrides, and enforced ancestor-chain symbolic link and Windows NTFS junction checks across secret storage and client path resolution.
- **Bounded Daemon IPC & Strict Route Isolation (`opermand-client`)**: Added non-blocking I/O timeouts to local daemon IPC sockets, enforced fail-closed normalized route matching with host server-metadata precedence over tool arguments, and blocked unconfigured MCP calls from falling back to pinned single routes.

### Fixed
- **Watch Concurrency & Large-Queue Polling Fairness**: Made per-principal watch slot accounting atomic and replaced fixed-prefix route watch slicing with rotating bounded-chunk polling across all active watches.
- **Daemon Lifecycle, Sidecar Backoff & Host Wake Recovery (`opermand-client`)**: Woke blocked long-poll store waiters cleanly on shutdown, confirmed IPC/lock/process release in `daemon --stop`, added error and fast-empty backoff in the Antigravity sidecar relay, removed stale PID-file autostart gates while preserving scoped daemon auth variables and CLI options, isolated per-route polling errors, added bounded Codex wake retry/lease recovery, and switched Claude Code waits to monotonic timing with sequence-reset cursor recovery.

## [4.3.1] - 2026-12-06

> Detailed EN/KO release notes for `v4.3.1` are available in [docs/releases/v4.3.1.md](docs/releases/v4.3.1.md) ([한국어](docs/releases/v4.3.1.ko.md)).

### Security
- **Resident Daemon Per-Route Credential Isolation**: Prevented the resident completion daemon from falling back to global token environment variables when a route configures an explicit `tokenFile` or `tokenEnv`.

### Added
- **Headless Daemon Lifecycle & Wake Diagnostics (`opermand-client`)**: Added `opermand-client daemon --stop` for authenticated local IPC shutdown, automatic headless daemon startup (`javaw.exe` on Windows) on `SessionStart` when `--watch-config` is configured, and atomic `watchers/last-wake.json` status recording across resident-daemon wake paths.

### Changed
- **Condition-Signaled Antigravity Sidecar Relay & Manifest Alignment**: Switched the Antigravity sidecar relay from 1-second polling to long-polling `claim_wake` with startup class pre-warming, immediate lease release on unexpected errors, and bounded retries on transient delivery failures, and updated `hooks/antigravity-sidecar.json` to `restart_policy: "always"`.

### Fixed
- **Multi-Slice Claude Code `--wait`, `mcp_server` Metadata & Codex Route Matching**: Looped daemon `wait_next` calls in bounded 30-second slices up to the monotonic wait deadline so long-running Claude Code `--wait` hooks never exit prematurely, extracted Claude Code `v2.1.274+` object-form `mcp_server.name`, and matched hyphen/underscore canonicalized server names for Codex MCP tool calls.

## [4.3.0] - 2026-12-06

> Detailed EN/KO release notes for `v4.3.0` are available in [docs/releases/v4.3.0.md](docs/releases/v4.3.0.md) ([한국어](docs/releases/v4.3.0.ko.md)).

### Security
- **Command-Policy, Secret Storage & Session Re-Authentication Hardening**: Tightened read-only command classification, path boundary validation, and command-name automation completeness checks; hardened encrypted local target secret file I/O (blocking symbolic links on read, enforcing size limits, and preferring atomic write replacement); enforced persistent session step-up verification before updating or retaining elevated session state during re-authentication; and hardened resident daemon local IPC authentication and client subprocess stream/environment hygiene.

### Added
- **Async Multiplexed Batch Watch (`POST /api/operations/watch`)**: Converted long-poll observation to non-blocking `DeferredResult` and added capability-scoped batch watching for up to 64 operations per waiter slot with per-principal concurrency limits, `Cache-Control: no-store`, deferred principal re-verification, and terminal snapshot delivery across target revisions.
- **Resident Completion Daemon & Antigravity Sidecar Relay (`opermand-client`)**: Added opt-in `opermand-client daemon` (OS `FileLock`, CRC32C WAL, `fsync` snapshots, authenticated local IPC, automatic fallback for `v4.2.2` and earlier servers), credential-free `opermand-client relay --host antigravity` with `hooks/antigravity-sidecar.json`, monotonic `afterSeq` wait cursors for Claude Code, Codex `--resume` alignment, and `files copy`/`files move` hook extraction.

### Changed
- **Per-Tool MCP Architecture & SHA-256 Description Gate**: Split all 24 MCP tools into dedicated per-tool classes with a per-tool `descriptionSha256` integrity gate (excluded from wire responses), architectural enforcement, `:opermand-web:inspectMcpToolDescription`, a full 24-tool 1:1 contract audit (`artifact-chunk`, `ui-read-command-output` default `maxBytes`), and synchronized English/Korean client documentation.

### Fixed
- **Environment File Single-Quote Decoding & Deleted-Override Isolation**: Decoded POSIX single-quote escapes losslessly when parsing environment files and excluded startup runtime-override entries when resolving deleted keys in managed override mode.

## [4.2.2] - 2026-12-04

> Detailed EN/KO release notes for `v4.2.2` are available in [docs/releases/v4.2.2.md](docs/releases/v4.2.2.md) ([한국어](docs/releases/v4.2.2.ko.md)).

### Added
- **Cross-Host Idle Session Completion Wakeup (`CompletionWaker`)**: Dispatches opaque completion wake markers after terminal inbox commit (`COMPLETED`, `FAILED`, `CANCELLED`, `DENIED`, `EXPIRED`, `UNKNOWN`) via `codex queue --thread` for Codex and project-verified `agentapi send-message` for Antigravity, and re-arms a deduplicated `asyncRewake` waiter on `PostToolUse` for Claude Code.

### Changed
- **Native Host Hook Contracts**: Updated `hooks/antigravity.json` `PostToolUse` to grouped `matcher`/`hooks`, parsed Antigravity camelCase `conversationId` and `toolCall.args` (`operationKey`) without requiring `tool_response`, added `mcp:<server>:<tool>` route matching, emitted native `injectSteps`/`Stop` JSON for Antigravity, and emitted `hookSpecificOutput.additionalContext` and guarded `Stop` block JSON for Claude Code and Codex.

### Fixed
- **Fresh-Install Detached Watcher Launch**: Ensured `HookLauncher` creates `workingDirectory` before spawning detached watchers when the inbox directory does not yet exist.

## [4.2.1] - 2026-12-03

> Detailed EN/KO release notes for `v4.2.1` are available in [docs/releases/v4.2.1.md](docs/releases/v4.2.1.md) ([한국어](docs/releases/v4.2.1.ko.md)).

### Security
- **Per-Route Credential Isolation & Path Safety**: Prevented routes with explicit `tokenFile`/`tokenEnv` from falling back to global tokens across origins, validated `--token-env` names, rejected literal secret keys in watch configuration, and blocked symbolic links for watch configs, token files, and `cloudflared` binaries.
- **Scoped Device Observation Boundary**: Allowed active `/devices`-issued device tokens to observe metadata-only completion endpoints (`GET /api/{id}?observe=1`, `GET /api/operations/by-key`) for owner/MCP operations while keeping raw command views (`GET /api/{id}` without `observe=1`) and cross-device operations strictly denied.

### Added
- **Multi-Origin `completion-watch.json` Routing & Cloudflare Access Support (`opermand-client`)**: Added `--watch-config` / `OPERMAND_WATCH_CONFIG`, `--route`, `--token-env`, custom MCP alias matching, and optional `--cloudflared` / `OPERMAND_CLOUDFLARED` / `CF_ACCESS_CLIENT_ID`+`CF_ACCESS_CLIENT_SECRET` Access header attachment (with automatic HTTP 302 refresh) across completion watching and staged uploads.
- **Commercial Licensing & Contribution Policy**: Added `CONTRIBUTING.md`/`CONTRIBUTING.ko.md` (no external PRs / sole copyright) and commercial licensing notices in `ADDITIONAL-TERMS` and `README`.

### Fixed
- **Observer Response Parsing & Hook Resilience**: Guarded missing optional boolean fields (`waitTimedOut`, `retryable`) in `HttpOperationObserver` and degraded gracefully when `completion-watch.json` is invalid during `PostToolUse` hooks.

## [4.2.0] - 2026-12-03

> Detailed EN/KO release notes for `v4.2.0` are available in [docs/releases/v4.2.0.md](docs/releases/v4.2.0.md) ([한국어](docs/releases/v4.2.0.ko.md)).

### Added
- **Client Server-Completion Watcher & Auto-Notify (`opermand-client`)**: Added `HttpOperationObserver` and `OperationWatcher` to long-poll `GET /api/{id}?observe=1` and `/api/operations/by-key` until terminal state, automatically spawned deduplicated background watchers from `PostToolUse` hooks across Claude Code, Codex, and Antigravity without leaking tokens on process arguments, added actionable `summary` fields to hook notices, and serialized `CompletionInbox` writes with cross-thread/cross-process file locking.

### Changed
- **MCP Tool Contracts & Handlers**: Audited all 24 MCP tools, added `expectedTargetRevision` to `submit.json` `required`, aligned handler validation for `observe` (`waitMs`/`cursor`/`maxBytes`), `artifact-read` (`offsetBytes`), and `show-file-transfer` (`direction`), declared `files.json` `overwrite`/`elevate` defaults, replaced legacy `portal-files` references with `opermand-client`, and normalized schema/`WireFormat` end anchors to standard `$`.

## [4.1.0] - 2026-12-03

> Detailed EN/KO release notes for `v4.1.0` are available in [docs/releases/v4.1.0.md](docs/releases/v4.1.0.md) ([한국어](docs/releases/v4.1.0.ko.md)).

### Added
- **Managed Runtime Environment Overrides**: Automatically enabled `/api/environment*` via owner-only `<BRIDGE_DATA_DIR>/opermand-overrides.env` (`RuntimeEnvOverrideLoader` + `EnvironmentEditorCondition`) with strict editable-key filtering, effective runtime value reflection, and full backup/rollback/restart integration while keeping `/etc/opermand/opermand.env` root-only.
- **Redesigned `/bridge` Pill-Tabbed Settings UI**: Grouped editable and read-only keys into 5 keyboard-accessible pill tabs with cross-tab search, `<select>` controls, default placeholders, live seconds/bytes unit previews, per-tab dirty badges, sticky save/restart bar, and inline step-up prompts.

### Changed
- **Read-Only Global Capacity in `/servers`**: Displayed global queue capacity and max concurrency as read-only summary tiles linking to `/bridge`, keeping `/servers` focused on per-target overrides.

## [4.0.1] - 2026-12-03

> Detailed EN/KO release notes for `v4.0.1` are available in [docs/releases/v4.0.1.md](docs/releases/v4.0.1.md) ([한국어](docs/releases/v4.0.1.ko.md)).

### Fixed
- **Supervised Restart Non-Daemon Shutdown**: Executed supervised context teardown and `System.exit` on a dedicated idempotent non-daemon thread (`JvmShutdownHandler`) so closing web and database threads never drops the JVM exit code from `75` to `0` during self-updates or environment restarts.

## [4.0.0] - 2026-12-03

> Detailed EN/KO release notes for `v4.0.0` are available in [docs/releases/v4.0.0.md](docs/releases/v4.0.0.md) ([한국어](docs/releases/v4.0.0.ko.md)).

### Security
- **Write-Only Encrypted Target Credential Vault & Step-Up Controls**: Stored UI-entered SSH private keys, passwords, and passphrases in AES-256-GCM encrypted files under `<dataDir>/target-secrets/` (never in DB columns or API payloads), enforced `OWNER` + Step-Up verification on all `/api/targets/manage/**` mutations and SSH probes, and rejected self-referential or cyclic jump chains.

### Added
- **Dynamic Target Server Management & Live Hot-Reload**: Added DB persistence (`V18__managed_targets.sql`), atomic `LiveTargetRegistry` hot-reload without restart, hybrid credential resolution (`CompositeSshCredentialSource`), SSH connectivity probing (`MinaSshConnectionTester`), targeted session pool eviction, and full CRUD/test/detach UI in `/servers`.

### Removed
- **Agent CLI Subsystem (Breaking)**: Removed Agent CLI endpoints (`/api/agent-cli*`), `AGENT_CLI_*` operation kinds, the Admin Console Agent CLI tab, and the `agent_cli_request` table via built-in migration `V17__remove_agent_cli.sql`.

## [3.5.0] - 2026-12-03

> Detailed EN/KO release notes for `v3.5.0` are available in [docs/releases/v3.5.0.md](docs/releases/v3.5.0.md) ([한국어](docs/releases/v3.5.0.ko.md)).

### Security
- **Atomic Session Rotation & Step-Up Binding**: Verified active, non-revoked, unexpired session families atomically during token rotation, touch updates, and step-up refreshes; bound OIDC step-up challenges strictly to OAuth2 authorization `state`; and enforced step-up re-authentication across interactive desktop session actions (`open`, `input`, `authenticate`).
- **Command & Sync Inspection Hardening**: Tightened fail-closed classification on unquoted wildcard tokens, removed recursive directory diff options and ambiguous long-option search recursion abbreviations, and restricted sync inspection to an explicit safe-flag allowlist.

### Added
- **Dedicated `/sessions` Admin Console**: Separated persistent browser session expiration policy management and active device session inspection/revocation into a dedicated `/sessions` page with English and Korean parity.

### Changed
- **Startup Validation Ordering & Documentation Alignment**: Extended pre-migration configuration validation across all core server configuration modules and aligned built-in schema migration terminology across documentation and packaging metadata.

### Fixed
- **Desktop Reaper & Transfer Cache Concurrency**: Re-checked session expiration and liveness inside session I/O locks during idle session reaping, and prevented orphaned reverse idempotency entries during concurrent duplicate transfer begins.

## [3.4.3] - 2026-12-03

> Detailed EN/KO release notes for `v3.4.3` are available in [docs/releases/v3.4.3.md](docs/releases/v3.4.3.md) ([한국어](docs/releases/v3.4.3.ko.md)).

### Fixed
- **Legacy `profiles.toml` Compatibility on Upgrade**: Restored backwards-compatible acceptance (with a deprecation warning log) for existing `[defaults]` and legacy per-profile keys (`group`, `role`, `announceAgent`, `timeout`, `maxChars`, `maxOutputBytes`, `approvalPolicy`, `session*`, `commandQuotaPerDay`, `transfer*`) while keeping strict rejection of unrecognized keys and mismatched scalar types.
- **Pre-Migration Configuration Validation**: Enforced target and SSH profile validation prior to `ExpandOnStart` database migrations so invalid configurations never advance database schema history or break automatic JAR rollback.

## [3.4.2] - 2026-12-02

> Detailed EN/KO release notes for `v3.4.2` are available in [docs/releases/v3.4.2.md](docs/releases/v3.4.2.md) ([한국어](docs/releases/v3.4.2.ko.md)).

### Security
- **Live Session Validation & Step-Up Enforcement**: Re-verified active persistent session families directly against backing storage during request re-validation, gated OIDC `iat` timestamp fallback strictly on active server-issued step-up challenges, enforced step-up checks on environment, device-token, and command-policy mutations, and rejected query-string credentials on token login.
- **Command, Path & Packaging Hardening**: Tightened sensitive configuration/process/wildcard path inspection, recursive search and sync flag parsing, Windows drive-root rejection, and symlink-safe Linux/Debian installer staging and ownership updates.

### Changed
- **Aggregated Metrics, Bounded Caches & Documentation Parity**: Switched target automation metrics to SQL `GROUP BY state` queries, capped throttle and direct-transfer tracking caches with LRU/TTL eviction, added scheduled expired desktop session reaping, and established 1:1 English/Korean `docs/` parity.

### Fixed
- **Session Expiration Reason, Updater Rollback & Docs Alignment**: Added `EXPIRED` revocation support with built-in schema `V16`, rolled back refused or failed self-update restarts cleanly with `RestartPreventExitStatus=78` preservation and stale backup pruning, and aligned `/health` examples and schema migration notes.

## [3.4.1] - 2026-12-02

> Detailed EN/KO release notes for `v3.4.1` are available in [docs/releases/v3.4.1.md](docs/releases/v3.4.1.md) ([한국어](docs/releases/v3.4.1.ko.md)).

### Fixed
- **OIDC Login & Step-Up Authentication for Providers Omitting `auth_time`**: Updated OIDC login handling so ID token `iat` is used as a fallback proof timestamp only when `auth_time` is omitted (such as Google OIDC even under `prompt=login&max_age=0`), while strictly preferring explicit `auth_time` whenever present and clamping future clock skew to the server clock. Resolves false `403 OWNER_REAUTH_REQUIRED` errors on interactive `?stepUp=1` re-authentication and initial login step-up freshness.

## [3.4.0] - 2026-12-02

> Detailed EN/KO release notes for `v3.4.0` are available in [docs/releases/v3.4.0.md](docs/releases/v3.4.0.md) ([한국어](docs/releases/v3.4.0.ko.md)).

### Security
- **Token-Theft-Resilient Persistent Admin Browser Sessions**: Added DB-backed opaque 256-bit rotating `__Host-portal-admin` sessions stored as SHA-256 digests with client-family binding, token replay kill-switches, synchronized CSRF protection, downward TTL policy enforcement (`15m–30d`), and strict step-up re-authentication throttling and OIDC `prompt=login`/`max_age=0` verification.
- **Role, Client & Command Inspection Hardening**: Enforced distinct desktop principal scoping across administrator role subtypes, disallowed CLI token argv passing and non-loopback plain `http://` client uploads, strengthened Windows reparse-point and owner-only ACL enforcement for completion inboxes, tightened command inspection for archive and sync invocations, pinned CI container base digests, and removed compiler lint exclusions.

### Added
- **One-Click Self-Update**: Added `GET /api/version` capability metadata, `POST /api/version/update` backed by pinned-origin SHA-256/manifest verification, active-work gating, rollback markers, supervised exit-75 restarts, and the Bridge `#bridge-update-btn` confirmation flow.
- **Session Expiration Policy & Device Management UI**: Added administrator Preferences controls to configure session lifetime (`15 minutes–30 days`), inspect active browser sessions, revoke individual sessions, or sign out all devices (`POST /api/session/policy`, `/api/session/revoke`, `/api/session/revoke-all`).
- **Packaging & Client CLI Alignment**: Wired `opermand-client` autostart registration subcommands (`register`/`unregister`), enforced Java 25 in Linux install checks, and included Debian packages in `SHA256SUMS.txt` verification.

### Fixed
- **Mobile History Responsive Layout & UI Fixes**: Repaired `/history` filter wrapping, card-based `.responsive-table` rows with labels, pagination separation, inspector header overflow across `390px`/`360px` mobile viewports, aligned chunked upload wire fields and piped hook stdin handling, and fixed step-up `/deny` action retries and single-heading accessibility hierarchy.

## [3.3.0] - 2026-12-02

> Detailed EN/KO release notes for `v3.3.0` are available in [docs/releases/v3.3.0.md](docs/releases/v3.3.0.md) ([한국어](docs/releases/v3.3.0.ko.md)).

### Security
- **Strict SSH Host Key Verification by Default**: Changed the default `BRIDGE_HOST_KEY_MODE` from `tofu` to `strict` and rejected `insecure` mode at startup, requiring explicit `known_hosts` entries or explicit `tofu` selection.
- **Per-Agent MCP Tokens & Admin Role Token Separation**: Added `BRIDGE_MCP_AGENT_TOKENS` (`agentId=token`) for per-agent MCP attribution/isolation alongside `BRIDGE_MCP_TOKEN` backwards compatibility, plus optional `BRIDGE_OPERATOR_TOKEN` (`OPERATOR`) and `BRIDGE_VIEWER_TOKEN` (`VIEWER`) roles and step-up verification across sensitive administrative actions.
- **Linux Transfer Path Confinement & Installer Hardening**: Enforced Linux target `allowedRoot` path confinement alongside symlink/reparse-point and reserved device-name guards in packaging installers and uninstallers.

### Added
- **Packaged `opermand-client.jar` & Hook Manifests**: Added an executable Boot JAR for `opermand-client` along with completion-inbox and updated 3.3.0 client hook/plugin manifests.
- **Hardened Packaging & CI Workflows**: Added SHA-pinned, least-privilege CI/release GitHub Actions workflows and aligned Debian/RPM OS package definitions to Java 25.

### Changed
- **Consolidated Domain Utilities & Cleaner Wiring**: Consolidated streaming SHA-256 helpers in `opermand-domain`, adopted Jackson `JsonMapper` in remote SSH source receivers, simplified event/profile/assembly wiring, enforced catch-block logging via ArchUnit, and accepted legacy expand migration checksums across comment sanitization.

## [3.2.2] - 2026-12-02

> Detailed EN/KO release notes for `v3.2.2` are available in [docs/releases/v3.2.2.md](docs/releases/v3.2.2.md) ([한국어](docs/releases/v3.2.2.ko.md)).

### Fixed
- **OIDC Admin Session Principal Resolution**: Resolved authenticated OIDC owner browser sessions (carrying the owner authority and a non-blank `sub` claim) cleanly across operation inspection, observation, device token management, remote desktop leases, and file transfer endpoints so clicking Inspect in Operation History and managing tokens/transfers in OIDC mode no longer returns `UNAUTHENTICATED`.

## [3.2.1] - 2026-12-02

> Detailed EN/KO release notes for `v3.2.1` are available in [docs/releases/v3.2.1.md](docs/releases/v3.2.1.md) ([한국어](docs/releases/v3.2.1.ko.md)).

### Highlights
- **Focused Work & Reconciliation Navigation**: Removed the redundant Recent Requests list from the Work dashboard in favor of full-width Pending Approvals and a direct link to History, and kept the Reconciliation navigation item hidden during healthy operation unless unknown operations exist.
- **Real Tabbed Servers & Policy View + Clear Device Token Scope**: Replaced static section links on `/servers` with an accessible WAI-ARIA tablist that switches cleanly between Targets, Command Policy, Capacity, Remote Desktop, and Agent CLI panels, and added an inline scope guide on `/devices` clarifying when Device Tokens (`pdt1.<id>.<secret>`) are needed and what they permit.
- **Graceful Shutdown Drain Stability**: Added orderly in-flight execution draining when the server context closes, stopping new queue claims and allowing active SSH operations to finish settling before transport pool teardown.

### Changed
- **Work Dashboard Simplification (`/`)**: Dedicated `/` to pending owner approvals, summary metrics (hiding `Unknown` when 0), and a History shortcut.
- **Servers & Policy Tabbed Interface (`/servers`)**: Converted section controls into keyboard-accessible tabs (`ArrowLeft`/`ArrowRight`/`Home`/`End`, roving `tabindex`) rendering one active panel at a time.
- **Conditional Reconciliation Visibility**: Hid the Reconciliation sidebar entry whenever `unknownCount === 0`, surfacing it automatically alongside badges and warning banners only if unconfirmed operations remain.
- **Device Tokens Purpose Guide (`/devices`)**: Documented allowed client actions, restricted administrative actions, and when browser-only administrators do not need device tokens.

### Fixed
- **Premature Transport Teardown During Shutdown**: Stopped queued dispatches and waited up to 15 seconds for running executions to settle on root context shutdown before closing transport sessions and database pools.

## [3.2.0] - 2026-12-01

> Detailed EN/KO release notes for `v3.2.0` are available in [docs/releases/v3.2.0.md](docs/releases/v3.2.0.md) ([한국어](docs/releases/v3.2.0.ko.md)).

### Highlights
- **Admin Console UI/UX Overhaul**: Reworked information hierarchy across all views with unified page headers, semantic status pills with non-color indicators, dismissible Escape-to-close inspector panels with focus restoration, and live sidebar badges for pending approvals and unknown operations.
- **Accessibility, Theme Fidelity & Mobile Navigation**: Fixed dark-OS light-theme override and dark-mode primary button WCAG AA contrast (`>= 4.5:1`), added reduced-motion rules, complete `:focus-visible` outlines, IME-safe Enter handling across forms, and a compact horizontal mobile tab bar.
- **Async Race Protection & Operational Ergonomics**: Prevented stale responses from overwriting route/filter/inspector views, preserved open dropdowns during live Work polling, added cursor-stack Previous/Next History pagination and Command/Path preview, isolated partial `/servers` panel failures, and eliminated toast/scroll carry-over across route switches.

### Added
- **Unified UI Primitives & Live Feedback**: Added `mountInspectorPanel`, toast notifications (`#toast-region`), live route announcements (`#route-announcer`), copy-token button on one-time Device Token reveals, token show/hide toggle on login, and interactive theme cards in Preferences.
- **History Command Preview & Pagination**: Added a `Command / Path` preview column, Previous/Next cursor pagination, labeled filter controls, and date-range validation in History.
- **Playwright Accessibility & Visual Regression Coverage**: Extended Playwright browser tests for dark-mode button contrast, dark-OS explicit light theme override, inspector Escape-close focus return, and mobile/desktop viewport overflow checks.

### Changed
- **Servers, Command Policy & Remote Desktop Layout**: Added a sticky section jump bar on `/servers`, placed Remote Desktop and Agent CLI full-width, updated Policy revision badges immediately after save, gated Policy save until Step 1 preview and acknowledgement, added two-step target rule removal confirmation, and created missing target rules automatically when importing commands from History.
- **Bridge Environment & Terminological Alignment**: Separated editable vs. terminal-managed environment keys with an unsaved-change badge and explicit polling timeout retry button, fixed `never_ran` reconciliation state formatting, and aligned EN/KO terminology across all views.

### Fixed
- **Theme, Contrast & Inspector Race Bugs**: Fixed `@media (prefers-color-scheme: dark)` overriding explicit light mode, removed duplicate DOM utilities from `views.js`, prevented remote desktop error alerts from being overwritten by chained `observe` calls on failed inputs, and prevented closed async inspectors from re-opening on late responses.

## [3.1.0] - 2026-12-01

> Detailed EN/KO release notes for `v3.1.0` are available in [docs/releases/v3.1.0.md](docs/releases/v3.1.0.md) ([한국어](docs/releases/v3.1.0.ko.md)).

### Highlights
- **Zero-Dependency OS Keychain Support**: Resolves `keychain://` credential references directly against Windows Credential Manager (Java 25 FFM) and Linux Secret Service (`secret-tool`).
- **Admin Console Ergonomics & Bilingual MCP Card**: Restores live Work Console polling, visual per-target command policy editing, POSIX/PowerShell command-line rule import, history date/target filtering and inspection drawers, and an interactive bilingual MCP Apps card with `TEXT`/`JSON` output formatting.
- **Live MCP Desktop Integration & OS Packaging**: Connects MCP desktop tools and managed Xvnc endpoint resolution directly to the desktop coordinator, and ships reproducible Debian, RPM, and Windows service packaging scripts.
- **Security & Boundary Hardening**: Enforces owner-role authentication for interactive UI tools, tightens POSIX/Windows command grammar and read-only sensitive-path checks, enforces per-owner desktop leases, and defaults reverse-proxy client IP header trust to opt-in across Admin, MCP, and OIDC rate limiting.

### Security
- **Interactive UI Channel & Owner Isolation**: Requires owner-role credentials to be authenticated for interactive UI approval tools and download ticket issuance, enforces owning principal matching across approval and transfer actions, and validates exact integer bounds for chunked transfers.
- **Command Grammar & Sensitive-Path Classification**: Expands privilege-wrapper detection and command-option inspection across POSIX and Windows grammars, removes environment-dumping readers from automatic read-only approval, and normalizes quoted/traversed path tokens in sensitive-path checks.
- **Per-Owner Desktop Lease Enforcement**: Attributes persistent desktop leases to their owning principal and checks ownership before returning lease state or lifecycle diagnostics.
- **Opt-In Reverse Proxy Header Trust & Redacted Preflight Diagnostics**: Ignores forwarded client IP headers by default across authentication rate limiters unless explicitly opted in (`opermand.admin.trust-proxy=true` or Spring forward-headers strategy), and replaces local filesystem paths in X11 preflight diagnostics with concise fixed labels.
- **Build Integrity**: Pins SHA-256 checksums for resolved Gradle build and runtime dependencies.

### Added
- **OS Keychain Providers**: Added native Windows Credential Manager and Linux Secret Service adapters with `--enable-native-access=ALL-UNNAMED` manifest support.
- **Admin Console Workflow Parity**: Added modular live Work Console polling, request/output/source inspection views, visual command policy editor, browser-side command-line rule import, one-click history rule import, capacity/desktop/Agent CLI panels, and ECMA-402 locale formatting.
- **Live MCP Desktop Tools & Runtime Bridge**: Wired `desktop-open`, `desktop-status`, `desktop-observe`, `desktop-input`, and `desktop-close` plus remote Xvnc endpoint resolution to the shared desktop session coordinator.
- **Linux & Windows Packaging**: Added Debian (`.deb` / hardened systemd unit), RPM (`.spec`), and Windows Apache Commons Daemon (`procrun`) service installers using locale-independent SID ACLs.

### Changed
- **Unified Private File Storage & Portable Migrations**: Consolidated artifact, output, and attachment storage safety into a shared private file vault and added execution-time DDL dialect translation preserving immutable migration checksums.
- **Domain Component Scanning & Test Determinism**: Enabled Spring component scanning across stateless domain services and added deterministic database lock-wait verification in storage concurrency tests.

### Fixed
- **MCP Card Localization & Preflight Resilience**: Fixed output format wiring in MCP/admin output views, kept X11 preflight diagnostic reasons intact under 200-character sanitization limits, and ensured filesystem link/junction tests assert deterministically without silent skips.

## [3.0.1] - 2026-12-01

> Detailed EN/KO release notes for `v3.0.1` are available in [docs/releases/v3.0.1.md](docs/releases/v3.0.1.md) ([한국어](docs/releases/v3.0.1.ko.md)).

### Highlights
- **Automatic Browser Language Detection & Switcher**: Automatically applies Korean (`ko`) or English (`en`) from browser language settings on first visit while providing persistent `Auto` / `한국어` / `English` selection in the topbar and Preferences view.
- **Complete Admin UI Localization**: Translated navigation, banners, version/session pills, all 9 administration views, timestamps, operation states/kinds, and API `Accept-Language` headers.

### Added
- **Browser i18n Module (`assets/i18n.js`)**: Locale detection, `opermand.lang` persistence, synchronized `en`/`ko` dictionaries, and localized formatting helpers.
- **Pre/Post-Auth Top-Bar Language Selector**: Always-visible `#topbar-lang` control synchronized with `/preferences` and browser `languagechange` events.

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

[Unreleased]: https://github.com/jaeseongs95/Opermand/compare/v4.5.4...develop
[4.5.4]: https://github.com/jaeseongs95/Opermand/compare/v4.5.3...v4.5.4
[4.5.3]: https://github.com/jaeseongs95/Opermand/compare/v4.5.2...v4.5.3
[4.5.2]: https://github.com/jaeseongs95/Opermand/compare/v4.5.1...v4.5.2
[4.5.1]: https://github.com/jaeseongs95/Opermand/compare/v4.5.0...v4.5.1
[4.5.0]: https://github.com/jaeseongs95/Opermand/compare/v4.4.0...v4.5.0
[4.4.0]: https://github.com/jaeseongs95/Opermand/compare/v4.3.4...v4.4.0
[4.3.4]: https://github.com/jaeseongs95/Opermand/compare/v4.3.3...v4.3.4
[4.3.3]: https://github.com/jaeseongs95/Opermand/compare/v4.3.2...v4.3.3
[4.3.2]: https://github.com/jaeseongs95/Opermand/compare/v4.3.1...v4.3.2
[4.3.1]: https://github.com/jaeseongs95/Opermand/compare/v4.3.0...v4.3.1
[4.3.0]: https://github.com/jaeseongs95/Opermand/compare/v4.2.2...v4.3.0
[4.2.2]: https://github.com/jaeseongs95/Opermand/compare/v4.2.1...v4.2.2
[4.2.1]: https://github.com/jaeseongs95/Opermand/compare/v4.2.0...v4.2.1
[4.2.0]: https://github.com/jaeseongs95/Opermand/compare/v4.1.0...v4.2.0
[4.1.0]: https://github.com/jaeseongs95/Opermand/compare/v4.0.1...v4.1.0
[4.0.1]: https://github.com/jaeseongs95/Opermand/compare/v4.0.0...v4.0.1
[4.0.0]: https://github.com/jaeseongs95/Opermand/compare/v3.5.0...v4.0.0
[3.5.0]: https://github.com/jaeseongs95/Opermand/compare/v3.4.3...v3.5.0
[3.4.3]: https://github.com/jaeseongs95/Opermand/compare/v3.4.2...v3.4.3
[3.4.2]: https://github.com/jaeseongs95/Opermand/compare/v3.4.1...v3.4.2
[3.4.1]: https://github.com/jaeseongs95/Opermand/compare/v3.4.0...v3.4.1
[3.4.0]: https://github.com/jaeseongs95/Opermand/compare/v3.3.0...v3.4.0
[3.3.0]: https://github.com/jaeseongs95/Opermand/compare/v3.2.2...v3.3.0
[3.2.2]: https://github.com/jaeseongs95/Opermand/compare/v3.2.1...v3.2.2
[3.2.1]: https://github.com/jaeseongs95/Opermand/compare/v3.2.0...v3.2.1
[3.2.0]: https://github.com/jaeseongs95/Opermand/compare/v3.1.0...v3.2.0
[3.1.0]: https://github.com/jaeseongs95/Opermand/compare/v3.0.1...v3.1.0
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
