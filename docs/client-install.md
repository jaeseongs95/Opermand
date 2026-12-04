# Client Installation and Host Registration

[한국어](client-install.ko.md) · [README](../README.md)

With only `opermand-client.jar` and a Java 25 runtime, you can set up host hooks (Claude Code, Codex, Antigravity) and the local completion inbox. Python, Node, and npm are not required.

## Preparation and setup

A pre-installed Java 25 (JDK/JRE 25) is required. Verify the SHA-256 checksum of the downloaded `opermand-client.jar` against `SHA256SUMS.txt` from the public release assets, then place it in a secure dedicated directory (for example `%LOCALAPPDATA%/Programs/opermand-client` on Windows, or `~/.local/share/opermand-client` on Linux/macOS).

Host hooks are wired based on the embedded manifests (`hooks/claude-code.json`, `hooks/codex.json`, `hooks/antigravity.json`, `hooks/claude-plugin.json`, `hooks/codex-plugin.json`) without overwriting existing other hooks or authentication settings.

For Codex, it registers the `java -jar ... opermand-client.jar --host codex` handler in `~/.codex/hooks.json` while preserving other handlers in the same group; after a background watcher commits a terminal notice to the inbox, it wakes an idle Codex session with an opaque marker via `codex queue --thread <session> --message <marker>`. For Antigravity, it registers `java -jar ... opermand-client.jar --host antigravity --event ...` under the `ssh-completion-inbox` entry in the [official Native hook path](https://antigravity.google/docs/hooks) `~/.gemini/config/hooks.json`, using a grouped `matcher` (`call_mcp_tool|mcp[:_].*(ssh|opermand).*`) and `hooks` array for `PostToolUse` and flat arrays for `SessionStart`, `PreInvocation`, `PostInvocation`, and `Stop`. On Antigravity, `PostToolUse` reads camelCase `conversationId` and `toolCall.args` (`operationKey`) to start background server watching and returns `{}`; once the operation finishes and is committed to the inbox, `PreInvocation` injects the completion notice via `injectSteps` (`systemMessage`) and `Stop` emits `{"decision":"continue","reason":"..."}` once (guarded by `continuationActive` and stop reasons). When `watch` runs in an environment that receives Antigravity's `ANTIGRAVITY_PROJECT_ID`, `ANTIGRAVITY_AGENTAPI_EXE`, `ANTIGRAVITY_LS_ADDRESS`, and `ANTIGRAVITY_CSRF_TOKEN` variables (such as Antigravity's background shell execution; `hooks.json` subprocesses do not receive these variables), the watcher verifies `projectId` via `agentapi get-conversation-metadata` and wakes the idle conversation with an opaque marker via `agentapi send-message`. Claude Code uses the `java -jar ... opermand-client.jar --host claude-code [--wait]` configuration from `claude-plugin.json` / `hooks/claude-code.json`, where `SessionStart` and `PostToolUse` keep a single bounded `asyncRewake` waiter active per session to wake an idle session on completion.

Claude Code registers the local wrapper in the version directory using the existing marketplace identity `ssh-mcp-client-local`. It uses [official marketplace registration](https://code.claude.com/docs/en/plugin-marketplaces) and qualified plugin commands. Because `install --marketplace NEW` can conflict when changing the source of an existing marketplace name, it adds/replaces the source without deletion via `marketplace add NEW --scope user`, then runs `update` for existing user installations or `install` for new installations. This path was measured on TEST Claude Code 2.1.314. Existing plugin permissions and organization policies are not bypassed.

```sh
claude plugin marketplace add /installed/VERSION/.claude-marketplace --scope user --json
claude plugin update ssh-completion-client@ssh-mcp-client-local --scope user --json
# For a new user installation, use the following command instead of update:
claude plugin install ssh-completion-client@ssh-mcp-client-local --scope user --json
```

Before replacing the source, it verifies that the existing directory source resides at `<version>/.claude-marketplace` under the same installation root and is a catalog containing only the single SSH plugin. If there is a foreign source with the same name, another plugin in the catalog, or a registration in a different scope, it aborts before making changes with `CLAUDE_MARKETPLACE_CONFLICT` or `CLAUDE_SCOPE_CONFLICT`. Unrelated marketplaces are never replaced, and marketplace removal or raw registry editing is never used. The generated wrapper includes a brief README and the original distribution LICENSE.

Before modifying settings, the original Codex and Antigravity hook JSON files are backed up to `INSTALL_ROOT/backups/<timestamp-unique-id>/`. For Claude, it selects the user plugin's `id`, `version`, `scope`, `enabled`, `readFromFolder`, and `folderVersion` plus the marketplace's `name`/`source`/`path` from official `plugin list --json` and saves them to `claude-plugin.before.json`. Selected metadata of other plugins is preserved as SHA-256 hashes for comparison. Raw Claude `settings.json`, plugin registries, credentials, and token stores are never opened or copied. If Claude recovery is needed, run official `plugin marketplace add PREVIOUS_SOURCE --scope user` with the preserved previous source, followed by qualified `plugin update ... --scope user --json`, and check the previous `enabled` state. Because backups may contain user hook settings, private permissions on the installation root are preserved. Existing hook configs re-verify the original hash immediately before writing and are replaced via atomic rename of a temporary file in the same directory. An installer lock per installation root prevents concurrent runs.

If existing installed files of the same version match exactly, they are reused without creating duplicate hooks. For Claude, if the official inventory's user scope, `version`, `folderVersion` (when provided), `readFromFolder`, and marketplace source match the installation wrapper, change commands are skipped. Existing disabled choices are also preserved, and upgrades use official qualified `update`. If existing files differ, it aborts with `TARGET_CONFLICT`. Files outside the manifest are neither recursively scanned nor cleaned up. Changing settings or options for the same version produces a different generated launcher and therefore conflicts, so use a new installation root or new version to distinguish them.

## Verification and reload

Applied results are verified by re-reading installed files and hook JSON. For Claude, even after official commands exit 0, installation success is reported only after re-querying the inventory and confirming expected `version`, `folderVersion` (when provided), `source`, user scope, prior `enabled` state, and preservation of unrelated plugin metadata. Any mismatch fails with `CLAUDE_POST_INSTALL_MISMATCH`. This inventory check is distinct from actual hook execution success. Verify with `claude plugin details ssh-completion-client@ssh-mcp-client-local` and an actual completion hook on the host. Run `doctor` with each generated launcher for TEST and PROD to verify existing owner authentication. The installer never performs sign-in or secret changes on the user's behalf.

Verify Codex in a new session. In an open Claude Code session, use `/reload-plugins` or verify in a new session. For Antigravity Native, reload the app or check Settings > Customizations > Hooks in a new session. Host hook enable/trust requirements remain in place without automatic restarts or permission bypasses.

Installations given TEST/PROD origins create `completion-watch.json` and wire it into existing hook commands via `--watch-config` (or the `OPERMAND_WATCH_CONFIG` environment variable). Because completion watching for the same operation starts automatically at tool-completion boundaries, agents are not required to invoke a separate watcher. If connection names differ from the default MCP aliases, list the actual server/tool names under each route's `servers` and `tools` arrays in `completion-watch.json`. Response bodies and literal credentials are never stored in configuration (`token`, `bearerToken`, and `secret` keys are rejected); each route references only an owner-readable `tokenFile` path or an environment variable name (`tokenEnv`, matching `^[A-Z][A-Z0-9_]{1,63}$`). When a route declares `tokenFile` or `tokenEnv`, the client never falls back to global token variables so credentials cannot cross origins. Configured origins are administrator HTTPS origins, not MCP endpoint URLs. Watching reuses existing client code and installs no resident services or additional MCP servers.

Example `completion-watch.json`:

```json
{
  "version": 1,
  "cloudflared": "/path/to/cloudflared",
  "routes": [
    {
      "name": "test",
      "origin": "https://test-approve.example.test",
      "tokenFile": "/path/to/owner-only/tokens/test.tok",
      "tokenEnv": "OPERMAND_TEST_DEVICE_TOKEN",
      "servers": ["test_server_mcp", "ssh-test"],
      "tools": ["ssh-test_submit", "ssh-test_observe", "mcp__ssh-test__submit"]
    },
    {
      "name": "prod",
      "origin": "https://prod-approve.example.test",
      "tokenFile": "/path/to/owner-only/tokens/prod.tok",
      "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
      "servers": ["prod_server_mcp", "ssh-approval-bridge"],
      "tools": ["ssh-approval-bridge_submit", "mcp__ssh-approval-bridge__submit"]
    }
  ]
}
```

When an Opermand origin is protected by Cloudflare Access, configure the optional `cloudflared` executable path (top-level or per-route in `completion-watch.json`, `--cloudflared`, or `OPERMAND_CLOUDFLARED`) so the client reads your existing `cloudflared access login <origin>` cache and sends `cf-access-token` without logging or passing JWTs in process arguments. For headless automation, `CF_ACCESS_CLIENT_ID` and `CF_ACCESS_CLIENT_SECRET` environment variables are also supported.

Verify multi-origin routing and token configuration without printing secret values:

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json doctor
```

You can also target a named route explicitly when running manual watches:

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json --route prod --host claude-code --session <session-id> watch <request-id>
```

## Failure and recovery boundaries

Invalid pins are distinguished as `MANIFEST_HASH_MISMATCH`, corrupted distribution files as `FILE_INTEGRITY_MISMATCH`, modified host settings as `HOST_SOURCE_CHANGED`, modified Claude selected metadata as `CLAUDE_SOURCE_CHANGED`, and concurrent execution as `INSTALL_BUSY`. Errors are printed as JSON with exit code 1, and raw stdout/stderr of external CLIs is omitted to prevent secret exposure. If `failureCode` or `code` in official JSON is in the source-pinned safe-identifier allowlist, it is preserved as `hostCode` to distinguish causes such as `name_taken`; unknown values are never emitted verbatim.

Full transactions spanning installed files, multiple host settings, and the official Claude CLI are not supported. If a failure occurs during application, `partialApply` records installed/completed configs, the in-progress Claude stage, the completed-steps array, and the backup path without automatic rollback. For example, an update failure after `source add` succeeds is distinguished by `claude:plugin-update-started` and `marketplace-added` in the completed array. For failures or timeouts where the Claude CLI applied changes partially, check current state with the official CLI first. Preserve the new version directory and backups, compare against completed steps, and recover manually. Partially copied version directories are protected as conflicts and never overwritten by automatic retries.

Because hosts do not participate in this installer lock, races where settings are written concurrently immediately after the final source check cannot be locked out. Stop editing host settings and concurrent installations before applying. If `.install-client.lock` remains after a forced termination, verify from the lock JSON's PID and target that execution has actually finished, then manually recover only that lock file. The installer never arbitrarily deletes existing versions, backups, or locks. Results without per-OS real-host testing must not be reported as verified for support.
