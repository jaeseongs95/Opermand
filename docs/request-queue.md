# Request admission and SSH execution queue

[한국어](request-queue.ko.md) · [README](../README.md)

Starting in 1.7.2, HTTP admission queuing and SSH execution queuing are separated. HTTP admission is the short ingress wait described below, while SSH execution queuing is the state of waiting in line for an operation that has already received an automatic execution decision or administrator approval.

## SSH execution queue

When the execution slot for the same target is busy or both of the bridge's execution slots are busy, an approved operation is stored as `queued`. On the same target, operations run in the order in which execution approval completed and they entered the queue. Different targets can share available execution slots concurrently.

The global cap on queued operations across all targets is 32. New requests exceeding the limit are rejected with `queue_full` / `execution_queue`, without dropping already-accepted operations. A queued operation remains valid only until the existing request's `expiresAt`; waiting in the queue does not extend its expiration time.

`queued` means **waiting for execution**, not waiting for administrator approval. Call `wait-for-request` with the same request ID and `until: completion` to wait for completion; `until: approval` returns once approval is complete. Do not resubmit or re-approve the operation. Administrators can cancel a queued operation before execution starts.

This execution queue applies to operations that issue a request ID: commands, Python source submissions, file transfers, and CLI installations. Immediate reads (`read-command`) and CLI status checks are separate and can still be rejected if the target is busy. If a read command must also run in sequence, submit it via `run-command` and observe the same request ID.

Right before execution, the bridge re-checks the target, policy, original execution plan, and expiration time. When maintenance or shutdown begins, queued operations that have not started yet are terminated, while running operations follow the existing shutdown procedure. On restart, stored queued operations are recovered as `unknown` and are not automatically re-executed. Disconnecting or cancelling a status check does not cancel the operation.

If an older local CLI displays `queued` as an unknown status, update to the 1.7.2 CLI/stdio tools. If your MCP connection caches the tool list, refresh it to receive the updated status guidance.

## HTTP admission queue

When MCP requests spike, requests that pass authentication are processed in arrival order before tool-server instantiation and body parsing. This queue does not replace existing SSH execution limits or administrator approval records. Being queued is not approval to execute.

Send only a single JSON-RPC message per HTTP request. Array-shaped batch requests previously accepted by the SDK are now rejected before tool execution with `400` and `MCP_BATCH_NOT_SUPPORTED`. This breaking change prevents one waiting call in a batch from releasing a concurrency slot while another call in the same batch bypasses the concurrency cap. This rejection registers neither a command nor an approval request.

| Path | Normal active slots | Admission queue | Max admission wait | Detached long responses |
| --- | ---: | ---: | ---: | ---: |
| MCP | 8 | 32 | 5s | 64 |
| Admin | 4 | 16 | 5s | 8 |

These values are conservative initial caps, not guarantees of overall process memory or throughput. Existing limits—the 1MiB cap on MCP bodies and existing limits on SSH execution, file transfers, and approval history—continue to apply. Incomplete HTTP bodies have a 30-second receive timeout, and headers have a 15-second receive timeout. These timeouts are not SSH command execution timeouts.

When no normal active slot remains, the request is placed in a bounded queue. It is rejected with `REQUEST_QUEUE_FULL` if the queue is full, `REQUEST_QUEUE_TIMEOUT` if 5 seconds elapse before processing starts, or `REQUEST_QUEUE_CLOSED` during shutdown. The HTTP status is `503` with `Retry-After: 1`, and `executionAttempted:false` and `requestSubmitted:false` in the response indicate that processing of the request never started. The server does not automatically run these requests later.

After passing authentication and tool input validation, `wait-for-request` uses separate bounded slots for long responses so long waits do not starve ordinary tool calls. When these slots are full, the server responds with MCP error `REQUEST_WAIT_LIMIT` without creating an approval-wait subscription. Synchronous administrator approval responses also use separate slots, allowing status lookups, rejections, and maintenance requests to use normal slots while awaiting an approval result. Admin and MCP slots are independent of each other, and `/health` responds outside the queue.

Connection closure before start, queue timeout, or service shutdown removes the queued entry. An SSH operation that has already started is never treated as cancelled or re-executed merely because the connection dropped. If an approval request was already registered, check its status using the existing request ID. The admission queue exists only in memory and is not replayed after a restart.

`requestAdmission.mcp` and `requestAdmission.admin` in `/health` report `active`, `queued`, `detached`, `closed`, and the configured caps without including commands, bodies, or credentials. Real server failure causes and load limits must still be judged through separate observation.
