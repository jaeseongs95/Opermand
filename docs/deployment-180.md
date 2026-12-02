# 2.0 Deployment and Legacy History Migration

[한국어](deployment-180.ko.md) · [README](../README.md)

The 2.0.0 candidate retains `scripts/deploy180.mjs` and its document filename. `180` is an identifier for the existing deployment and migration path, not the current product version. Migration fixture, state file, and receipt names, as well as past execution records, are kept unchanged. Full testing, packaging, installation, and deployment of the final candidate—including the UUID server and release clients—are verified with separate evidence.

`scripts/deploy180.mjs` is a Node.js 24 deployment entry point that does not start the app or depend on the app's HTTP API. It invokes `inspect`, `stage`, `activate`, `verify`, and `recover` individually. It does not install services, replace unit/env files, generate SSH keys, or reset authentication. It assumes an existing managed service and an active symlink pointing to `app/releases/...`. Legacy services installed in a regular directory are not moved automatically by this tool.

This tool runs on the deployment host. Project product tests run on test servers, GitHub Actions, and Cloud; no local product test harness or Docker setup is added.

## Deployment Plan

Unified release assets are created in a new, non-existent absolute directory with `npm run package:release -- --output /absolute/new/portal-2.0.0-release`. This produces four server/client `.tar.gz`/`.zip` archives and a unified `SHA256SUMS` file, and rejects an existing output directory. Packaging was not run when editing this document. Clients require a separate existing Node.js `>=24.2.0 <25`, a trusted `cloudflared`, and an owner login cache; runtime and credentials are not bundled into client assets. A second local MCP server is optional.

The SHA-256 of the official server package's `release-manifest.json` is pinned as `generation`. The plan file contains only paths and public service control commands—never secrets, tokens, or login settings. The deployment plan is administrator input and is never accepted via web requests.

```json
{
  "generation": "<64-character SHA-256 of release-manifest.json>",
  "sourceDir": "/srv/portal-candidate/opermand-2.0.0",
  "appRoot": "/var/lib/ssh-mcp/app",
  "activePath": "/var/lib/ssh-mcp/app/approval-bridge",
  "dataRoot": "/var/lib/ssh-mcp/transfers",
  "healthUrl": "http://127.0.0.1:3000/health",
  "service": {
    "stop": ["/usr/bin/systemctl", "stop", "ssh-approval-bridge.service"],
    "start": ["/usr/bin/systemctl", "start", "ssh-approval-bridge.service"],
    "status": ["/usr/bin/systemctl", "is-active", "--quiet", "ssh-approval-bridge.service"],
    "stoppedExitCode": 3
  }
}
```

Set the port in `healthUrl` and `dataRoot` to the actual values of the target installation; the tool does not read auth or environment files to guess them. In Linux native deployments, invoke it as root with the same Node binary as the existing installation. `dataRoot` must be owned by the service account. Migration child processes run under that UID/GID to preserve ownership of new SQLite files.

```sh
sudo /opt/ssh-approval/node/bin/node scripts/deploy180.mjs inspect --plan /srv/portal-deploy180.json
sudo /opt/ssh-approval/node/bin/node scripts/deploy180.mjs stage --plan /srv/portal-deploy180.json
sudo /opt/ssh-approval/node/bin/node scripts/deploy180.mjs activate --plan /srv/portal-deploy180.json
sudo /opt/ssh-approval/node/bin/node scripts/deploy180.mjs verify --plan /srv/portal-deploy180.json
```

`inspect` is read-only and reports the current release, file count, and free space. `stage` copies only files listed in the manifest into a new directory, verifies hashes, runs `npm ci --omit=dev --ignore-scripts`, executes the existing import check, and renames it to `releases/<generation>`. It also pins the prior release and manifest. Changing the plan for the same generation is rejected with `DEPLOY_PLAN_CHANGED`.

`activate` confirms the active symlink matches what was staged and stops the service. Once the status command confirms the service is stopped, on initial migration it archives and migrates the source DBs; if a migration was already completed, it reuses that evidence after verifying the archives and journal as described below. It records a fingerprint of the entire new persistent store, atomically renames a temporary symlink over the active symlink, and starts the service. Because pre-start state is written to disk before attempting start, a lost response is not mistaken for non-execution. Stopping and starting the service causes a brief outage on that installation.

`verify` checks the active symlink, manifest SHA-256, service running state, and `healthy`, `version`, and `deploymentGeneration` from `/health`. `deploymentGeneration` must match the manifest SHA-256 of the running source. A plain HTTP 200 is not treated as deployment completion.

## History and Original Preservation

`src/adapters/storage/operation-migration.mjs` opens the existing `requests(id,body,digest)` schema in `command-automation.sqlite` and `agent-cli.sqlite` using read-only SQLite. Because it does not invoke the legacy adapters, adapter-initialization state mutations are avoided. It never modifies `policy`, request JSON, or request digests in the source DBs. Unknown schemas, leftover WAL/journal files, actively changing sources, and capacity overflows fail explicitly.

The history capacity contract below is the scope verified in the current implementation and the pinned source-patch TEST regressions below. Each of the two sources is read up to 10000 rows, 64MiB total UTF-8 bytes of request `body`, and 256KiB per row. Each SQLite file itself is capped at 128MiB. The default journal budget for new operations is separately 10000 rows and 64MiB, preserving explicit `maxRows` and `maxBytes`. These limits are separate from CPU-based queue and concurrency limits.

`retainedHistoryBudget` in the migration receipt has `{count, bytes, sources: [{source, count, originalBytes}]}`. `bytes` is the exact sum of UTF-8 JSON body and canonical contract bytes across migrated rows. `originalBytes` is the UTF-8 byte sum of `JSON.stringify(legacy.original)`, not the source SQLite file size or SQLite internal storage. Up to two sources are registered in the separate retention budget with up to 10000 rows and 64MiB of normalized originals each. Byte usage for new operations is calculated as `liveBytes = total body+contract bytes − Σ min(current row bytes, original retained baseline bytes)`. Consequently, space freed by shrinking other history rows cannot be diverted to new rows. If the same row grows back up to its original retained baseline, it stays within the existing allowance, and only the excess counts against the new-operation budget. Originals and digests are preserved, and retrying the same migration does not double-count the retention budget.

Rows, events, and retention budgets are written in the same SQLite transaction of up to 128 rows. A failed batch rolls back both the DB and in-memory budget, leaving previously committed batches, sources, and archives intact. If rollback itself fails, the connection is discarded with `OPERATION_TRANSACTION_UNCERTAIN` and no further work runs on that connection. When reopened, the budget is recomputed from the actual DB. The `operation_legacy_budget` auxiliary table preserves the budget across restarts; any unregistered legacy row left by an interrupted prior migration is validated by reconstructing its exact import projection, version 2, and contract from `legacy.original` and registered in the budget without modifying body, version, or events. Mismatched rows are rejected with `INVALID_LEGACY_IMPORT_BASELINE` so altered rows never become a free baseline. The default history query range also adds the retained history count to the new-operation row limit. Migrated `unknown` entries are never re-executed and are excluded from the new-operation `unknown` admission budget while remaining in the public `unknown` total. Scheduler snapshots and enqueue-time `unknown` admission checks use SQL status aggregations rather than fetching and JSON-parsing all retained history bodies. Source row/byte or normalized-original overflows fail with `LEGACY_HISTORY_CAPACITY`, distinct from `OPERATION_CAPACITY` for new-operation budgets.

First, both source DBs are copied to `appRoot/legacy-archives/<generation>/` and hash-verified. Archive files have mode `0400`. In root deployments, archives and directories are pinned to root ownership after successful migration. Source DBs remain untouched. `completed`, `failed`, `cancelled`, `expired`, `denied`, and `unknown` histories are explicitly imported with their matching states into the new operation store. All other legacy operations are imported solely as `unknown` evidence and are never queued or re-executed. Originals remain in `legacy.original` and existing digests in `legacy.digest`. Retrying the same source permits only identical contents.

Once initial migration completes, the original generation, `dataRoot`, and migration receipt are saved to `appRoot/deployments/legacy-migration.json`. Subsequent generation deployments do not re-import `command-automation.sqlite` or `agent-cli.sqlite`, which may continue to change afterward. Instead, the immutable archives from the original generation are checked against the receipt's SHA-256 and row counts, and each request key's `legacy.original` and `legacy.digest` in `operations.sqlite` are verified against the archives before reusing the completion evidence. Current operation states or results are never overwritten with old history.

However, if a fallback recovery allowed a legacy 1.7 release to become a writer again before re-deploying 1.8, both live source DBs are also checked against the initial migration receipt. Added/missing files or SHA-256 changes are rejected with `LEGACY_MIGRATION_SOURCE_CHANGED`. History added by the legacy service is neither silently dropped based solely on the completion marker nor automatically re-imported; an explicit migration plan must be determined while preserving sources and archives.

State files from an earlier deployment tool lacking a completion marker can also be inherited if the immediately preceding generation reached `switching`, `start-attempted`, `activated`, `verified`, or `recovered` and holds a valid migration receipt, passing the same archive and journal checks. Incomplete stages such as `migrating` are not completion evidence. Existing 1.8 installations without a receipt, corrupted markers, mismatched `dataRoot`, altered archives, missing canonical rows, and original/digest conflicts for the same request key are rejected. Symlinks for archive directories and symlinks or multiple hardlinks for archive files are also rejected. Incomplete evidence is never hidden by generating new keys or re-importing live sources, and source DBs and the canonical journal are never automatically overwritten or deleted.

When the existing `requests.request_key` column is present, its exact value becomes the request key in the new journal; `legacy:<source>:<id>` is used only for legacy rows where the column is absent or `NULL`. Because the new journal uses global request keys, sources, request keys, IDs, originals, digests across both sources and the existing canonical history are queried and validated before creating the archive directory or writing batches. Identity conflicts halt with `OPERATION_KEY_CONFLICT` without writing new rows for this migration. Keys are never renamed arbitrarily and existing results are never overwritten. This pre-check does not guarantee whole-migration atomicity across mid-flight I/O failures: valid partial history committed before such a failure may remain, though the service is not switched over and both source DBs and SHA-256 archives remain intact. Conflicts must be resolved via explicit history mapping rather than re-submitting execution under a new key.

Existing command outputs keep their existing files and expiration timestamps, with the default retention TTL of 1 hour. Already expired or deleted outputs, and outputs never persisted initially, cannot be restored. History migration does not extend output retention, and commands are never re-executed to regenerate output. Memory-backed transfer IDs from 1.7 are not resumed either. Paths reading outputs and policies in the live app must be confirmed separately through 1.8 app integration checks.

## Recovery Boundaries

```sh
sudo /opt/ssh-approval/node/bin/node scripts/deploy180.mjs recover --plan /srv/portal-deploy180.json
```

There is no automatic rollback immediately after failure. The operator checks the failure receipt and stage in `appRoot/deployments/<generation>.json` and runs the command above. `recover` works even without the staged source directory. It first stops the service, then compares byte hashes, mtimes, and file listings across the active symlink and all supported persistent data. It inspects not only the operations DB, but also legacy history/policy/maintenance DBs, command-output manifests/payloads/streams, transfer parts/JSON, and quarantined files/diagnostics under `orphans`. New stores or unknown items also block recovery.

If this fingerprint changed after attempting to start the new service, recovery is refused with `DOWNMIGRATION_FORBIDDEN_AFTER_WRITES`. Startup initialization and TTL cleanup are conservatively treated as new writes. In this case, the service remains stopped with the new DB, outputs, and candidate link preserved; recover forward with a fixed release capable of reading the persistent schema rather than rolling new data back to an older schema. Only when zero writes are confirmed does it verify the pinned previous manifest, restore the symlink, and start the prior service. Old DBs are never overwritten and new DBs are never deleted.

Concurrent invocations are rejected via `.deploy180.lock`. If a process is forcefully killed, the lock file may remain; only after the administrator verifies the deployment process has actually exited should that lock be removed manually. The tool never automatically deletes another process's lock, nor does it delete failed temporary stages or archives.

Each successful stage writes `portal.deployment-receipt.v1` JSON and `deployments/<generation>-<stage>-receipt.json`. Failures print JSON with a distinguishable `code` and failed stage rather than secrets or child output, exiting with code 1. State files and success receipts have mode `0600`. The product test check is `node --test test/operation-migration-180.test.mjs`, executed on authorized servers or CI.

## Historical Execution Evidence and Current Candidate Limits

This document describes source procedures and failure boundaries and does not claim completed installation or production cutover. The records below reflect pinned candidates at the time and do not extend as passing evidence for the final 2.0.0 candidate. On 2026-11-03 at pinned commit `8ba925e4313934c29bcb6ec74816c148b85c89d6`, running `node --test --test-reporter=tap --test-concurrency=2 --test-timeout=60000 test/operation-migration-180.test.mjs` on TEST Linux Node 24.22.1 produced 15 passed, 0 failed/cancelled/skipped, exit code 0. This is a migration, re-deployment, and recovery regression on isolated fixtures and does not represent full final-candidate testing or live deployment success. Actual service stop/start, production data preservation, and recovery must be verified per run via pinned commit, command, exit code, and receipts.

Subsequent history-capacity and batch fixes were verified in isolated TEST by applying an exact 8-file patch (SHA-256 `248e5da7220c4ef2c818e7cf7660304dc9f5e46a7886c1bd305e0cdcc567505f`) on base commit `12b11e92799d2be652a746085ac2969c99784fa1`. Under UID `mcpbridge`, `node --test --test-reporter=tap --test-concurrency=1 --test-timeout=180000` ran the same five test files (`test/operation-migration-batch.test.mjs`, `test/operation-migration-retained-budget.test.mjs`, `test/operation-store.test.mjs`, `test/operation-migration-180.test.mjs`, `test/operation-scheduler.test.mjs`). Actual TAP results were 47 passed, 0 failed/cancelled/skipped, exit code 0, in 24922.118237ms. The existing 60000ms limit for deployment child processes was maintained. Inputs, commands, and results were pinned in `design180/live-candidate/migration-timeout-r3/execution-receipt.json`, `green-r3.tap`, and `patch-pins.json` in that workspace.

Those checks cover capacity, normal rollback, reopening, and hot-journal recovery regressions on synthetic sources. Fault-injected disk-failure rollback tests were not run; connection-discard paths were inspected in source. Semantic conflicts between any existing partial history and sources on the live service remain a separate verification item. At that time, final manifest, TEST live-service 1.8 cutover, PROD cutover, and release were not considered complete. Editing this document alone does not establish subsequent status or 2.0.0 cutover completion; prior timeouts, failures, and official recovery evidence remain preserved as-is.
