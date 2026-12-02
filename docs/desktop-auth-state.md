# Windows GUI Authentication Path Without Persistent RDP

[한국어](desktop-auth-state.ko.md) · [README](../README.md)

> This document preserves the owner-assisted authentication path and unverified items from the earlier RFB screen-sharing design. In 2.0.0, the default Windows path for agents is the [dedicated RDP backend](desktop.md). Keeping an RDP window open or altering SAS policy is not required as a prerequisite for agent GUI usage.

One-time owner input and Ctrl+Alt+Delete requests were connected to the existing SSH→loopback RFB transport. Live login, SAS, and agent fixture inputs have not yet been executed. SSH public-key authentication is not claimed to substitute for Windows logon, nor does it establish autonomous GUI completion.

## Product Path

Open the desktop in the management portal and verify that the current screen shows the lock or login screen of the selected Windows server. On the lock screen, this confirmation alone allows requesting Ctrl+Alt+Delete without requiring selection of a login input field that does not yet exist. Once the login screen appears, check the separate confirmation that you directly clicked the Windows input field, then send the password-type input once. The value is cleared from the UI before sending. Enter is not sent automatically; verify the screen and press it directly. The Ctrl+Alt+Delete button passes the same frame and sequence checks and sends an existing RFB key event once. `sent` does not mean Windows accepted the SAS or that login succeeded. The Windows authentication panel appears only on leases opened for Windows targets, leaving Linux GUI observation and input paths unchanged.

`/api/desktop/authenticate` uses existing administrator authentication, `Origin`, owner/epoch/target revision, frame, geometry, and sequence checks. No MCP authentication tool is added. Because of the single lease on the physical resource, the model cannot take over an owner lease screen. Closing the model lease first lets the owner open it in the portal; ending a lease does not log out the OS session.

Input values are never placed in files, settings, tasks, ledgers, audit payloads, or browser storage. The latest input receipt retains neither the value nor a digest of the value, and authentication requests are not retransmitted. After processing, the request buffer is overwritten and the object's value reference is cleared, though immediate physical memory zeroing of JavaScript strings is not guaranteed. The existing portal TLS path is required, and it is unverified whether any proxy logs request bodies separately.

## State and Session-Binding Limits

`desktop-status` and lease responses distinguish `transport_ready`, `auth_required`, `desktop_ready`, and `capture_unavailable`. Fixed Windows read commands query only boot generation, console session ID, WTS state, and lock state; account names, credential files, and policies are not read.

`osSessionId` is the observed console ID, not an RFB capture session. Currently the adapter returns `false` for all session, display, and input verifications, so it never produces `desktop_ready`. When the WTS state generation changes, past frames are discarded. This check does not guarantee atomic binding between WTS and capture or prevent transitions between two observations; unrelated session changes can also expire frames.

Normal login screens can also be seen by the model. `auth_required` is shown as a diagnostic when all queried sessions are locked or no session exists; a locked console alone does not mark another healthy session as requiring authentication. Unverified WTS metadata or query failures do not block the existing input path on a separate RFB screen. Query failures are reported as `transport_ready` with a query blocker rather than assuming capture failure.

## TEST Handoff for Real OS Path: Not Yet Executed

Local Node product tests, live logins, and service changes were not performed. Follow-up 2.0.0 UI fixes were checked by loading source modules directly in authorized local Edge Chromium 156.0.4314.58 across four conditions (Windows/Linux × Korean/English). Screen confirmation for SAS was separated from field-selection confirmation for credentials, and on Linux the Windows auth panel and requests were hidden and blocked. Because this browser check used synthetic APIs, it is not evidence of live OS SAS, authentication, or input success. The generated `web/dist` bundle was not rebuilt either, so the TEST candidate build must incorporate the latest source.

1. Run `node --test test/desktop-state.test.mjs test/desktop-service.test.mjs test/desktop-http.test.mjs test/mcp-contracts.test.mjs test/mcp180-bytes.test.mjs` in TEST/CI. The regression sources cover normal login observation, owner authentication, non-return and non-retransmission of values, SAS ordering, and existing GUI input.
2. Read the single SAS policy value and the `tvnserver` service account and PID, then check the locked screen without input via the existing SSH/RFB adapter. Policy allowance and actual SAS success are separate. Do not read the entire VNC registry.
3. The current TEST portal desktop setting was reported as `enabled:false`. Enabling it was not part of this source implementation; in this state, the portal cannot be opened even with the new UI.
4. On a root-approved TEST candidate, the owner performs screen check → one needed SAS → one-time credential entry → manual Enter → normal desktop confirmation without RDP. Never expose secrets to the model or artifacts. Distinguish post-reboot authentication from retaining an existing login session.
5. Close the owner lease, have the agent observe the new fixture's unique screen, and perform one fixed click and key input. Correlate fixture PID, actual WTS session, `WinSta0/Default`, ready nonce, and before/after frames and input results. Do not reuse prior `r14` results or `session2`.

Remaining items to verify are secure desktop capture, TightVNC SAS acceptance, login input acceptance, post-auth capture session, and agent fixture input. Do not lump these under a single "RDP needed" error. Host evidence of live session/display binding is also unverified.

Official references: [Microsoft SendSAS](https://learn.microsoft.com/en-us/windows/win32/api/sas/nf-sas-sendsas) explains service/uiAccess and SAS policy requirements. [TightVNC Windows Service documentation](https://www.tightvnc.com/doc/win/TightVNC_for_Windows-Installation_and_Getting_Started.pdf) covers pre-login access and Ctrl+Alt+Delete policy, though it is not evidence of success on an actual 2.8.90 installation. [Microsoft OpenSSH key authentication documentation](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement) explains that SSH key sessions do not carry user credentials.
