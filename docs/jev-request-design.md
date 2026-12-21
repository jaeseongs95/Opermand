# Historical Design Notes: Automated Approval & Explicit Python Source Execution

**English** | [한국어](jev-request-design.ko.md) · [README](../README.md)

> **Historical Archive (`4.0.0`+):** External LLM-based approval evaluation scripts were removed in Opermand `4.0.0`. Deterministic command safety policies and explicit `python-source-v1` SSH execution are implemented in `opermand-domain` and `opermand-ssh` (`./gradlew :opermand-domain:test :opermand-ssh:test`).

## Background and Goals

This archival design document records the measurement methodology, root-cause separation, and explicit source-execution contract (`python-source-v1`) developed to reduce unnecessary manual approval clicks without weakening security boundaries.

Key design principles:

- **Per-target policy thresholds:** Approval thresholds belong to each administrator and target policy rather than hardcoded product targets.
- **Measure before changing:** Separate automated approvals, registered-command bypasses, manual approvals, expired/denied/failed requests, policy gates, evaluation unavailability, and post-approval execution-entry failures before proposing changes.
- **Preserve strict security gates:** Sensitive-input blocks, outbound transmission consent, `sudo` controls, and command blocklists must never be bypassed to increase auto-approval rates.
- **Zero observed errors is not zero risk:** Synthetic test fixtures and small sample sizes never prove general operational safety.

## Measurement Cohort Model

When evaluating approval workflows over a submission-time cohort (such as 24-hour or 7-day windows), separate each unique command request into mutually exclusive categories:

| Category | Interpretation |
| --- | --- |
| Automated start | Requests started automatically under configured policy without manual confirmation |
| Registered-command bypass | Contribution of pre-approved command lists; tracked separately from heuristic/model paths |
| Manual user approval | Requests confirmed interactively by an administrator |
| Unprocessed / expired / denied / failed | Kept visible so denominators do not include only approved requests |
| Policy gates | Outbound consent disabled, `sudo`, sensitive data detection, missing context, policy revision mismatch |
| Evaluation unavailable vs. valid hold | Separate connectivity/configuration/timeout failures from valid risk or uncertainty holds |
| Approved but failed to start | Execution-entry or concurrency failures are not counted as policy misjudgments |

## Root-Cause Design Guidelines

- **Missing context:** Supply purpose, expected effect, target scope, verified facts, and explicit unknowns in the initial request rather than adding extra manual prompts.
- **Evaluation unavailability:** Isolate authentication, connectivity, timeout, and response-validation failures first; never treat infrastructure errors as prompt problems.
- **Unverified scripts or file sensitivity:** Report unknowns explicitly; file hashes or recoverability claims do not substitute for inspecting actual source behavior.
- **Input sensitivity vs. question semantics:** Keep question contract changes, string/object formatting, and factual source enrichment separated during comparison experiments. Always version contract changes independently instead of silently re-binding existing policies.

## Explicit Evidence-Execution Binding (`python-source-v1`)

To prevent partial-input execution hazards (where plain `stdin` piping to an interpreter can execute a truncated prefix before EOF), Opermand introduced an explicit Python execution contract (`python-source-v1`), maintained in `opermand-ssh`.

### Fixed Receiver Contract

- Invokes `/usr/bin/python3 -I -B -S -X utf8` (with `sudo -n --` prepended and bound into the plan digest only when `elevate=true` is explicitly requested and permitted).
- Verifies total input byte length, SHA-256 digest, EOF, strict UTF-8 decoding, and Python syntax **before** executing from the verified in-memory buffer.
- Sets `argv[0]` to `<ssh-python-source-v1>`, omits `__file__`, binds runtime `stdin` to EOF, enforces an explicit absolute `cwd`, and uses UTF-8 `stdout`/`stderr`.
- Clears `os.environ` before body execution and sets only a fixed minimal environment contract: `LANG=C.UTF-8`, `LC_ALL=C.UTF-8`, and `PATH=/usr/bin:/bin`.
- **Non-goals:** `python-source-v1` is not a sandbox and does not guarantee that arbitrary Python imports, dynamic calls, permissions, or side effects are safe; it guarantees exact source integrity and explicit execution binding.

### SSH Adapter & Policy Integration

- **Separate execution path:** Explicit source execution is kept separate from shell command-string execution. The adapter recomputes body, arguments, manifest, and plan digest before transmission.
- **Target & profile freshness:** Rejects read-only profiles, TTY profiles, implicit `profile.workdir` profiles (requiring explicit `cwd`), and stale connection profiles whose configuration differs from the active target registry.
- **No silent retry:** Transport exceptions become unknown-outcome errors without exposing raw source and without automatic retransmission or re-execution.
- **Policy constraints:** Command-name pre-allow bypasses never apply to `source` requests. Raw source is held only in bounded server memory and is never written to audit logs, SQLite persistence, or MCP outputs. It is readable only by authenticated administrators for pending review (`GET /api/:id/source` with `Cache-Control: no-store`), rendered safely via `textContent`, and discarded immediately upon terminal state or server shutdown.

## Verification

Current deterministic command safety policies and `python-source-v1` receiver/SSH transport behavior are verified by Gradle test suites:

```bash
./gradlew --no-daemon :opermand-domain:test :opermand-ssh:test
```
