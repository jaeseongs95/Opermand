%global _opermand_version %{!?_opermand_version:4.5.4}%{?_opermand_version}
%global _opermand_release %{!?_opermand_release:1}%{?_opermand_release}

Name:           opermand
Version:        %{_opermand_version}
Release:        %{_opermand_release}%{?dist}
Summary:        Audited SSH command, file transfer, and OS desktop control MCP server

License:        AGPL-3.0-or-later
URL:            https://github.com/jaeseongs95/Opermand
BuildArch:      noarch

Source0:        opermand.jar
Source1:        opermand.service

BuildRequires:  systemd-rpm-macros
Requires:       java-25-openjdk-headless
Requires(pre):  shadow-utils
Requires(post): systemd
Requires(preun): systemd
Requires(postun): systemd

%description
Opermand is a vendor-neutral MCP server that provides audited SSH command
execution, out-of-context file transfers, and managed OS desktop control
with human-in-the-loop administrator approval.

This package installs Opermand to run as an unprivileged systemd service
under the dedicated opermand system account, exposing local MCP (39124)
and administrator portal (39125) endpoints.

%prep
# Pre-built executable JAR and unit file are provided as sources.

%build
# Nothing to compile during RPM assembly.

%install
install -d -m 0755 %{buildroot}/usr/lib/opermand
install -m 0644 %{SOURCE0} %{buildroot}/usr/lib/opermand/opermand.jar

install -d -m 0755 %{buildroot}%{_unitdir}
install -m 0644 %{SOURCE1} %{buildroot}%{_unitdir}/opermand.service

install -d -m 0700 %{buildroot}/var/lib/opermand
install -d -m 0750 %{buildroot}/etc/opermand

cat <<'EOF' > %{buildroot}/etc/opermand/opermand.env
# Opermand environment configuration
# Set distinct high-entropy tokens (minimum 16 characters each) before starting the service.
# BRIDGE_MCP_TOKEN=
# BRIDGE_ADMIN_TOKEN=
# BRIDGE_VIEWER_TOKEN=
# BRIDGE_OPERATOR_TOKEN=
# BRIDGE_MCP_AGENT_TOKENS=
BRIDGE_MCP_PORT=39124
BRIDGE_ADMIN_PORT=39125
BRIDGE_HOST_KEY_MODE=strict
BRIDGE_STEP_UP_WINDOW_SECONDS=900
BRIDGE_DATA_DIR=/var/lib/opermand
EOF
chmod 0600 %{buildroot}/etc/opermand/opermand.env

%pre
getent group opermand >/dev/null || groupadd -r opermand
getent passwd opermand >/dev/null || \
    useradd -r -g opermand -d /var/lib/opermand -s /sbin/nologin \
    -c "Opermand service account" opermand
exit 0

%post
refuse_symlink() {
    if [ -L "$1" ]; then
        echo "Error: refusing symlink path: $1" >&2
        exit 1
    fi
}
refuse_symlink /var/lib/opermand
refuse_symlink /etc/opermand
refuse_symlink /etc/opermand/opermand.env
refuse_symlink /usr/lib/opermand
refuse_symlink /usr/lib/opermand/opermand.jar
install -d -m 0700 -o opermand -g opermand /var/lib/opermand
install -d -m 0750 -o root -g opermand /etc/opermand
chown -h opermand:opermand /var/lib/opermand
chmod 0700 /var/lib/opermand
chown -h root:opermand /etc/opermand
chmod 0750 /etc/opermand
if [ -f /etc/opermand/opermand.env ]; then
    refuse_symlink /etc/opermand/opermand.env
    chown -h root:root /etc/opermand/opermand.env
    chmod 0600 /etc/opermand/opermand.env
fi
%systemd_post opermand.service

%preun
%systemd_preun opermand.service

%postun
%systemd_postun_with_restart opermand.service

%files
%attr(0750,opermand,opermand) %dir /usr/lib/opermand
%attr(0640,opermand,opermand) /usr/lib/opermand/opermand.jar
%attr(0644,root,root) %{_unitdir}/opermand.service
%dir %attr(0700,opermand,opermand) /var/lib/opermand
%dir %attr(0750,root,opermand) /etc/opermand
%config(noreplace) %attr(0600,root,root) /etc/opermand/opermand.env

%changelog
* Sat Dec 26 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.5.4-1
- Harden shell command-line grammar fail-closed analysis, Windows denylist normalization, OAuth browser origin and cookie scoping, strict JSON integer/array validation, and non-link filesystem chain verification across server, storage, migration, and client components.
- Isolate post-commit target secret cleanup, serialize OAuth signing-key keyring updates and cross-process attachment keyring locking, ensure asynchronous shutdown completion for Windows services, and prevent bearer credential echoing in client diagnostics.
- Stabilize Admin Console UI state transitions and frozen enum contracts, add O(1) bounded client completion inbox compaction, and synchronize packaging and bilingual release documentation for 4.5.4.
- Upgrade to Gradle 9.9.4, Spring Boot 4.1.4, Spring AI 2.0.4, Jackson 2.23.1 / 3.3.1, H2 2.6.260, Objenesis 3.6 (test), Tomcat 11.0.30, and Bouncy Castle 1.87; exclude unused android-json transitive dependency; migrate dependency license verification to the parallel-safe opermand.license-check convention plugin; add opt-in PostgreSQL 18 Docker integration verification; transition server wiring to explicit beans with stricter runtime bounds and cross-platform data-directory colon validation; make opermand-client fail closed without POSIX/ACL support; keep mobile inline card feedback within viewport; and harden SFTP cancel close-packet and stream-init handling.

* Mon Dec 14 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.5.3-1
- Harden OAuth token parsing, dynamic client registration rate limiting, revocation auditing, and non-link filesystem open guards across server, storage, migration, and client components; align Bouncy Castle provider to 1.86 across all subprojects.
- Standardize cross-platform filesystem and capability detection on JDK 25 APIs, precompile hot-path session regular expressions, extract typed API/UI contracts, preserve exception causes and suppressed cleanup failures, and refine managed Xvnc teardown quoting.
- Automate atomic bilingual GitHub Releases with SLSA provenance attestation in GitHub Actions and align bilingual architecture, desktop, and contributor documentation.

* Sun Dec 13 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.5.2-1
- Harden MCP origin validation and authentication throttling isolation, require interactive browser owner sessions with step-up re-authentication across all OAuth admin and policy operations, record consent approval and denial audit events, and add V22 schema tracking so authorized dynamic clients remain protected while emergency Disconnect all revokes pending consents, unconsumed authorization codes, and active token families together.
- Preserve existing Windows NTFS security metadata (explicit DACLs, owner, mandatory integrity label, and creation timestamp) during file overwrite uploads via Win32 ReplaceFile fail-closed replacement.
- Enforce three-way OAuth URL cross-invariants, refine dynamic client name/redirect validation and OAuth UI flows, strengthen architecture/route/hygiene checks, and complete Gradle dependency verification checksums and CI retry resilience.

* Sat Dec 12 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.5.1-1
- Group the OAuth Admin Console page into tabs (On/off & addresses, Token policy, Clients, Connections, Signing keys) with direct /oauth?tab= links, and point the OAuth and environment documentation at the new tab names.
- Accept static MCP tokens on any MCP host name again, and keep the public MCP address allowed while OAuth is off.

* Sat Dec 12 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.5.0-1
- Manage OAuth from the Admin Console: switch On, Paused and Off without a restart, change OAuth addresses while off, disconnect all connections with a reason, clear pending consents and remove unused DCR clients (V21 schema), and harden dynamic client registration with loopback-only redirects by default, consent binding and per-client pending-consent caps.

* Fri Dec 11 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.4.0-1
- Add optional built-in OAuth 2.1 authorization and resource server for remote MCP clients (V20 schema, PKCE S256, Ed25519 JWKS, token rotation/revocation, optional DCR, and /oauth Admin Console), add desktop status and direct canvas keyboard controls, enable Gradle PGP dependency verification with Node 24 JS test integration, and harden command grammars, local non-link storage, transport bounds, and OS service installers.

* Mon Dec 07 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.3.4-1
- Stabilize mobile Admin UI approvals and denials: exclude static assets, source-offer, download capability, and login/OIDC routes from persistent cookie rotation, align iOS AppleWebKit standalone/WebView fingerprinting with iOS Safari, add bounded single-retry CSRF recovery, proxy HTML-intercept detection, bfcache/background session sync, inline per-card step-up/re-login prompts, mutual approve/deny locking, and 44px mobile touch targets.

* Mon Dec 07 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.3.3-1
- Add dedicated /updates Admin UI menu and SVG/ICO favicons, consolidate duplicate capacity/session/theme controls into single sources of truth, harden cross-origin MCP route pinning, Windows command-grammar guards, embedded database path protection, and resident daemon lock/waiter lifecycle reliability.

* Sun Dec 06 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.3.2-1
- Harden read-only command classification, sensitive-path detection, POSIX/Windows command-grammar guards, environment override validation, and secret-store path checks; make per-principal watch slot accounting atomic, poll all active daemon watches fairly, and harden resident daemon IPC timeouts, strict route matching, host metadata priority, autostart reliability, monotonic wait timing, and shutdown confirmation.

* Sun Dec 06 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.3.1-1
- Add long-polling Antigravity sidecar relay with immediate error lease release and transient retry, SessionStart headless daemon auto-launch and daemon --stop, multi-slice Claude Code wait_next and mcp_server matching, Codex server-name normalization, and resident daemon per-route token isolation.

* Sun Dec 06 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.3.0-1
- Add async multiplexed POST /api/operations/watch, opt-in resident completion daemon and credential-free Antigravity sidecar relay, per-tool 24-tool MCP SHA-256 description integrity gate, and security/reliability hardening across command policy, secret storage, session re-authentication, and environment overrides.

* Fri Dec 04 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.2.2-1
- Align native Claude Code, Codex, and Antigravity hook contracts, add CompletionWaker idle session wake, and fix fresh-install watcher directory creation.

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.2.1-1
- Add multi-origin completion-watch.json routing, Cloudflare Access pass-through headers, device-token metadata observe support, and commercial licensing/contribution policy

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.2.0-1
- Add automatic server completion watcher and 3-host agent notifications in opermand-client, add cross-process inbox locking, and align all 24 MCP tool contracts and handlers

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.1.0-1
- Enable managed runtime environment overrides under BRIDGE_DATA_DIR by default, redesign /bridge settings into pill-tabbed panels, and make global capacity read-only in /servers

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.0.1-1
- Run supervised JVM exit on an independent non-daemon shutdown thread so restarts reliably return exit status 75 to systemd

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 4.0.0-1
- Add DB-backed dynamic target server management with live hot-reload, encrypted write-only UI credentials, SSH connection testing, and remove Agent CLI routes, operation kinds, UI tab, and table (V17/V18)

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.5.0-1
- Add dedicated /sessions admin session management console, harden atomic session rotation, OIDC/desktop step-up binding, command/sync classification, desktop session reaper, transfer cache key tracking, and pre-migration startup validation

* Thu Dec 03 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.4.3-1
- Restore backwards compatibility for legacy [defaults] and deprecated profile keys in profiles.toml and validate target/profile configuration before running ExpandOnStart database migrations

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.4.2-1
- Track EXPIRED persistent session revocation with built-in schema V16 migration, strengthen auth step-up and command/path classification guards, aggregate metrics in SQL, bound caches, harden Linux packaging and self-update rollback, and align bilingual docs

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.4.1-1
- Fall back to ID token iat when OIDC providers omit auth_time (strictly preferring auth_time when present) so Google OIDC logins and ?stepUp=1 re-authentication succeed

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.4.0-1
- Add rotating opaque-cookie persistent admin sessions, verified one-click self-update, mobile history layout fixes, and client/CLI/command-grammar hardening

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.3.0-1
- Harden host key defaults (strict), step-up admin verification, per-agent MCP tokens, and transfer path confinement; package opermand-client and consolidate domain utilities

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.2.2-1
- Resolve OIDC owner sessions across operation inspection, device tokens, remote desktop, and file transfer endpoints

* Wed Dec 02 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.2.1-1
- Admin Console Work cleanup, real tabbed Servers & Policy panel switching, Device Token scope guide, conditional Reconciliation navigation, and graceful shutdown execution draining

* Tue Dec 01 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.2.0-1
- Admin Console UI/UX overhaul, accessibility, dark-mode WCAG AA contrast, and mobile tab navigation

* Tue Dec 01 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.1.0-1
- Bump packaged Opermand release to 3.1.0 (OS keychain, Admin UI workflows, desktop MCP integration, security hardening)

* Tue Dec 01 2026 Opermand Project <https://github.com/jaeseongs95/Opermand> - 3.0.1-1
- Initial systemd RPM packaging with non-root opermand service account and strict permissions
