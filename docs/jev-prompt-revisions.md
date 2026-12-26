# Jev Execution Evaluation Prompt Revisions

**English** | [한국어](jev-prompt-revisions.ko.md) · [README](../README.md)

> **Archived historical record (Opermand 2.x):** The 2.x Jev automation feature documented below was removed in Opermand 3.0 and later releases. This page is retained solely as a historical prompt revision record.

The stored `ssh-command-risk-v4` is the policy contract using the existing three risk labels and user probability threshold. Prompt text changes are distinguished by `AUTOMATION_PROMPT_REVISION` and `AUTOMATION_PROMPT_SHA256`. Because both values are saved in `evaluation` for actual evaluation decisions, older and newer prompt texts under the same contract can be distinguished. Existing records are never rewritten.

This prompt text `ssh-command-risk-v4-evidence-r1` matches the candidate compared across 49 conditional synthetic cases. Exact-label results changed from 46/48 to 47/48, while the 16-case validation set tied at 16/16 on both sides, so it did not pass the pre-defined improvement acceptance criterion. After reviewing those results, the user opted for priority adoption. This choice must not be described as passing model quality validation or completing probability calibration.

Storage policies, models, numeric thresholds, approve/deny/outbound-transmission gates, and fallback rules are unchanged. Removing routing classification names and unverified lists is a separate exploratory diagnostic and is not included in this release. Pinned questions and caller claims about commands, source, and AI purpose remain separate trust boundaries.

This revision applies to the execution auto-approval evaluation question. It does not claim equivalent replacement of pre-registered command-name review or separate observation questions.

Even when a request falls back to manual review due to a response error, format error, or timeout after an actual model call, the prompt identifier is still recorded. Pre-call blocks where the model was never invoked do not create a call record. Because past experiment generators use separate pinned sources, changing the production question does not alter historical wires.
