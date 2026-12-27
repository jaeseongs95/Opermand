# Administrator Workspace

**English** | [한국어](admin-workspace.ko.md) · [README](../README.md)

The administration menu is divided into Operations, History, Servers, Bridge, and Display Settings. The default view shows pending-approval and in-progress requests across all servers.

## Operations and request details

The filter server only narrows the list. The actual approval target is the server and request identifier recorded on each request. Even if the same command arrives from multiple servers, confirm the target in the request details before acting.

Request details distinguish between approval acceptance and execution outcome. You can continue inspecting the same request's details both while an accepted request is running and after it completes. If an approval response cannot be confirmed, query the status again; do not automatically repeat the approval. Administrator sign-out follows the existing administrator session termination behavior.

Command output is read separately. Even if a request record remains, its output may have expired or be unreadable from the current connection. Do not re-run the original command to resolve an output read failure.

## Server management

On `/servers`, the **Targets** tab lets owners attach new SSH servers, test SSH reachability, toggle enabled status, edit connection settings or write-only encrypted credentials, and detach idle servers without restarting the bridge. Detaching a server requires two-step confirmation and is refused if non-terminal operations or open remote desktop leases remain on that target. Select a server explicitly before managing its policies and capacity overrides. The filter server for the operations list and the policy-editing server are separate states. Navigating from a request to that server's policy does not change the original list filter.

Policies distinguish among saved values, in-progress drafts, and review/save results. When switching to another server, in-memory drafts are preserved per server, but refreshing or closing the page discards them. Credentials and policy drafts are never stored in persistent browser storage.

When test-server mode is actively applied to a target, risk evaluation and individual approvals are skipped. The individual allowlist settings shown below are preserved and take effect again when test-server mode is turned off. Test-server mode does not expand server account permissions or file transfer boundaries. Distinguish between an unsaved test-server draft and the currently saved setting.

On submissions that include removing stale policies, review not only the currently edited server but also any other policies changed alongside it. If the save result is unclear or connection settings have changed, query the current state first.

Command-line tool installation, login status checks, and existing request queries run on the selected server. If switching servers is rejected, check the displayed current server and finish handling any in-progress or confirmation-needed operations first.

## Processing history

Date ranges are based on request creation time. The start date and end date use the browser's local date and are inclusive of the end date. Range search queries persisted command records, unlike filtering only the current queue.

The general request list, persisted command records, command-line tool history, and saved output each have different retention scopes. File transfers may only be available within the scope remaining in the current queue. This feature does not recover historical data that was never persisted in the ledger or extend retention periods. The 24-hour aggregation in auto-approval statistics is also separate from the history query range.

History pages read bounded batches sequentially. States may change or records may be pruned between pages, so pagination does not represent a point-in-time snapshot of the entire dataset. Run a fresh query to check the latest state. Do not interpret the number of displayed rows as the total cumulative request count.

## Bridge and display settings

Bridge environment settings and service restarts can affect all registered servers. Saving a server policy and saving the bridge environment are separate actions. Some settings require a service restart after saving the environment file; verify both the save completion and the restart outcome independently.

The display language in Display Settings is stored only in this browser. Handle any unsaved drafts or pending confirmations before refreshing for a language change. Changing the UI language does not translate raw commands, raw output, or server policies.
