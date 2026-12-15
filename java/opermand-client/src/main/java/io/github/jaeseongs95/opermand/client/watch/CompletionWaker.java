package io.github.jaeseongs95.opermand.client.watch;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.autostart.CommandTimeoutException;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Dispatches an opaque completion wake marker after a terminal {@code CompletionNotice} has been
 * durably committed to {@link CompletionInbox}, so idle host sessions (Claude Code, Codex, Antigravity)
 * can wake up and consume the completion notice without polling.
 *
 * <p>Never includes remote command text, stdout/stderr, or credentials in the wake marker and never
 * retries automatically.</p>
 */
public final class CompletionWaker {

    private static final Logger LOG = LoggerFactory.getLogger(CompletionWaker.class);
    private static final Pattern UUID_PATTERN = Pattern.compile(
        "^[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-[1-8][a-fA-F0-9]{3}-[89abAB][a-fA-F0-9]{3}-[a-fA-F0-9]{12}$"
    );
    private static final SafeFilesystem SAFE_FS = new SafeFilesystem();
    private static final Set<String> ANTIGRAVITY_ENV_ALLOWLIST = Set.of(
        "ANTIGRAVITY_LS_ADDRESS",
        "ANTIGRAVITY_CSRF_TOKEN",
        "ANTIGRAVITY_PROJECT_ID",
        "ANTIGRAVITY_AGENTAPI_EXE"
    );

    private final Environment environment;
    private final CommandRunner commandRunner;

    public CompletionWaker(Environment environment, JsonMapper jsonMapper, CommandRunner commandRunner) {
        this.environment = Objects.requireNonNull(environment, "environment");
        Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.commandRunner = Objects.requireNonNull(commandRunner, "commandRunner");
    }

    public WakeResult wake(String host, String sessionId, String receiptId, String explicitExecutable) {
        if (sessionId == null || !UUID_PATTERN.matcher(sessionId).matches()
            || receiptId == null || !UUID_PATTERN.matcher(receiptId).matches()) {
            return WakeResult.unavailable("INVALID_WAKE_TARGET");
        }
        Optional<HostKind> hostKind = HostKind.fromWireValue(host);
        if (hostKind.isEmpty()) {
            return WakeResult.unavailable("HOST_WAKE_UNSUPPORTED");
        }
        return wake(hostKind.orElseThrow(), sessionId, receiptId, explicitExecutable);
    }

    public WakeResult wake(HostKind host, String sessionId, String receiptId, String explicitExecutable) {
        Objects.requireNonNull(host, "host");
        if (sessionId == null || !UUID_PATTERN.matcher(sessionId).matches()
            || receiptId == null || !UUID_PATTERN.matcher(receiptId).matches()) {
            return WakeResult.unavailable("INVALID_WAKE_TARGET");
        }
        String marker = "[opermand:completion:" + receiptId + "]";
        return switch (host) {
            case CLAUDE_CODE -> WakeResult.deferred("CLAUDE_NATIVE_HOOK_WAITING");
            case CODEX -> wakeCodex(sessionId, marker, explicitExecutable);
            case ANTIGRAVITY -> wakeAntigravity(sessionId, marker, explicitExecutable);
        };
    }

    private WakeResult wakeAntigravity(String sessionId, String marker, String explicitExecutable) {
        String rawExe = trimToNull(explicitExecutable);
        if (rawExe == null) {
            rawExe = trimToNull(environment.getProperty("ANTIGRAVITY_AGENTAPI_EXE"));
        }
        Path exe = validateExecutableFile(rawExe);
        if (exe == null) {
            return WakeResult.unavailable("ANTIGRAVITY_AGENTAPI_UNAVAILABLE");
        }
        String lsAddress = trimToNull(environment.getProperty("ANTIGRAVITY_LS_ADDRESS"));
        String csrfToken = trimToNull(environment.getProperty("ANTIGRAVITY_CSRF_TOKEN"));
        if (lsAddress == null || csrfToken == null) {
            return WakeResult.unavailable("ANTIGRAVITY_LS_CONNECTION_MISSING");
        }

        CommandRunner.CommandResult sendResult;
        try {
            sendResult = commandRunner.run(
                List.of(exe.toString(), "agentapi", "send-message", sessionId, marker),
                ANTIGRAVITY_ENV_ALLOWLIST
            );
        } catch (RuntimeException ex) {
            return classifyRuntimeFailure(ex, "ANTIGRAVITY_SEND");
        }
        if (sendResult.exitCode() != 0) {
            return WakeResult.unknown("ANTIGRAVITY_SEND_EXIT_NONZERO");
        }
        return WakeResult.requested();
    }

    private WakeResult wakeCodex(String sessionId, String marker, String explicitExecutable) {
        List<String> prefix = resolveCodexCommandPrefix(explicitExecutable);
        if (prefix == null) {
            return WakeResult.unavailable("CODEX_EXECUTABLE_MISSING");
        }
        List<String> cmd = new ArrayList<>(prefix.size() + 6);
        cmd.addAll(prefix);
        cmd.add("queue");
        cmd.add("--thread");
        cmd.add(sessionId);
        cmd.add("--message");
        cmd.add(marker);
        cmd.add("--resume");

        CommandRunner.CommandResult result;
        try {
            result = commandRunner.run(List.copyOf(cmd));
        } catch (RuntimeException ex) {
            return classifyRuntimeFailure(ex, "CODEX_QUEUE");
        }
        if (result.exitCode() == 0) {
            return WakeResult.requested();
        }
        if (result.stderr() != null
            && (result.stderr().contains("No active session found")
                || result.stderr().contains("no rollout found for thread id"))) {
            return WakeResult.unavailable("CODEX_NO_ACTIVE_SESSION");
        }
        return WakeResult.unknown("CODEX_QUEUE_EXIT_NONZERO");
    }

    private List<String> resolveCodexCommandPrefix(String explicitExecutable) {
        String explicit = trimToNull(explicitExecutable);
        if (explicit == null) {
            explicit = trimToNull(environment.getProperty("OPERMAND_WAKE_EXECUTABLE"));
        }
        if (explicit != null) {
            Path exe = validateExecutableFile(explicit);
            return exe != null ? List.of(exe.toString()) : null;
        }
        String managedRoot = trimToNull(environment.getProperty("CODEX_MANAGED_PACKAGE_ROOT"));
        if (managedRoot != null) {
            try {
                Path safeRoot = SAFE_FS.validateSafePath(managedRoot);
                Path launcher = SAFE_FS.validateSafePath(safeRoot.resolve("bin").resolve("codex.js"));
                if (Files.isRegularFile(launcher, LinkOption.NOFOLLOW_LINKS)) {
                    Path nodeExe = resolveAnyFromPath(List.of("node.exe", "node"));
                    if (nodeExe != null) {
                        return List.of(nodeExe.toString(), launcher.toString());
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException ex) {
                return null;
            }
        }
        Path pathCodex = resolveAnyFromPath(List.of("codex.exe", "codex"));
        return pathCodex != null ? List.of(pathCodex.toString()) : null;
    }

    private Path resolveAnyFromPath(List<String> binaryNames) {
        String pathEnv = trimToNull(environment.getProperty("PATH"));
        if (pathEnv == null) {
            pathEnv = trimToNull(environment.getProperty("Path"));
        }
        if (pathEnv == null) {
            return null;
        }
        List<String> entries = splitPathEntries(pathEnv);
        for (String entry : entries) {
            for (String binaryName : binaryNames) {
                Path found = tryResolveBinary(entry, binaryName);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private List<String> splitPathEntries(String pathEnv) {
        String configuredSep = trimToNull(environment.getProperty("path.separator"));
        String delimiter;
        if (configuredSep != null && (";".equals(configuredSep) || ":".equals(configuredSep))) {
            delimiter = configuredSep;
        } else if (pathEnv.indexOf(';') >= 0) {
            delimiter = ";";
        } else if (pathEnv.length() >= 2 && pathEnv.charAt(1) == ':') {
            return List.of(pathEnv);
        } else {
            delimiter = ":";
        }
        String[] raw = pathEnv.split(Pattern.quote(delimiter));
        List<String> entries = new ArrayList<>(raw.length);
        for (String part : raw) {
            String trimmed = trimToNull(part);
            if (trimmed != null) {
                entries.add(trimmed);
            }
        }
        return entries;
    }

    private static Path tryResolveBinary(String entry, String binaryName) {
        try {
            Path entryPath = Path.of(entry);
            SAFE_FS.validatePathSyntax(entryPath);
            Path candidate = entryPath.resolve(binaryName).toAbsolutePath().normalize();
            SAFE_FS.validatePathSyntax(candidate);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            return validateExecutableFile(candidate.toString());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return null;
        }
    }

    private static Path validateExecutableFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        try {
            return SAFE_FS.validateExecutableFile(rawPath.trim());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            return null;
        }
    }

    private static WakeResult classifyRuntimeFailure(RuntimeException ex, String prefix) {
        if (hasTimeoutCause(ex)) {
            LOG.debug("Completion wake '{}' timed out: {}", prefix, ex.getClass().getSimpleName(), ex);
            return WakeResult.unknown(prefix + "_TIMEOUT");
        }
        LOG.debug("Completion wake '{}' failed with {}: {}", prefix, ex.getClass().getSimpleName(), ex.getMessage(), ex);
        return WakeResult.unknown(prefix + "_EXEC_FAILED");
    }

    private static boolean hasTimeoutCause(Throwable ex) {
        for (Throwable cursor = ex; cursor != null; cursor = cursor.getCause()) {
            if (cursor instanceof CommandTimeoutException
                || cursor instanceof HttpTimeoutException
                || cursor instanceof SocketTimeoutException
                || cursor instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    public record WakeResult(WakeOutcome state, String reasonCode) {
        public WakeResult {
            Objects.requireNonNull(state, "state");
        }

        public static WakeResult requested() {
            return new WakeResult(WakeOutcome.REQUESTED, null);
        }

        public static WakeResult deferred(String reasonCode) {
            return new WakeResult(WakeOutcome.DEFERRED, reasonCode);
        }

        public static WakeResult unavailable(String reasonCode) {
            return new WakeResult(WakeOutcome.UNAVAILABLE, reasonCode);
        }

        public static WakeResult unknown(String reasonCode) {
            return new WakeResult(WakeOutcome.UNKNOWN, reasonCode);
        }
    }
}
