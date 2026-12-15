# Windows GUI Authentication Path Without Persistent RDP

**English** | [한국어](desktop-auth-state.ko.md) · [README](../README.md)

> This document records design notes for owner-assisted desktop authentication on RFB targets. In current Opermand 4.x (`opermand-desktop`), all production desktop sessions (Linux `xvnc` and `rfb`) run over the pure Java RFB 3.8 transport over pinned SSH loopback; the optional native FreeRDP boundary in `native/freerdp-input/` is deferred and not bundled in standard releases. See the [desktop guide](desktop.md). Keeping an RDP window open or altering SAS policy is not required as a prerequisite for agent GUI usage.

One-time owner input and Ctrl+Alt+Delete requests were connected to the existing SSH→loopback RFB transport. Live login, SAS, and agent fixture inputs have not yet been executed. SSH public-key authentication is not claimed to substitute for Windows logon, nor does it establish autonomous GUI completion.

## Product Path

Open the desktop in the management portal and verify that the current screen shows the lock or login screen of the selected Windows server. On the lock screen, this confirmation alone allows requesting Ctrl+Alt+Delete without requiring selection of a login input field that does not yet exist. Once the login screen appears, check the separate confirmation that you directly clicked the Windows input field, then send the password-type input once. The value is cleared from the UI before sending. Enter is not sent automatically; verify the screen and press it directly. The Ctrl+Alt+Delete button passes the same frame and sequence checks and sends an existing RFB key event once. `sent` does not mean Windows accepted the SAS or that login succeeded. The Windows authentication panel appears only on leases opened for Windows targets, leaving Linux GUI observation and input paths unchanged.

`/api/desktop/authenticate` uses existing administrator authentication, `Origin`, owner/epoch/target revision, frame, geometry, and sequence checks. No MCP authentication tool is added. Because of the single lease on the physical resource, the model cannot take over an owner lease screen. Closing the model lease first lets the owner open it in the portal; ending a lease does not log out the OS session.

Input values are never placed in files, settings, tasks, ledgers, audit payloads, or browser storage. The latest input receipt retains neither the value nor a digest of the value, and authentication requests are not retransmitted. After processing, the request buffer is overwritten and the object's value reference is cleared, though immediate physical memory zeroing of JavaScript strings is not guaranteed. The existing portal TLS path is required, and it is unverified whether any proxy logs request bodies separately.

## State and Session-Binding Limits

`desktop-status` and lease responses distinguish `transport_ready`, `auth_required`, `desktop_ready`, and `capture_unavailable`. Fixed Windows read commands query only boot generation, console session ID, WTS state, and lock state; account names, credential files, and policies are not read.

`osSessionId` is the observed console ID, not an RFB capture session. Currently the adapter returns `false` for all session, display, and input verifications, so it never produces `desktop_ready`. When the WTS state generation changes, past frames are discarded. This check does not guarantee atomic binding between WTS and capture or prevent transitions between two observations; unrelated session changes can also expire frames.

Normal login screens can also be seen by the model. `auth_required` is shown as a diagnostic when all queried sessions are locked or no session exists; a locked console alone does not mark another healthy session as requiring authentication. Unverified WTS metadata or query failures do not block the existing input path on a separate RFB screen. Query failures are reported as `transport_ready` with a query blocker rather than assuming capture failure.

## Verification Boundaries and Manual Checks

Automated suites cover regression behavior on synthetic transports and the admin UI, while live Windows OS logon and SAS acceptance must be verified separately on a real target host:

1. Run the Java desktop and server tests, the Node 24 admin UI unit tests, and the Playwright UI suite:
   - `./gradlew --no-daemon :opermand-desktop:test :opermand-server:test`
   - `node --test java/opermand-web/src/test/js/*.test.mjs`
   - `./gradlew --no-daemon :opermand-server:uiPlaywrightTest`
2. On a target host configured with `desktop.enabled: true` and an RFB backend, inspect only the single SAS policy value and the RFB service account/PID without reading the full registry, then observe the locked screen before sending input. Policy allowance and actual SAS acceptance are separate.
3. Have the owner verify the screen, send one required SAS event, submit the one-time credential input, press Enter manually, and confirm the normal desktop without exposing secrets to models or artifacts. Distinguish post-reboot authentication from retaining an existing login session.
4. Close the owner lease before letting an agent open a lease and verify before/after frames and input results on a fresh target state.

Items requiring host-level verification are secure desktop capture, RFB service SAS acceptance, login input acceptance, post-auth capture session, and live session/display binding. Do not collapse distinct host failures under a single generic error.

Official references: [Microsoft SendSAS](https://learn.microsoft.com/en-us/windows/win32/api/sas/nf-sas-sendsas) explains service/uiAccess and SAS policy requirements. [TightVNC Windows Service documentation](https://www.tightvnc.com/doc/win/TightVNC_for_Windows-Installation_and_Getting_Started.pdf) covers pre-login access and Ctrl+Alt+Delete policy, though it is not evidence of success on an actual 2.8.90 installation. [Microsoft OpenSSH key authentication documentation](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement) explains that SSH key sessions do not carry user credentials.
