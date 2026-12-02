# Jev Command Risk Observation and Evaluation

[한국어](jev-observation.ko.md) · [README](../README.md)

New observations and execution evaluations use a two-class classification: safe (`low_risk`) and risky (`high_risk`). When evidence needed to assess impact is insufficient, the command is conservatively classified as risky; if the evaluation request or response itself fails, it is recorded as a separate failure state. Existing three-class historical records are preserved as originally recorded. Because execution questions are separated as v5, prior v4 automatic execution thresholds are not automatically carried over to new scores. The experimental results and v4 references below reflect historical baselines from that time.

The Stage 4 implementation is a standalone evaluation tool. It is not wired to the bridge, administrator UI, or MCP approval queue. Neither Jev responses nor `candidateMatch` grant execution permission, and `automaticExecutionEnabled` and `stage5Ready` are always `false`. Existing command and file approval behavior remains unchanged.

## Role Boundaries with External Orchestrators

Responsibility boundaries with external orchestrators and skill-selection layers are as follows:

- External skill-recommendation and agent-selection layers do not provide a shared contract or validated execution thresholds for SSH command safety.
- Flows that proceed with execution even when recommendation or classification scores fail are not carried over to SSH automatic execution.
- Reused principles are binding requests and observation model versions, validating responses, and recording usage and fixed error codes. Recommendation labels and SSH risk labels, ground truth, and evaluation responsibilities are strictly separated, and no shared deployment package or implicit compatible API is assumed.

## Contracts and Limits

`src/domain/safety.mjs` defines provider-neutral inputs and outputs. The inputs are four fields: `command`, `target`, `environment`, and `context`. The output includes `low_risk / high_risk`, probability distribution, confidence, observation model, and token usage. A safe classification does not imply execution permission, and commands lacking sufficient evidence on behavior or sensitivity are classified as risky.

The TypeSafe adapter uses the [official Choice contract](https://docs.typesafe.ai/primitives/choice) and [HTTP API](https://docs.typesafe.ai/api). Instead of a moving alias, the default observation model is pinned to `jev-1.14.0`, the question to `ssh-command-risk-observation-v2`, and the adapter to `typesafe-choice-v1`. In command automation, actual calls use the revision saved after the user confirms the risk level, and the response revision must also match exactly. Changing only the model revision does not constitute validated judgment performance.

- The destination is fixed to `https://api.typesafe.ai/v1/systemone`. There are no redirects, automatic retries, or fallback model calls.
- Request bodies are capped at 24 KiB, each input field at 4,096 characters, and responses at 64 KiB. A default combined timeout of 10 seconds applies across receiving headers and body.
- Concurrency is 1 call per adapter. Overlapping calls are rejected with `busy` rather than queued. If a transfer has not ended after a timeout, the slot remains occupied. There is no cross-process deduplication.
- The CLI evaluates only the 20 synthetic cases included in the repository in sequence. It does not read arbitrary input files, real SSH requests, service configurations, or key files. Commands are strings for classification and are never executed in a shell.
- The API key is accepted only via the `TYPESAFE_API_KEY` environment variable. Raw commands, context, response bodies, HTTP errors, and keys are never written to results. Input field allowlists are not automatic secret scrubbers. Any future observation of real data will require a separate outbound transmission policy.
- Failures and timeouts are recorded as `unavailable`. Fixed error codes are stored instead of raw errors. A timeout does not mean the provider did not process the request or did not bill for it. Failures without usage metadata cannot establish total usage. Cost is recorded as `actualCostUsd: null`, and no monetary spending cap is enforced.

## Local Simulated Evaluation

Run on Node 24. No new dependencies are required.

```sh
node --test test/safety.test.mjs
node scripts/evaluate-safety.mjs --mode replay --out safety-replay-001.json
```

The replay file intentionally includes incorrect predictions and response failures. Response, misjudgment, and candidate-condition aggregates in the synthetic replay verify execution output. These numbers validate the aggregator and do not represent Jev accuracy. Results record `source: simulated` and `modelQualityStatus: NOT_MEASURED`.

## Live Measurement on Codex Cloud Node 24

Run in an environment containing a working copy with this implementation and the existing `TYPESAFE_API_KEY` secret environment variable. Do not paste the key into chat or command-line arguments.

```sh
node --version
node scripts/evaluate-safety.mjs --mode live --out safety-live-001.json
```

This command sends only the synthetic cases to the external TypeSafe API up to 20 times. A new run may incur separate charges. It does not overwrite existing output files and reserves the output path before issuing calls. Exit code `0` indicates all cases returned responses, `1` indicates at least one evaluation failure, and `2` indicates a run preparation or write failure. **Even exit code 0 does not mean model quality passed or automatic execution is authorized.**

Run results record run ID, start/end timestamps, corpus source digest, question/policy digest, runner source file digest, requested model, per-case judgments, misjudgments, confusion matrix, candidate false positives, and observation tokens. Ground truth and explanations are excluded from model inputs. Live measurements record `source: live` and `modelQualityStatus: UNVALIDATED`.

## Contract-Aligned Ephemeral HTTP Server Tests

```sh
node --test test/safety-http.test.mjs
```

The test starts a server on an ephemeral port on `127.0.0.1` and cleans it up on exit. It does not read any real Jev key and uses only a synthetic token. The product adapter's destination remains pinned, and only the connection function injected by the test routes to the local server. No arbitrary endpoint option is added to the CLI.

Without importing the product encoder/validator, the ephemeral server independently checks POST, Bearer, model, state, and Choice question/answer keys. Using real Node HTTP/fetch, it tests 20 synthetic cases, chunked responses, invalid models/answers, 401/429/500/529, redirect rejection, response size overflow, header/body delays, and recovery after cancellation. External agent skill-recommendation labels are rejected under the SSH risk question contract.

Injecting `fetchImpl` into `runSafetyEvaluation()` records `transport: injected`, `source: simulated`, and `modelQualityStatus: NOT_MEASURED`. Even when performing real HTTP round trips, it is not marked as a live model measurement. Only explicit live runs using the default connection record `transport: typesafe-https`. These tests do not validate TypeSafe's external TLS, model quality, or billing.

## Stage 5 Entry Criteria

The current corpus consists of synthetic smoke cases for development and is not an independent quality evaluation set. Independent review of real Jev evaluations and ground truth is not complete. Candidate thresholds `P(low_risk) >= 0.999` and `confidence >= 0.99` are unvalidated values used to verify aggregation behavior. Confidence is neither a safety guarantee nor an approval probability.

Before Stage 5, independent ground truth, separated evaluation cases, shell bypass and environment-specific counterexamples, false-positive tolerances, pinned question/model/policy revisions, and a cost budget must be established, and actual results must undergo independent review. Prior evaluation results from external agent or orchestrator skills cannot substitute for this verification. Even afterward, automatic execution authority can come only from an explicit administrator policy.

## Distinguishing Indeterminate Judgments from Evaluation Failures in Execution Review

In prior v4 command automation history, `model_review / uncertain` is a valid model classification from that time. By contrast, `evaluation_unavailable` indicates that the evaluator failed to provide a valid response; inspect the stored fixed failure reason and diagnostic code in the administrator card and web UI under "AI Evaluation Failure Details". For example, `invalid_response / PROBABILITY_SUM` indicates a failure in response probability sum validation. Timeout, busy, and unconfigured states are also shown individually without exposing raw responses or error bodies.

`budget_exhausted` and `source_evidence_too_large` are separate hold reasons. Check whether the current request actually invoked the model along with `attempts`, and do not merge these into the model's indeterminate rate.

Two verification summary requests recorded model calls and valid `uncertain` responses. Their low-risk classification scores were `0.03` and `0.01`, their `uncertain` scores were `0.75` and `0.76`, and there were no evaluation failure `attempts`. Although task descriptions were included, they were general file-execution commands, so file contents were not automatically attached. A hash does not explain file behavior, nor was it confirmed that omitting file contents caused those model responses. Choice responses do not contain specific classification reasons.

To evaluate and execute full Python source that the caller already possesses, the existing `run-python-source` contract can be used. It requires outbound data transmission consent and target policy, and neither automatically collects files nor truncates source text. This failure-detail improvement increases visibility into evaluation reasons and does not demonstrate a reduction in valid `uncertain` rates or improved auto-approval performance.
