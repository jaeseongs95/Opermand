# Request admission and SSH execution queue

**English** | [한국어](request-queue.ko.md) · [README](../README.md)

Opermand separates short-lived HTTP admission queuing from durable SSH execution queuing. HTTP admission bounds concurrent ingress parsing, while the SSH execution queue orders operations that have already received an automatic policy approval or administrator approval.

## SSH execution queue

When the execution slot for a target is busy or all global execution slots (`BRIDGE_MAX_CONCURRENCY`, default `2`) are busy, an approved operation enters the `queued` state. Operations on the same target execute in the order they entered the queue, while different targets share available global execution slots concurrently.

The global cap on queued operations across all targets defaults to `32` (`BRIDGE_QUEUE_CAPACITY`). Requests exceeding the limit fail with `queue_full` / `execution_queue` without dropping already-accepted operations. A queued operation remains valid only until its `expiresAt`; waiting in the queue never extends expiration.

`queued` means **waiting for an execution slot**, not waiting for administrator approval. Track progress with MCP `observe` using the same operation `id` (or `operationKey`) and optional `waitMs` (`0`–`60000`), or run background monitoring with `java -jar opermand-client.jar watch` / `daemon` (see [Public MCP Tool Contract](mcp-tools.md)). Do not resubmit or re-approve a queued operation. Administrators can cancel queued operations before execution starts via `cancel` or the Admin Console.

The execution queue applies to operations submitted through `submit` (`kind: "command"`, `"source"`, `"download"`), `files` (`copy`/`move`), and `artifact-finish`. Right before execution starts, Opermand re-validates the target, policy, original execution plan, and expiration time. When maintenance or shutdown begins, unstarted queued operations are terminated while running operations follow shutdown draining. On server restart, persisted queued operations recover as `unknown` and are never automatically re-executed. Disconnecting an `observe` call never cancels the remote operation.

## HTTP admission queue

When HTTP requests spike, authenticated requests are admitted in arrival order before heavy tool execution. Admission queuing does not replace SSH concurrency limits or administrator approval records—being queued is never approval to execute.

Send a single JSON-RPC message per MCP HTTP request. Batch JSON-RPC arrays are rejected with HTTP `400` (`MCP_BATCH_NOT_SUPPORTED`) before tool execution so one waiting call cannot distort concurrency accounting.

| Path | Normal active slots | Admission queue | Max admission wait | Detached long responses |
| --- | ---: | ---: | ---: | ---: |
| MCP | 8 | 32 | 5s | 64 |
| Admin | 4 | 16 | 5s | 8 |

These defaults are conservative initial bounds rather than throughput guarantees. Existing body caps (1 MiB MCP body limit), SSH concurrency limits, file transfer budgets, and receive timeouts (30s body / 15s header) remain enforced.

When normal active slots are full, incoming requests wait in the bounded admission queue and fail with HTTP `503` (`Retry-After: 1`) on `REQUEST_QUEUE_FULL`, `REQUEST_QUEUE_TIMEOUT` (5s wait exceeded), or `REQUEST_QUEUE_CLOSED` (during shutdown), returning `executionAttempted: false` and `requestSubmitted: false`. The server never replays rejected admission requests automatically.

Long-polling `observe` calls (`waitMs > 0`) use dedicated detached response slots so waiting clients do not starve ordinary tool calls (`REQUEST_WAIT_LIMIT` when full). Admin and MCP admission pools are independent, and `/health` responds outside the admission queue.

Client disconnects before execution starts, admission timeouts, or service shutdown remove pending admission entries. Once an SSH operation has started, a dropped HTTP connection never cancels or automatically retries it—re-query status via `observe` with the original operation `id` or `operationKey`. `/health` exposes `requestAdmission.mcp` and `requestAdmission.admin` counters (`active`, `queued`, `detached`, `closed`, caps) without commands, payloads, or credentials.
