# SSH execution failures and recovery

**English** | [한국어](ssh-recovery.ko.md) · [README](../README.md)

1.7.1 improves request admission queuing, SSH connection recovery, failed-output storage accounting, and execution error diagnostics together. Existing settings, authentication, policies, and command execution permissions continue to apply unchanged.

## Observed failure paths

- When an SSH connection object stayed open while rejecting new `exec`/SFTP channels, the same object could continue to be reused for subsequent requests.
- Output reserves up to `16MiB` before execution. Even when an execution failure left only an empty temporary file, retaining the full reservation for up to 1 hour could exhaust the shared `128MiB` budget if failures accumulated.
- Execution exceptions were lost across multiple boundaries, showing only output `unavailable` to MCP. From that value alone, connection failures could not be distinguished from output storage failures.

In operational scenarios where a target SSH banner responds normally while a pooled session rejects new `exec` or SFTP channels, losing internal exception details before a bridge restart makes it impossible to distinguish transport failures from output storage failures. Preserving structured failure diagnostics and testing these code paths explicitly prevents silent ambiguity.

## Behavior

A connection that suffers a terminal channel-open failure is recovered in a separate subsequent operation. Other in-progress channels are never forcefully closed, nor are failed commands automatically re-executed. If it is uncertain whether a command reached the remote host, the outcome is left in an unknown state. File cleanup also preserves binding to the original connection and target.

Files and records for failed outputs are preserved. Charged capacity is adjusted to the safely observed actual `.part` and `.out` sizes, and the conservative reservation is kept if observation is uncertain. In-progress operations retain their full reservation, and reconciliation of existing charges is deferred while deployment preservation baselines are active. The 1-hour TTL and 1,000-record cap remain unchanged.

`failure` in an execution result contains only fixed `stage`, `code`, `remoteOutcome`, and `automaticReplay: false`. It distinguishes SSH connection, channel, and execution failures, pre-execution output capacity exhaustion, and post-execution output storage failures. Raw error strings, stacks, and credentials are never exposed. `remoteOutcome: not_started` is also not a signal that automatically allows a new execution.

See the [request queue](request-queue.md) for admission queue sizes, timeouts, and overflow responses. Never resubmit a failed operation solely because the existing connection recovered; check the status and stored output of the same request first.
