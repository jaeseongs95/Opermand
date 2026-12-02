# Agent Notification on Approval Completion

[한국어](approval-callback.ko.md) · [README](../README.md)

> This document covers 1.x contracts and verification records. In 2.0.0, use the [public MCP tool contract](mcp-tools.md), [agent client connection guide](agent-clients.md), and [PC file transfer client](client-files.md). Do not apply the legacy tool names or limits below to 2.0.0 calls.

An agent that has directed the user to an approval card or portal request calls `wait-for-request` instead of asking the user to reply in chat once approved. The server responds to the waiting call via a state-change callback for the original request. No separate webhook URL or agent/vendor-specific configuration is accepted.

```json
{"id":"48-char-original-request-id","until":"approval","timeoutMs":25000}
```

`until: approval` responds once the request is actually approved and running, or reaches a terminal state such as denied or expired. `until: completion` waits for execution to finish. Requests already decided return immediately. `callback.approved` indicates only that approval occurred, not that execution succeeded; check `callback.executionSucceeded`, `state`, and `auditError` together for execution success. Notifications include only the existing state and a redacted saved-output reference. Read the command output body explicitly via `read-command-output`.

The default wait is 25 seconds, the maximum is 60 seconds, and concurrent waits per target are capped at 64. `callback.event: timeout` is neither an approval nor a failure decision; continue waiting with the same request ID without resubmitting the request or SSH command. `missing`, `expired`, or `unknown` after a server restart is likewise not grounds for re-execution. Cancelling a wait does not cancel command execution or approval.

Notifications are delivered as the response to an active MCP call. If the agent ended its turn without calling wait or its connection closed, the server does not arbitrarily wake the agent. Closing the HTTP connection and shutting down the server release the wait. In stateless MCP, clients that send only a separate cancellation notification may leave the original wait active until its deadline, after which it is reaped. Existing approval policy, audit, execution claim, expiration, and no-retry rules remain in force.
