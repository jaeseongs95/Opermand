package io.github.jaeseongs95.opermand.client.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.BearerTokens;
import io.github.jaeseongs95.opermand.client.ClientEnvPolicy;
import io.github.jaeseongs95.opermand.client.ClientHttpSupport;
import io.github.jaeseongs95.opermand.client.HostKind;
import io.github.jaeseongs95.opermand.client.TerminalOperationStates;
import io.github.jaeseongs95.opermand.client.autostart.AutostartConfig;
import io.github.jaeseongs95.opermand.client.autostart.ClientAutostartManager;
import io.github.jaeseongs95.opermand.client.autostart.ClientPlatform;
import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.autostart.HookLauncher;
import io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner;
import io.github.jaeseongs95.opermand.client.daemon.AntigravitySidecarRelay;
import io.github.jaeseongs95.opermand.client.daemon.DaemonIpcClient;
import io.github.jaeseongs95.opermand.client.daemon.DaemonIpcCommand;
import io.github.jaeseongs95.opermand.client.daemon.ResidentDaemon;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.inbox.CompletionNotice;
import io.github.jaeseongs95.opermand.client.upload.ClientUploadService;
import io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.client.watch.CloudflareAccessHeaderProvider;
import io.github.jaeseongs95.opermand.client.watch.CompletionWaker;
import io.github.jaeseongs95.opermand.client.watch.HttpOperationObserver;
import io.github.jaeseongs95.opermand.client.watch.OperationObserver;
import io.github.jaeseongs95.opermand.client.watch.OperationWatcher;
import io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig;
import io.github.jaeseongs95.opermand.client.watch.WatchStopReason;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;

/**
 * Command and hook dispatcher for the Opermand 3.x PC client CLI.
 */
public final class ClientCommand implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ClientCommand.class);
    public static final long MAX_WAIT_TIMEOUT_MS = 86_340_000L;
    public static final long DEFAULT_DAEMON_WAIT_SLICE_MS = 30_000L;
    static final long HOOK_IPC_TIMEOUT_MS = 1_000L;
    static final long HOOK_REGISTER_IPC_TIMEOUT_MS = 2_000L;
    private static final long DAEMON_STOP_WAIT_TIMEOUT_MS = 5_000L;
    private static final long DAEMON_STOP_POLL_INTERVAL_MS = 25L;
    private static final int MAX_STDIN_BYTES = 262_144;
    private static final int MAX_CURSOR_FILE_BYTES = 128;
    /**
     * Explicit environment allowlist preserved when spawning Opermand's own resident daemon or watcher JVM,
     * keeping headless device tokens and Cloudflare Access Service Token credentials intact while continuing
     * to scrub admin/MCP/host tokens and untrusted interpreter injection variables.
     */
    private static final Set<String> CLIENT_DAEMON_PRESERVED_ENV_KEYS = Set.of(
        "OPERMAND_DEVICE_TOKEN",
        "BRIDGE_DEVICE_TOKEN",
        "CF_ACCESS_CLIENT_SECRET"
    );
    private static final java.util.regex.Pattern HEX48_ID = ClientHttpSupport.HEX48_PATTERN;
    private static final java.util.regex.Pattern OPERATION_KEY_ID = ClientHttpSupport.OPERATION_KEY_PATTERN;
    private static final Set<String> ANTIGRAVITY_NON_CONTINUABLE_STOP_REASONS = Set.of(
        "USER_CANCELED",
        "ERROR",
        "MAX_INVOCATIONS",
        "MAX_FORCED_INVOCATIONS",
        "MAX_TOKEN_BUDGET_EXCEEDED",
        "TERMINAL_STEP_TYPE",
        "TERMINAL_CUSTOM_HOOK"
    );
    private static final Set<String> VALUE_FLAGS = Set.of(
        "--host",
        "--event",
        "--session",
        "--inbox",
        "--state-dir",
        "--wait-timeout-ms",
        "--poll-wait-ms",
        "--origin",
        "--watch-config",
        "--route",
        "--cloudflared",
        "--token-file",
        "--token-env",
        "--file",
        "--operation-key",
        "--uuid",
        "--receipt",
        "--claim",
        "--request-id",
        "--target",
        "--outcome",
        "--exit-code",
        "--terminal",
        "--wake-executable",
        "--watcher-lock",
        "--platform",
        "--name",
        "--executable",
        "--workdir",
        "--home",
        "--arg"
    );

    private final Environment environment;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final PrintStream out;
    private final PrintStream err;
    private final InputStream in;
    private final UploadTransport uploadTransport;
    private final OperationObserver operationObserver;
    private final boolean customUploadTransport;
    private final boolean customOperationObserver;
    private volatile HttpClient defaultHttpClient;
    private volatile UploadTransport defaultUploadTransport;
    private volatile OperationObserver defaultOperationObserver;
    private final Digester digester;
    private final CommandRunner commandRunner;
    private final OperationWatcher.Sleeper watcherSleeper;
    private final long daemonWaitSliceMs;
    private final LongSupplier nanoClock;
    private final Supplier<SimpleAsyncTaskExecutor> daemonExecutorFactory;
    private final TerminalOperationStates terminalStates = new TerminalOperationStates();
    private static final SafeFilesystem SHARED_SAFE_FS = SafeFilesystem.INSTANCE;
    private final SafeFilesystem safeFs = SHARED_SAFE_FS;

    public ClientCommand(Environment environment, JsonMapper jsonMapper, Clock clock, PrintStream out, PrintStream err, InputStream in) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.jsonMapper = ClientHttpSupport.strictJsonMapper(Objects.requireNonNull(jsonMapper, "jsonMapper"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.in = Objects.requireNonNull(in, "in");
        this.uploadTransport = null;
        this.operationObserver = null;
        this.customUploadTransport = false;
        this.customOperationObserver = false;
        this.digester = new Sha256Digester();
        this.commandRunner = new ProcessCommandRunner();
        this.watcherSleeper = Thread::sleep;
        this.daemonWaitSliceMs = DEFAULT_DAEMON_WAIT_SLICE_MS;
        this.nanoClock = System::nanoTime;
        this.daemonExecutorFactory = ClientCommand::defaultDaemonExecutor;
    }

    public ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        Digester digester
    ) {
        this(environment, jsonMapper, clock, out, err, in, uploadTransport, digester, new ProcessCommandRunner());
    }

    public ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        Digester digester,
        CommandRunner commandRunner
    ) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            Objects.requireNonNull(uploadTransport, "uploadTransport"),
            null,
            true,
            false,
            digester,
            commandRunner,
            Thread::sleep,
            DEFAULT_DAEMON_WAIT_SLICE_MS,
            System::nanoTime,
            ClientCommand::defaultDaemonExecutor
        );
    }

    public ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        OperationObserver operationObserver,
        Digester digester,
        CommandRunner commandRunner,
        OperationWatcher.Sleeper watcherSleeper
    ) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            uploadTransport,
            operationObserver,
            digester,
            commandRunner,
            watcherSleeper,
            DEFAULT_DAEMON_WAIT_SLICE_MS
        );
    }

    public ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        OperationObserver operationObserver,
        Digester digester,
        CommandRunner commandRunner,
        OperationWatcher.Sleeper watcherSleeper,
        long daemonWaitSliceMs
    ) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            uploadTransport,
            operationObserver,
            digester,
            commandRunner,
            watcherSleeper,
            daemonWaitSliceMs,
            System::nanoTime
        );
    }

    ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        OperationObserver operationObserver,
        Digester digester,
        CommandRunner commandRunner,
        OperationWatcher.Sleeper watcherSleeper,
        long daemonWaitSliceMs,
        LongSupplier nanoClock
    ) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            Objects.requireNonNull(uploadTransport, "uploadTransport"),
            Objects.requireNonNull(operationObserver, "operationObserver"),
            true,
            true,
            digester,
            commandRunner,
            watcherSleeper,
            daemonWaitSliceMs,
            nanoClock,
            ClientCommand::defaultDaemonExecutor
        );
    }

    ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        Digester digester,
        CommandRunner commandRunner,
        Supplier<SimpleAsyncTaskExecutor> daemonExecutorFactory
    ) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            Objects.requireNonNull(uploadTransport, "uploadTransport"),
            null,
            true,
            false,
            digester,
            commandRunner,
            Thread::sleep,
            DEFAULT_DAEMON_WAIT_SLICE_MS,
            System::nanoTime,
            daemonExecutorFactory
        );
    }

    private ClientCommand(
        Environment environment,
        JsonMapper jsonMapper,
        Clock clock,
        PrintStream out,
        PrintStream err,
        InputStream in,
        UploadTransport uploadTransport,
        OperationObserver operationObserver,
        boolean customUploadTransport,
        boolean customOperationObserver,
        Digester digester,
        CommandRunner commandRunner,
        OperationWatcher.Sleeper watcherSleeper,
        long daemonWaitSliceMs,
        LongSupplier nanoClock,
        Supplier<SimpleAsyncTaskExecutor> daemonExecutorFactory
    ) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.jsonMapper = ClientHttpSupport.strictJsonMapper(Objects.requireNonNull(jsonMapper, "jsonMapper"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.in = Objects.requireNonNull(in, "in");
        this.uploadTransport = uploadTransport;
        this.operationObserver = operationObserver;
        this.customUploadTransport = customUploadTransport;
        this.customOperationObserver = customOperationObserver;
        this.digester = Objects.requireNonNull(digester, "digester");
        this.commandRunner = Objects.requireNonNull(commandRunner, "commandRunner");
        this.watcherSleeper = Objects.requireNonNull(watcherSleeper, "watcherSleeper");
        this.daemonWaitSliceMs = Math.clamp(daemonWaitSliceMs, 1L, 60_000L);
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.daemonExecutorFactory = Objects.requireNonNull(daemonExecutorFactory, "daemonExecutorFactory");
    }

    private static SimpleAsyncTaskExecutor defaultDaemonExecutor() {
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor("opermand-daemon-");
        exec.setVirtualThreads(true);
        return exec;
    }

    @Override
    public void close() {
        HttpClient client;
        synchronized (this) {
            client = defaultHttpClient;
            defaultHttpClient = null;
            defaultUploadTransport = null;
            defaultOperationObserver = null;
        }
        if (client != null) {
            client.close();
        }
    }

    static boolean isFastHookInvocation(String[] args) {
        try {
            ParsedArgs parsed = parseArgs(args == null ? new String[0] : args);
            return parsed.subcommand == null
                && !parsed.help
                && parsed.host != null
                && !parsed.host.isBlank()
                && !parsed.wait
                && !parsed.tokenStdin;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public int run(String[] args) {
        try {
            ParsedArgs parsed = parseArgs(args == null ? new String[0] : args);
            if (parsed.help) {
                printUsage();
                return 0;
            }
            if (parsed.subcommand == null) {
                if (parsed.host == null || parsed.host.isBlank()) {
                    printUsage();
                    return 1;
                }
                return runHook(parsed);
            }
            return switch (parsed.subcommand) {
                case "doctor" -> runDoctor(parsed);
                case "upload" -> runUpload(parsed);
                case "status" -> runStatus(parsed);
                case "record" -> runRecord(parsed);
                case "watch" -> runWatch(parsed);
                case "ack" -> {
                    runAck(parsed);
                    yield 0;
                }
                case "autostart" -> runAutostart(parsed);
                case "daemon" -> runDaemon(parsed);
                case "relay" -> runRelay(parsed);
                default -> {
                    writeError("UNKNOWN_SUBCOMMAND", "Unsupported subcommand: " + parsed.subcommand);
                    yield 1;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException ex) {
            writeError("INVALID_REQUEST", ex.getMessage());
            return 1;
        } catch (UncheckedIOException ex) {
            writeError("IO_ERROR", ex.getMessage());
            return 1;
        }
    }

    private int runHook(ParsedArgs parsed) {
        if (parsed.tokenStdin) {
            throw new IllegalArgumentException("--token-stdin cannot be combined with hook mode stdin");
        }
        HostKind hostKind = validateHost(parsed.host);
        String host = hostKind.wireValue();
        HookContext context = readHookContext();
        String sessionId = firstNonBlank(parsed.sessionId, context.sessionId);
        String event = firstNonBlank(parsed.event, context.event);
        HookEvent hookEvent = HookEvent.fromWire(event).orElse(null);
        WatchRouteConfig routeConfig = (hookEvent == HookEvent.POST_TOOL_USE || hookEvent == HookEvent.SESSION_START)
            ? loadOptionalWatchConfigSafely(parsed)
            : null;
        boolean matchedOpermandTool = isOpermandToolName(context.toolName, context.mcpServerName, context.mcpToolName)
            || (routeConfig != null && routeConfig.matchTool(context.toolName, context.mcpServerName, context.mcpToolName).isPresent());
        if (hostKind == HostKind.CLAUDE_CODE && hookEvent == HookEvent.POST_TOOL_USE
            && context.toolName != null && !matchedOpermandTool) {
            return 0;
        }

        CompletionInbox inbox = openInbox(parsed.inbox);
        if (!parsed.wait && hookEvent == HookEvent.SESSION_START && routeConfig != null && !routeConfig.routes().isEmpty()) {
            String watchConfigRaw = firstNonBlank(parsed.watchConfig, environment.getProperty("OPERMAND_WATCH_CONFIG"));
            if (watchConfigRaw != null) {
                maybeEnsureBackgroundDaemon(parsed, watchConfigRaw, inbox, routeConfig);
            }
        }
        if (!parsed.wait && hookEvent == HookEvent.POST_TOOL_USE && context.pendingOperation != null
            && (context.toolName == null || matchedOpermandTool)) {
            maybeSpawnBackgroundWatcher(parsed, host, sessionId, inbox, context, routeConfig);
        }

        List<CompletionNotice> pending;
        if (parsed.wait) {
            WaiterSlot waiterSlot = acquireWaiterSlot(inbox, host, sessionId);
            if (waiterSlot == null && sessionId != null && !sessionId.isBlank()) {
                return 0;
            }
            try {
                long waitMs = Math.clamp(parsed.waitTimeoutMs != null ? parsed.waitTimeoutMs : MAX_WAIT_TIMEOUT_MS, 0L, MAX_WAIT_TIMEOUT_MS);
                long startNanos = nanoClock.getAsLong();
                pending = tryDaemonWaitNext(parsed, inbox, host, sessionId, waitMs, startNanos)
                    .orElseGet(() -> {
                        long remainingMs = Math.max(0L, waitMs - elapsedMillis(startNanos));
                        return inbox.waitForPending(host, sessionId, remainingMs);
                    });
            } finally {
                releaseWaiterSlot(waiterSlot);
            }
            if (hostKind == HostKind.CLAUDE_CODE && !pending.isEmpty()) {
                Map<String, Object> wake = new LinkedHashMap<>();
                wake.put("notice", "[Opermand completion notice]");
                wake.put("host", host);
                if (event != null) {
                    wake.put("event", event);
                }
                wake.put("pendingCount", pending.size());
                wake.put("notices", summarizeNotices(pending));
                err.println(writeJson(wake));
                return 2;
            }
        } else {
            pending = tryDaemonListPending(parsed, inbox, host, sessionId)
                .orElseGet(() -> inbox.listPending(host, sessionId));
        }

        if (hostKind == HostKind.ANTIGRAVITY) {
            writeAntigravityHookOutput(event, context.stopBlocked(), pending);
            return 0;
        }

        if (!pending.isEmpty()) {
            writeStandardHostHookOutput(host, event, context.stopBlocked(), pending);
        }
        return 0;
    }

    private record WaiterSlot(FileChannel channel, FileLock lock) {
    }

    private WaiterSlot acquireWaiterSlot(CompletionInbox inbox, String host, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        FileChannel ch = null;
        try {
            Path parent = inbox.inboxFile().getParent();
            Path workDir = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
            String hash = digester.digestUtf8(host + "|" + sessionId).hex().substring(0, 24);
            Path waitersDir = safeFs.ensureOwnerDirectory(workDir.resolve("waiters"));
            Path lockFile = CompletionInbox.validateSafePath(waitersDir.resolve("wait-" + hash + ".lock"));
            safeFs.rejectReparsePoint(lockFile, false);
            ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            safeFs.applyOwnerFilePermissions(lockFile);
            FileLock lock = ch.tryLock();
            if (lock == null) {
                ch.close();
                return null;
            }
            return new WaiterSlot(ch, lock);
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            LOG.warn("Waiter slot rejected by safety or I/O check for host '{}' ({})", host, ex.getClass().getSimpleName());
            closeWaiterChannelQuietly(ch, ex);
            return null;
        } catch (IOException | OverlappingFileLockException ex) {
            LOG.debug("Unable to acquire waiter slot for host '{}' ({})", host, ex.getClass().getSimpleName());
            closeWaiterChannelQuietly(ch, ex);
            return null;
        }
    }

    private static void closeWaiterChannelQuietly(FileChannel ch, Throwable primary) {
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException closeEx) {
                primary.addSuppressed(closeEx);
            }
        }
    }

    private static long parsePidOrNegative(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1L;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    private void releaseWaiterSlot(WaiterSlot slot) {
        if (slot == null) {
            return;
        }
        try (FileChannel _ = slot.channel(); FileLock lock = slot.lock()) {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (IOException | RuntimeException ex) {
            writeError("WAITER_CLEANUP_FAILED", ex.getMessage());
        }
    }

    private void recordLastWakeStatus(
        CompletionInbox inbox,
        String host,
        String sessionId,
        String requestId,
        CompletionWaker.WakeResult wakeResult
    ) {
        try {
            Path parent = inbox.inboxFile().getParent();
            Path workDir = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
            Path statusFile = CompletionInbox.validateSafePath(workDir.resolve("watchers").resolve("last-wake.json"));
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("recordedAt", Instant.now(clock).toString());
            record.put("host", host);
            record.put("sessionId", sessionId);
            record.put("requestId", requestId);
            record.put("state", wakeResult.state().wireValue());
            if (wakeResult.reasonCode() != null) {
                record.put("reasonCode", wakeResult.reasonCode());
            }
            safeFs.writeAtomicFsync(statusFile, writeJson(record) + "\n");
        } catch (RuntimeException ex) {
            writeError("WAKE_STATUS_WRITE_FAILED", ex.getMessage());
        }
    }

    private void writeStandardHostHookOutput(String host, String event, boolean stopBlocked, List<CompletionNotice> pending) {
        HookEvent hookEvent = HookEvent.fromWire(event).orElse(null);
        if (hookEvent == HookEvent.STOP) {
            if (stopBlocked) {
                return;
            }
            Map<String, Object> stopPayload = new LinkedHashMap<>();
            stopPayload.put("decision", "block");
            stopPayload.put("reason", formatHostNoticeMessage(pending));
            out.println(writeJson(stopPayload));
            return;
        }
        if (hookEvent == HookEvent.SESSION_START
            || hookEvent == HookEvent.USER_PROMPT_SUBMIT
            || hookEvent == HookEvent.POST_TOOL_USE) {
            Map<String, Object> specific = new LinkedHashMap<>();
            specific.put("hookEventName", hookEvent.wire());
            specific.put("additionalContext", formatHostNoticeMessage(pending));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("hookSpecificOutput", specific);
            out.println(writeJson(payload));
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("host", host);
        if (event != null) {
            payload.put("event", event);
        }
        payload.put("notices", summarizeNotices(pending));
        out.println(writeJson(payload));
    }

    private void writeAntigravityHookOutput(String event, boolean stopBlocked, List<CompletionNotice> pending) {
        HookEvent hookEvent = HookEvent.fromWire(event).orElse(null);
        if (hookEvent == HookEvent.POST_TOOL_USE || hookEvent == HookEvent.POST_INVOCATION || pending.isEmpty()) {
            out.println("{}");
            return;
        }
        if (hookEvent == HookEvent.STOP) {
            if (stopBlocked) {
                out.println("{}");
                return;
            }
            Map<String, Object> stopPayload = new LinkedHashMap<>();
            stopPayload.put("decision", "continue");
            stopPayload.put("reason", formatHostNoticeMessage(pending));
            out.println(writeJson(stopPayload));
            return;
        }
        Map<String, Object> sysMsgBody = new LinkedHashMap<>();
        sysMsgBody.put("systemMessage", formatHostNoticeMessage(pending));
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("systemMessage", sysMsgBody);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("injectSteps", List.of(step));
        out.println(writeJson(payload));
    }

    private void maybeSpawnBackgroundWatcher(
        ParsedArgs parsed,
        String host,
        String sessionId,
        CompletionInbox inbox,
        HookContext context,
        WatchRouteConfig preloadedRouteConfig
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            PendingOperation op = context.pendingOperation;
            boolean hasId = op.id() != null && !op.id().isBlank();
            boolean hasKey = op.operationKey() != null && !op.operationKey().isBlank();
            if (!hasId && !hasKey) {
                return;
            }
            if (tryRegisterWatchWithRunningDaemon(parsed, host, sessionId, inbox, context, preloadedRouteConfig, op)) {
                return;
            }
            ResolvedWatchEndpoint endpoint = resolveHookWatchEndpoint(parsed, context, preloadedRouteConfig);
            if (endpoint == null) {
                return;
            }
            Path jarPath = resolveClientJarPath();
            if (jarPath == null) {
                return;
            }
            URI origin = parseOrigin(endpoint.origin());
            Path javaExe = resolveBackgroundJavaExecutable();
            if (javaExe == null) {
                return;
            }
            List<String> args = new ArrayList<>();
            args.add("-jar");
            args.add(jarPath.toString());
            args.add("watch");
            if (hasId) {
                args.add(op.id());
            }
            args.add("--host");
            args.add(host);
            args.add("--session");
            args.add(sessionId);
            args.add("--origin");
            args.add(origin.toString());
            args.add("--inbox");
            args.add(inbox.inboxFile().toString());
            if (hasKey) {
                args.add("--operation-key");
                args.add(op.operationKey());
            }
            if (op.targetId() != null && !op.targetId().isBlank()) {
                args.add("--target");
                args.add(op.targetId());
            }
            if (endpoint.tokenFile() != null && !endpoint.tokenFile().isBlank()) {
                Path safeTokenFile = CompletionInbox.validateSafePath(endpoint.tokenFile());
                args.add("--token-file");
                args.add(safeTokenFile.toString());
            } else if (endpoint.tokenEnv() != null && !endpoint.tokenEnv().isBlank()) {
                args.add("--token-env");
                args.add(endpoint.tokenEnv());
            }
            if (endpoint.cloudflared() != null && !endpoint.cloudflared().isBlank()) {
                String cfRaw = endpoint.cloudflared();
                safeFs.validatePathSyntax(cfRaw);
                Path safeCloudflared = CloudflareAccessHeaderProvider.validateCloudflaredBinary(Path.of(cfRaw));
                args.add("--cloudflared");
                args.add(safeCloudflared.toString());
            }
            if (parsed.wakeExecutable != null && !parsed.wakeExecutable.isBlank()) {
                Path safeWakeExe = CompletionInbox.validateSafePath(parsed.wakeExecutable);
                args.add("--wake-executable");
                args.add(safeWakeExe.toString());
            }
            Path inboxParent = inbox.inboxFile().getParent();
            Path workDir = inboxParent != null ? inboxParent : Path.of(".").toAbsolutePath().normalize();
            String dedupeKey = hasId ? op.id() : "key:" + op.operationKey();
            String pidHash = digester.digestUtf8(host + "|" + sessionId + "|" + dedupeKey).hex().substring(0, 24);
            Path pidFile = CompletionInbox.validateSafePath(workDir.resolve("watchers").resolve("watch-" + pidHash + ".pid"));
            Path aliveLock = HookLauncher.aliveLockPath(pidFile);
            args.add("--watcher-lock");
            args.add(aliveLock.toString());
            AutostartConfig config = new AutostartConfig("opermand-watch-" + pidHash, javaExe, List.copyOf(args), workDir, workDir);
            Set<String> preservedEnv = buildPreservedDaemonEnvKeys(endpoint.tokenEnv() != null ? List.of(endpoint.tokenEnv()) : List.of());
            new HookLauncher(commandRunner).ensureResident(config, pidFile, preservedEnv);
        } catch (RuntimeException ex) {
            writeError("WATCH_LAUNCH_FAILED", ex.getMessage());
        }
    }

    private ResolvedWatchEndpoint resolveHookWatchEndpoint(
        ParsedArgs parsed,
        HookContext context,
        WatchRouteConfig routeConfig
    ) {
        if (routeConfig != null && !routeConfig.routes().isEmpty()) {
            WatchRouteConfig.Route matched = routeConfig.matchTool(context.toolName, context.mcpServerName, context.mcpToolName).orElse(null);
            if (matched != null) {
                return resolveEndpointFromRoute(matched, parsed);
            }
            if (parsed.origin == null || parsed.origin.isBlank()) {
                return null;
            }
        }
        String rawOrigin = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        if (rawOrigin == null) {
            return null;
        }
        String token = resolveOptionalToken(parsed);
        if (token == null || token.isBlank()) {
            return null;
        }
        String cfPath = resolveCloudflaredPathRaw(parsed, routeConfig != null ? routeConfig.defaultCloudflared() : null);
        return buildFallbackWatchEndpoint(rawOrigin, parsed, cfPath);
    }

    private ResolvedWatchEndpoint resolveEndpointFromRoute(WatchRouteConfig.Route route, ParsedArgs parsed) {
        String cfPath = resolveCloudflaredPathRaw(parsed, route.cloudflared());
        boolean hasTokenFile = route.tokenFile() != null && !route.tokenFile().isBlank();
        boolean hasTokenEnv = route.tokenEnv() != null && !route.tokenEnv().isBlank();
        boolean hasExplicitTokenSource = hasTokenFile || hasTokenEnv;
        if (hasTokenFile) {
            Path safe = CompletionInbox.validateSafePath(route.tokenFile());
            if (Files.isRegularFile(safe, LinkOption.NOFOLLOW_LINKS) && readOptionalTokenFile(safe) != null) {
                return new ResolvedWatchEndpoint(route.origin(), safe.toString(), null, cfPath, true);
            }
        }
        if (hasTokenEnv) {
            String envName = validateTokenEnvName(route.tokenEnv(), "tokenEnv");
            String fromEnv = environment.getProperty(envName);
            if (fromEnv != null && !fromEnv.isBlank()) {
                return new ResolvedWatchEndpoint(route.origin(), null, envName, cfPath, true);
            }
        }
        if (hasExplicitTokenSource) {
            // Never fall back to global tokens when a route pins its own tokenFile/tokenEnv
            // to prevent cross-origin credential leakage.
            return null;
        }
        String fallback = resolveOptionalToken(parsed);
        if (fallback != null && !fallback.isBlank()) {
            return buildFallbackWatchEndpoint(route.origin(), parsed, cfPath);
        }
        return null;
    }

    private static ResolvedWatchEndpoint buildFallbackWatchEndpoint(String origin, ParsedArgs parsed, String cfPath) {
        if (parsed.tokenFile != null && !parsed.tokenFile.isBlank()) {
            return new ResolvedWatchEndpoint(origin, parsed.tokenFile, null, cfPath, false);
        }
        String normalizedTokenEnv = (parsed.tokenEnv != null && !parsed.tokenEnv.isBlank())
            ? validateTokenEnvName(parsed.tokenEnv, "--token-env")
            : null;
        return new ResolvedWatchEndpoint(origin, null, normalizedTokenEnv, cfPath, false);
    }

    private String resolveCloudflaredPathRaw(ParsedArgs parsed, String routeCloudflared) {
        return firstNonBlank(
            parsed.cloudflared,
            firstNonBlank(
                routeCloudflared,
                firstNonBlank(
                    environment.getProperty("OPERMAND_CLOUDFLARED"),
                    environment.getProperty("PORTAL_CLOUDFLARED")
                )
            )
        );
    }

    private CloudflareAccessHeaderProvider buildAccessHeaderProvider(ParsedArgs parsed, String routeCloudflared) {
        String cfRaw = resolveCloudflaredPathRaw(parsed, routeCloudflared);
        Path cfPath = null;
        if (cfRaw != null) {
            safeFs.validatePathSyntax(cfRaw);
            cfPath = CloudflareAccessHeaderProvider.validateCloudflaredBinary(Path.of(cfRaw));
        }
        String svcId = environment.getProperty("CF_ACCESS_CLIENT_ID");
        String svcSecret = environment.getProperty("CF_ACCESS_CLIENT_SECRET");
        return new CloudflareAccessHeaderProvider(cfPath, svcId, svcSecret, commandRunner, clock);
    }

    private HttpClient lazyHttpClient() {
        HttpClient existing = defaultHttpClient;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (defaultHttpClient == null) {
                defaultHttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            }
            return defaultHttpClient;
        }
    }

    private OperationObserver lazyOperationObserver() {
        OperationObserver existing = defaultOperationObserver;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (defaultOperationObserver == null) {
                defaultOperationObserver = new HttpOperationObserver(lazyHttpClient(), jsonMapper);
            }
            return defaultOperationObserver;
        }
    }

    private UploadTransport lazyUploadTransport() {
        UploadTransport existing = defaultUploadTransport;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (defaultUploadTransport == null) {
                defaultUploadTransport = new HttpUploadTransport(lazyHttpClient(), jsonMapper);
            }
            return defaultUploadTransport;
        }
    }

    private OperationObserver resolveOperationObserver(ParsedArgs parsed, String routeCloudflared) {
        if (customOperationObserver) {
            return operationObserver;
        }
        CloudflareAccessHeaderProvider provider = buildAccessHeaderProvider(parsed, routeCloudflared);
        if (!provider.isConfigured()) {
            return lazyOperationObserver();
        }
        return new HttpOperationObserver(lazyHttpClient(), jsonMapper, provider);
    }

    private UploadTransport resolveUploadTransport(ParsedArgs parsed) {
        if (customUploadTransport) {
            return uploadTransport;
        }
        CloudflareAccessHeaderProvider provider = buildAccessHeaderProvider(parsed, null);
        if (!provider.isConfigured()) {
            return lazyUploadTransport();
        }
        return new HttpUploadTransport(lazyHttpClient(), jsonMapper, provider);
    }

    private WatchRouteConfig loadOptionalWatchConfigSafely(ParsedArgs parsed) {
        try {
            return loadOptionalWatchConfig(parsed);
        } catch (RuntimeException ex) {
            writeError("WATCH_CONFIG_INVALID", ex.getMessage());
            return null;
        }
    }

    private WatchRouteConfig loadOptionalWatchConfig(ParsedArgs parsed) {
        String rawPath = firstNonBlank(parsed.watchConfig, environment.getProperty("OPERMAND_WATCH_CONFIG"));
        if (rawPath == null) {
            return null;
        }
        return WatchRouteConfig.load(safeFs.validateSafePath(rawPath), jsonMapper);
    }

    private static String readOptionalTokenFile(Path tokenPath) {
        if (tokenPath == null) {
            return null;
        }
        try {
            String content = BearerTokens.stripTrailingLineEndings(
                SHARED_SAFE_FS.readBoundedUtf8File(tokenPath, SafeFilesystem.MAX_TOKEN_FILE_BYTES)
            );
            if (content.isBlank()) {
                return null;
            }
            return BearerTokens.requireValidToken(content);
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            LOG.debug("Optional token file '{}' unavailable", tokenPath, ex);
            return null;
        }
    }

    Path resolveClientJarPath() {
        String configured = environment.getProperty("OPERMAND_CLIENT_JAR");
        if (configured != null && !configured.isBlank()) {
            return CompletionInbox.validateSafePath(configured);
        }
        Path fromHome = resolveJarFromApplicationHome();
        if (fromHome != null) {
            return fromHome;
        }
        String[] processArgs = ProcessHandle.current().info().arguments().orElse(null);
        if (processArgs != null) {
            for (int i = 0; i + 1 < processArgs.length; i++) {
                if ("-jar".equals(processArgs[i]) && processArgs[i + 1] != null && !processArgs[i + 1].isBlank()) {
                    Path resolved = validateRegularJarCandidate(processArgs[i + 1]);
                    if (resolved != null) {
                        return resolved;
                    }
                }
            }
        }
        String classpath = environment.getProperty("java.class.path");
        if (classpath != null && !classpath.isBlank() && classpath.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return validateRegularJarCandidate(classpath);
        }
        return null;
    }

    static Path validateRegularJarCandidate(String rawCandidate) {
        if (rawCandidate == null || rawCandidate.isBlank()) {
            return null;
        }
        try {
            Path normalized = SHARED_SAFE_FS.validateSafePath(rawCandidate);
            if (Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                return normalized;
            }
            return null;
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            LOG.debug("Ignoring unsafe client JAR candidate", ex);
            return null;
        }
    }

    static Path validateRegularJarCandidate(Path candidate) {
        try {
            Path normalized = SHARED_SAFE_FS.validateSafePath(candidate);
            if (Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                return normalized;
            }
            return null;
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            LOG.debug("Ignoring unsafe client JAR candidate: {}", candidate, ex);
            return null;
        }
    }

    private static Path resolveJarFromApplicationHome() {
        try {
            java.io.File source = new org.springframework.boot.system.ApplicationHome(ClientMain.class).getSource();
            if (source != null && source.isFile() && source.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                return CompletionInbox.validateSafePath(source.toPath().toAbsolutePath().normalize());
            }
            return null;
        } catch (IllegalArgumentException | IllegalStateException | UncheckedIOException
                 | SecurityException | FileSystemNotFoundException ex) {
            LOG.debug("Unable to resolve client JAR from ApplicationHome", ex);
            return null;
        }
    }

    private Path resolveJavaExecutable() {
        return resolveJavaExecutable(ProcessHandle.current().info().command().orElse(null));
    }

    Path resolveJavaExecutable(String currentCommand) {
        Path fromCurrent = validateSafeExecutableFile(currentCommand);
        if (fromCurrent != null) {
            return fromCurrent;
        }
        String javaHome = environment.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return null;
        }
        try {
            SHARED_SAFE_FS.validatePathSyntax(javaHome);
        } catch (IllegalArgumentException ex) {
            LOG.debug("Ignoring unsafe java.home path", ex);
            return null;
        }
        Path javaExe = validateSafeExecutableFile(Path.of(javaHome, "bin", "java.exe").toString());
        return javaExe != null ? javaExe : validateSafeExecutableFile(Path.of(javaHome, "bin", "java").toString());
    }

    private Path resolveBackgroundJavaExecutable() {
        return selectBackgroundJavaBinary(resolveJavaExecutable());
    }

    static Path selectBackgroundJavaBinary(Path base) {
        if (base == null) {
            return null;
        }
        if (base.getParent() == null) {
            return CompletionInbox.isUnsafeUncOrDriveRelative(base.toString()) ? null : base;
        }
        Path safeBase = validateSafeExecutableFile(base.toString());
        if (safeBase == null) {
            return null;
        }
        Path fileName = safeBase.getFileName();
        Path parent = safeBase.getParent();
        if ("java.exe".equalsIgnoreCase(fileName.toString())) {
            Path safeJavaw = validateSafeExecutableFile(parent.resolve("javaw.exe").toString());
            if (safeJavaw != null) {
                return safeJavaw;
            }
        }
        return safeBase;
    }

    private static Path validateSafeExecutableFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        try {
            return SHARED_SAFE_FS.validateExecutableFile(rawPath);
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            LOG.debug("Rejected candidate executable path '{}'", rawPath, ex);
            return null;
        }
    }

    private void maybeEnsureBackgroundDaemon(ParsedArgs parsed, String watchConfigRaw, CompletionInbox inbox, WatchRouteConfig routeConfig) {
        try {
            Path safeWatchConfig = CompletionInbox.validateSafePath(watchConfigRaw);
            Path stateDir = resolveStateDir(parsed, inbox.inboxFile());
            DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs, HOOK_IPC_TIMEOUT_MS);
            Optional<JsonNode> status = ipcClient.send(DaemonIpcCommand.STATUS, Map.of());
            if (status.isPresent() && status.orElseThrow().path("ok").asBoolean(false)) {
                return;
            }
            Path jarPath = resolveClientJarPath();
            Path javaExe = resolveBackgroundJavaExecutable();
            if (jarPath == null || javaExe == null) {
                return;
            }
            List<String> cmd = new ArrayList<>();
            cmd.add(javaExe.toString());
            cmd.add("-XX:+UseSerialGC");
            cmd.add("-XX:TieredStopAtLevel=1");
            cmd.add("-XX:-UsePerfData");
            cmd.add("-Xlog:disable");
            cmd.add("-Xmx96m");
            cmd.add("-jar");
            cmd.add(jarPath.toString());
            cmd.add("--state-dir");
            cmd.add(stateDir.toString());
            cmd.add("--inbox");
            cmd.add(inbox.inboxFile().toString());
            cmd.add("--watch-config");
            cmd.add(safeWatchConfig.toString());
            String cfRaw = resolveCloudflaredPathRaw(parsed, null);
            if (cfRaw != null && !cfRaw.isBlank()) {
                safeFs.validatePathSyntax(cfRaw);
                Path safeCf = CloudflareAccessHeaderProvider.validateCloudflaredBinary(Path.of(cfRaw));
                cmd.add("--cloudflared");
                cmd.add(safeCf.toString());
            }
            cmd.add("daemon");
            safeFs.ensureOwnerDirectory(stateDir);
            List<String> routeTokenEnvs = new ArrayList<>();
            for (WatchRouteConfig.Route route : routeConfig.routes()) {
                if (route.tokenEnv() != null && !route.tokenEnv().isBlank()) {
                    routeTokenEnvs.add(route.tokenEnv());
                }
            }
            // Rely on IPC probe + ResidentDaemon OS FileLock (daemon.lock) rather than a PID file,
            // eliminating OS PID-reuse lockout while still absorbing concurrent startup races safely.
            commandRunner.spawnDetached(List.copyOf(cmd), stateDir, buildPreservedDaemonEnvKeys(routeTokenEnvs));
        } catch (RuntimeException ex) {
            writeError("DAEMON_AUTOSTART_FAILED", ex.getMessage());
        }
    }

    static Set<String> buildPreservedDaemonEnvKeys(List<String> extraTokenEnvs) {
        if (extraTokenEnvs == null || extraTokenEnvs.isEmpty()) {
            return CLIENT_DAEMON_PRESERVED_ENV_KEYS;
        }
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(CLIENT_DAEMON_PRESERVED_ENV_KEYS);
        for (String rawKey : extraTokenEnvs) {
            if (rawKey == null || rawKey.isBlank()) {
                continue;
            }
            if (ClientEnvPolicy.defaultPolicy().isAllowedTokenEnvKey(rawKey)) {
                merged.add(rawKey);
            }
        }
        return Set.copyOf(merged);
    }

    private static String validateTokenEnvName(String rawName, String sourceLabel) {
        if (!ClientEnvPolicy.defaultPolicy().isAllowedTokenEnvKey(rawName)) {
            throw new IllegalArgumentException("Invalid " + sourceLabel + " variable name");
        }
        return rawName;
    }

    static boolean isForbiddenTokenEnvKey(String envName) {
        return ClientEnvPolicy.defaultPolicy().isForbiddenTokenEnvKey(envName);
    }

    private int runDoctor(ParsedArgs parsed) {
        Path inboxPath = resolveInboxPath(parsed.inbox);
        CompletionInbox.validateSafePath(inboxPath);
        String rawOrigin = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        String normalizedOrigin = null;
        if (rawOrigin != null) {
            normalizedOrigin = parseOrigin(rawOrigin).toString();
        }
        boolean tokenConfigured = resolveOptionalToken(parsed) != null;
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("inbox", inboxPath.toString());
        if (parsed.host != null) {
            report.put("host", validateHost(parsed.host).wireValue());
        }
        if (normalizedOrigin != null) {
            report.put("origin", normalizedOrigin);
        }
        report.put("tokenConfigured", tokenConfigured);
        String watchConfigRaw = firstNonBlank(parsed.watchConfig, environment.getProperty("OPERMAND_WATCH_CONFIG"));
        if (watchConfigRaw != null) {
            Path safeWatchConfig = CompletionInbox.validateSafePath(watchConfigRaw);
            WatchRouteConfig config = WatchRouteConfig.load(safeWatchConfig, jsonMapper);
            List<Map<String, Object>> routeSummaries = new ArrayList<>();
            for (WatchRouteConfig.Route route : config.routes()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", route.name());
                item.put("origin", parseOrigin(route.origin()).toString());
                item.put("tokenConfigured", resolveEndpointFromRoute(route, parsed) != null);
                String cfRaw = resolveCloudflaredPathRaw(parsed, route.cloudflared());
                item.put("cloudflaredConfigured", cfRaw != null);
                routeSummaries.add(item);
            }
            report.put("watchConfig", safeWatchConfig.toString());
            report.put("routes", routeSummaries);
        }
        String globalCf = resolveCloudflaredPathRaw(parsed, null);
        if (globalCf != null) {
            report.put("cloudflaredConfigured", true);
        }
        Path stateDir = resolveStateDir(parsed, inboxPath);
        Optional<JsonNode> daemonStatus = new DaemonIpcClient(stateDir, jsonMapper, safeFs).send(DaemonIpcCommand.STATUS, Map.of());
        if (daemonStatus.isPresent() && daemonStatus.orElseThrow().path("ok").asBoolean(false)) {
            JsonNode ds = daemonStatus.orElseThrow();
            report.put("daemonRunning", true);
            report.put("daemonTransport", ds.path("transport").asString(""));
            report.put("activeWatches", ds.path("activeWatches").asInt(0));
            report.put("sidecarRelayConnected", ds.path("sidecarRelayConnected").asBoolean(false));
        } else {
            report.put("daemonRunning", false);
            report.put("sidecarRelayConnected", false);
        }
        out.println(writeJson(report));
        return 0;
    }

    private int runDaemon(ParsedArgs parsed) {
        Path inboxPath = resolveInboxPath(parsed.inbox);
        Path stateDir = resolveStateDir(parsed, inboxPath);
        if (parsed.stop) {
            DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs);
            Optional<JsonNode> stopped = ipcClient.send(DaemonIpcCommand.SHUTDOWN, Map.of());
            boolean wasRunning = stopped.isPresent() && stopped.orElseThrow().path("ok").asBoolean(false);
            if (!wasRunning) {
                out.println(writeJson(Map.of("ok", true, "stopped", false, "stateDir", stateDir.toString())));
                return 0;
            }
            long daemonPid = stopped.orElseThrow().path("pid").asLong(-1L);
            boolean confirmedStopped = awaitDaemonStopped(stateDir, ipcClient, daemonPid);
            if (!confirmedStopped) {
                Map<String, Object> timeoutBody = new LinkedHashMap<>();
                timeoutBody.put("ok", false);
                timeoutBody.put("stopped", false);
                timeoutBody.put("timedOut", true);
                timeoutBody.put("stateDir", stateDir.toString());
                out.println(writeJson(timeoutBody));
                return 1;
            }
            out.println(writeJson(Map.of("ok", true, "stopped", true, "stateDir", stateDir.toString())));
            return 0;
        }
        String watchConfigRaw = firstNonBlank(parsed.watchConfig, environment.getProperty("OPERMAND_WATCH_CONFIG"));
        WatchRouteConfig routeConfig = watchConfigRaw != null
            ? WatchRouteConfig.load(safeFs.validateSafePath(watchConfigRaw), jsonMapper)
            : new WatchRouteConfig(List.of(), null);
        OperationObserver defaultObserver = resolveOperationObserver(parsed, routeConfig.defaultCloudflared());
        Function<WatchRouteConfig.Route, OperationObserver> routeObserverResolver =
            createRouteObserverResolver(parsed, routeConfig, defaultObserver);
        CompletionWaker waker = new CompletionWaker(environment, jsonMapper, commandRunner);
        CompletionInbox inbox = new CompletionInbox(inboxPath, jsonMapper, clock);
        try (SimpleAsyncTaskExecutor exec = daemonExecutorFactory.get()) {
            Optional<ResidentDaemon> started = ResidentDaemon.tryStart(
                stateDir, routeConfig, defaultObserver, routeObserverResolver, waker, inbox, environment, clock, safeFs, exec, jsonMapper
            );
            if (started.isEmpty()) {
                out.println(writeJson(Map.of("ok", true, "alreadyRunning", true, "stateDir", stateDir.toString())));
                return 0;
            }
            try (ResidentDaemon daemon = started.orElseThrow()) {
                out.println(writeJson(Map.of(
                    "ok", true,
                    "started", true,
                    "stateDir", stateDir.toString(),
                    "transport", daemon.transport()
                )));
                runWithShutdownHook(daemon::awaitShutdown, daemon::close);
                return 0;
            } catch (IOException ex) {
                writeError("DAEMON_IO_ERROR", ex.getMessage());
                return 1;
            }
        }
    }

    private Function<WatchRouteConfig.Route, OperationObserver> createRouteObserverResolver(
        ParsedArgs parsed,
        WatchRouteConfig routeConfig,
        OperationObserver defaultObserver
    ) {
        Map<String, OperationObserver> perRouteObservers = new ConcurrentHashMap<>();
        return route -> {
            if (customOperationObserver) {
                return operationObserver;
            }
            String effectiveCf = firstNonBlank(route.cloudflared(), routeConfig.defaultCloudflared());
            if (Objects.equals(effectiveCf, routeConfig.defaultCloudflared())) {
                return defaultObserver;
            }
            return perRouteObservers.computeIfAbsent(route.name(), ignored -> resolveOperationObserver(parsed, effectiveCf));
        };
    }

    private int runRelay(ParsedArgs parsed) {
        HostKind host = parsed.host != null ? validateHost(parsed.host) : HostKind.ANTIGRAVITY;
        if (host != HostKind.ANTIGRAVITY) {
            throw new IllegalArgumentException("relay currently supports --host " + HostKind.ANTIGRAVITY.wireValue() + " only");
        }
        Path inboxPath = resolveInboxPath(parsed.inbox);
        Path stateDir = resolveStateDir(parsed, inboxPath);
        DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs);
        CompletionWaker waker = new CompletionWaker(environment, jsonMapper, commandRunner);
        AntigravitySidecarRelay relay = new AntigravitySidecarRelay(ipcClient, waker, parsed.wakeExecutable);
        long pollMs = parsed.pollWaitMs != null ? parsed.pollWaitMs : 15_000L;
        runWithShutdownHook(stopLatch -> relay.runUntilStopped(stopLatch, pollMs), null);
        return 0;
    }

    @FunctionalInterface
    private interface StoppableClose {
        void close() throws IOException;
    }

    private void runWithShutdownHook(java.util.function.Consumer<CountDownLatch> runner, StoppableClose onStop) {
        CountDownLatch stopLatch = new CountDownLatch(1);
        CountDownLatch finishedLatch = new CountDownLatch(1);
        Thread hook = new CustomizableThreadFactory("opermand-client-shutdown-").newThread(() -> {
            stopLatch.countDown();
            if (onStop != null) {
                try {
                    onStop.close();
                } catch (IOException ex) {
                    writeError("SHUTDOWN_CLOSE_ERROR", ex.getMessage());
                }
            }
            try {
                if (!finishedLatch.await(DAEMON_STOP_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        boolean hookRegistered = false;
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            hookRegistered = true;
        } catch (IllegalStateException shutdownInProgress) {
            stopLatch.countDown();
            LOG.debug("JVM shutdown already in progress while registering shutdown hook", shutdownInProgress);
        }
        try {
            runner.accept(stopLatch);
        } finally {
            finishedLatch.countDown();
            if (hookRegistered) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shutdownInProgress) {
                    LOG.debug("JVM shutdown already in progress while removing shutdown hook", shutdownInProgress);
                }
            }
        }
    }

    private boolean awaitDaemonStopped(Path stateDir, DaemonIpcClient ipcClient, long daemonPid) {
        long startNanos = nanoClock.getAsLong();
        long selfPid = ProcessHandle.current().pid();
        while (true) {
            boolean ipcDown = ipcClient.send(DaemonIpcCommand.STATUS, Map.of()).isEmpty();
            boolean processGone = daemonPid <= 0L
                || daemonPid == selfPid
                || !ProcessHandle.of(daemonPid).map(ProcessHandle::isAlive).orElse(false);
            if (ipcDown && processGone && isDaemonLockReleased(stateDir)) {
                return true;
            }
            if (elapsedMillis(startNanos) >= DAEMON_STOP_WAIT_TIMEOUT_MS) {
                return false;
            }
            try {
                watcherSleeper.sleep(DAEMON_STOP_POLL_INTERVAL_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    static boolean isDaemonLockReleased(Path stateDir) {
        SafeFilesystem fs = SHARED_SAFE_FS;
        try {
            Path normalizedDir = stateDir.toAbsolutePath().normalize();
            fs.rejectSymlinkChain(normalizedDir);
            fs.rejectReparsePoint(normalizedDir, true);
            Path lockFile = normalizedDir.resolve("daemon.lock");
            fs.rejectReparsePoint(lockFile, false);
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                FileLock lock = ch.tryLock();
                if (lock == null) {
                    return false;
                }
                lock.release();
                return true;
            } catch (NoSuchFileException missing) {
                return true;
            } catch (OverlappingFileLockException | IOException ex) {
                return false;
            }
        } catch (IllegalArgumentException | UncheckedIOException ex) {
            return false;
        }
    }

    private boolean tryRegisterWatchWithRunningDaemon(
        ParsedArgs parsed,
        String host,
        String sessionId,
        CompletionInbox inbox,
        HookContext context,
        WatchRouteConfig routeConfig,
        PendingOperation op
    ) {
        Path stateDir = resolveStateDir(parsed, inbox.inboxFile());
        DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs, HOOK_REGISTER_IPC_TIMEOUT_MS);
        String routeName = parsed.routeName;
        if ((routeName == null || routeName.isBlank()) && routeConfig != null && !routeConfig.routes().isEmpty()) {
            WatchRouteConfig.Route matched = routeConfig.matchTool(context.toolName, context.mcpServerName, context.mcpToolName).orElse(null);
            if (matched == null) {
                return false;
            }
            routeName = matched.name();
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("host", host);
        payload.put("sessionId", sessionId);
        payload.put("routeName", routeName != null && !routeName.isBlank() ? routeName : "default");
        if (op.id() != null && !op.id().isBlank()) {
            payload.put("requestId", op.id());
        }
        if (op.operationKey() != null && !op.operationKey().isBlank()) {
            payload.put("operationKey", op.operationKey());
        }
        if (op.targetId() != null && !op.targetId().isBlank()) {
            payload.put("target", op.targetId());
        }
        Optional<JsonNode> reply = ipcClient.send(DaemonIpcCommand.REGISTER_WATCH, payload);
        return reply.isPresent() && reply.orElseThrow().path("ok").asBoolean(false);
    }

    private long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nanoClock.getAsLong() - startNanos));
    }

    private Optional<List<CompletionNotice>> tryDaemonWaitNext(
        ParsedArgs parsed,
        CompletionInbox inbox,
        String host,
        String sessionId,
        long waitMs,
        long startNanos
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path stateDir = resolveStateDir(parsed, inbox.inboxFile());
        DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs);
        long afterSeq = readWaitCursor(inbox, host, sessionId);
        boolean recoveredReset = false;
        while (true) {
            long remainingMs = Math.max(0L, waitMs - elapsedMillis(startNanos));
            long sliceMs = Math.min(daemonWaitSliceMs, remainingMs);
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("host", host);
            req.put("sessionId", sessionId);
            req.put("afterSeq", afterSeq);
            req.put("timeoutMs", sliceMs);
            Optional<JsonNode> reply = ipcClient.send(DaemonIpcCommand.WAIT_NEXT, req);
            if (reply.isEmpty() || !reply.orElseThrow().path("ok").asBoolean(false)) {
                return Optional.empty();
            }
            JsonNode replyNode = reply.orElseThrow();
            JsonNode pendingNode = replyNode.path("pending");
            List<CompletionNotice> notices = parseDaemonNotices(pendingNode);
            long currentSeq = replyNode.path("currentSeq").asLong(-1L);
            if (notices.isEmpty() && !recoveredReset && currentSeq >= 0L && currentSeq < afterSeq) {
                // Daemon state sequence was reset below the client's saved cursor; rewind cursor to 0 and re-query immediately.
                afterSeq = 0L;
                recoveredReset = true;
                writeWaitCursor(inbox, host, sessionId, 0L, safeFs);
                continue;
            }
            long maxSeq = extractMaxSeq(pendingNode, afterSeq);
            if (maxSeq > afterSeq) {
                afterSeq = maxSeq;
                writeWaitCursor(inbox, host, sessionId, afterSeq, safeFs);
            }
            if (!notices.isEmpty() || waitMs == 0L || elapsedMillis(startNanos) >= waitMs) {
                return Optional.of(notices);
            }
        }
    }

    private Optional<List<CompletionNotice>> tryDaemonListPending(
        ParsedArgs parsed,
        CompletionInbox inbox,
        String host,
        String sessionId
    ) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        Path stateDir = resolveStateDir(parsed, inbox.inboxFile());
        DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs, HOOK_IPC_TIMEOUT_MS);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("host", host);
        req.put("sessionId", sessionId);
        req.put("afterSeq", 0L);
        Optional<JsonNode> reply = ipcClient.send(DaemonIpcCommand.LIST_PENDING, req);
        if (reply.isEmpty() || !reply.orElseThrow().path("ok").asBoolean(false)) {
            return Optional.empty();
        }
        return Optional.of(parseDaemonNotices(reply.orElseThrow().path("pending")));
    }

    private List<CompletionNotice> parseDaemonNotices(JsonNode arrayNode) {
        List<CompletionNotice> result = new ArrayList<>();
        if (arrayNode == null || !arrayNode.isArray()) {
            return result;
        }
        for (JsonNode item : arrayNode) {
            if (!item.isObject()) {
                continue;
            }
            result.add(new CompletionNotice(
                item.path("receipt").asString(""),
                item.path("claim").asString(""),
                item.path("host").asString(""),
                item.path("sessionId").asString(""),
                item.path("requestId").asString(""),
                textField(item, "operationKey"),
                textField(item, "target"),
                item.path("outcome").asString(OperationState.COMPLETED.name()),
                item.path("exitCode").asInt(0),
                item.path("terminal").asBoolean(true),
                item.path("createdAt").asString(""),
                textField(item, "ackedAt")
            ));
        }
        return result;
    }

    private static long extractMaxSeq(JsonNode arrayNode, long floor) {
        long max = floor;
        if (arrayNode != null && arrayNode.isArray()) {
            for (JsonNode item : arrayNode) {
                long seq = item.path("seq").asLong(0L);
                if (seq > max) {
                    max = seq;
                }
            }
        }
        return max;
    }

    private long readWaitCursor(CompletionInbox inbox, String host, String sessionId) {
        try {
            Path cursorFile = waitCursorFile(inbox, host, sessionId);
            if (!Files.isRegularFile(cursorFile, LinkOption.NOFOLLOW_LINKS)) {
                return 0L;
            }
            long parsedVal = parsePidOrNegative(BearerTokens.stripTrailingLineEndings(
                SHARED_SAFE_FS.readBoundedUtf8File(cursorFile, MAX_CURSOR_FILE_BYTES)
            ));
            return Math.max(0L, parsedVal);
        } catch (UncheckedIOException | IllegalArgumentException ex) {
            LOG.debug("Unable to read wait cursor for host '{}' session '{}'", host, sessionId, ex);
            return 0L;
        }
    }

    private void writeWaitCursor(CompletionInbox inbox, String host, String sessionId, long seq, SafeFilesystem fs) {
        try {
            Path cursorFile = waitCursorFile(inbox, host, sessionId);
            fs.writeAtomicFsync(cursorFile, Long.toString(seq));
        } catch (UncheckedIOException | IllegalArgumentException ex) {
            LOG.debug("Unable to persist wait cursor for host '{}' session '{}'", host, sessionId, ex);
            writeError("WAIT_CURSOR_WRITE_FAILED", ex.getMessage());
        }
    }

    private Path waitCursorFile(CompletionInbox inbox, String host, String sessionId) {
        Path parent = inbox.inboxFile().getParent();
        Path workDir = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
        String hash = digester.digestUtf8(host + "|" + sessionId).hex().substring(0, 24);
        return CompletionInbox.validateSafePath(workDir.resolve("waiters").resolve("cursor-" + hash + ".seq"));
    }

    private Path resolveStateDir(ParsedArgs parsed, Path inboxPath) {
        String raw = firstNonBlank(parsed.stateDir, environment.getProperty("OPERMAND_STATE_DIR"));
        if (raw != null) {
            return safeFs.validateSafePath(raw);
        }
        Path parent = inboxPath.getParent();
        Path fallback = parent != null ? parent : Path.of(".").toAbsolutePath().normalize();
        return safeFs.validateSafePath(fallback);
    }

    private int runUpload(ParsedArgs parsed) {
        URI origin = requireOrigin(parsed);
        String authHeader = requireBearerHeader(parsed);
        String fileRaw = requireOption(parsed.file, "--file");
        String keyRaw = requireOption(parsed.operationKey, "--operation-key");
        Path file = safeFs.validateSafePath(fileRaw);
        RequestKey operationKey = new RequestKey(keyRaw);

        ClientUploadService service = new ClientUploadService(resolveUploadTransport(parsed), digester);
        ClientUploadService.StagedUploadResult result = service.upload(origin, authHeader, operationKey, file);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uuid", result.uuid().text());
        out.println(writeJson(body));
        return 0;
    }

    private int runStatus(ParsedArgs parsed) {
        URI origin = requireOrigin(parsed);
        String authHeader = requireBearerHeader(parsed);
        String uuidRaw = firstNonBlank(parsed.uuid, parsed.positional.isEmpty() ? null : parsed.positional.getFirst());
        ArtifactUuid uuid = ArtifactUuid.parse(requireOption(uuidRaw, "--uuid"));

        UploadTransport.StagedStatus status = resolveUploadTransport(parsed).stat(origin, authHeader, uuid);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uuid", status.uuid().text());
        body.put("state", status.state());
        body.put("receivedBytes", status.receivedBytes());
        body.put("sha256", status.sha256() == null ? null : status.sha256().hex());
        out.println(writeJson(body));
        return 0;
    }

    private int runRecord(ParsedArgs parsed) {
        CompletionInbox inbox = openInbox(parsed.inbox);
        String host = validateHost(requireOption(parsed.host, "--host")).wireValue();
        String sessionId = requireOption(parsed.sessionId, "--session");
        String requestId = requireOption(parsed.requestId, "--request-id");
        String receipt = firstNonBlank(parsed.receipt, UUID.randomUUID().toString());
        String claim = firstNonBlank(parsed.claim, UUID.randomUUID().toString());
        String outcome = firstNonBlank(parsed.outcome, OperationState.COMPLETED.name());
        int exitCode = parsed.exitCode != null ? parsed.exitCode : 0;
        boolean terminal = parsed.terminal != null ? parsed.terminal : terminalStates.isTerminalWire(outcome);

        CompletionNotice notice = new CompletionNotice(
            receipt,
            claim,
            host,
            sessionId,
            requestId,
            parsed.operationKey,
            parsed.target,
            outcome,
            exitCode,
            terminal,
            Instant.now(clock).toString(),
            null
        );
        inbox.record(notice);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("recorded", true);
        result.put("receipt", notice.receipt());
        result.put("claim", notice.claim());
        out.println(writeJson(result));
        return 0;
    }

    private int runWatch(ParsedArgs parsed) {
        if (parsed.watcherLock != null && !parsed.watcherLock.isBlank()) {
            Path lockPath = CompletionInbox.validateSafePath(parsed.watcherLock);
            Optional<HookLauncher.WatcherLock> acquired = HookLauncher.tryAcquireWatcherAliveLock(lockPath);
            if (acquired.isEmpty()) {
                String host = validateHost(requireOption(parsed.host, "--host")).wireValue();
                String sessionId = requireOption(parsed.sessionId, "--session");
                out.println(writeJson(Map.of("mode", "server", "alreadyWatching", true, "host", host, "sessionId", sessionId)));
                return 0;
            }
            try (HookLauncher.WatcherLock _ = acquired.orElseThrow()) {
                return executeWatch(parsed);
            }
        }
        return executeWatch(parsed);
    }

    private int executeWatch(ParsedArgs parsed) {
        String requestId = firstNonBlank(parsed.requestId, parsed.positional.isEmpty() ? null : parsed.positional.getFirst());
        String operationKey = firstNonBlank(parsed.operationKey, null);
        if (requestId == null && operationKey == null) {
            throw new IllegalArgumentException("Missing required option: <requestId> or --operation-key");
        }
        HostKind hostKind = validateHost(requireOption(parsed.host, "--host"));
        String host = hostKind.wireValue();
        String sessionId = requireOption(parsed.sessionId, "--session");
        CompletionInbox inbox = openInbox(parsed.inbox);

        boolean syntheticLocalRecord = parsed.notifyHook || parsed.outcome != null;
        String rawOrigin = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        String token = null;
        String routeCloudflared = null;
        if (!syntheticLocalRecord && parsed.routeName != null && !parsed.routeName.isBlank()) {
            if (parsed.tokenEnv != null && !parsed.tokenEnv.isBlank()) {
                validateTokenEnvName(parsed.tokenEnv, "--token-env");
            }
            WatchRouteConfig cfg = loadOptionalWatchConfig(parsed);
            if (cfg == null) {
                throw new IllegalArgumentException("--route requires --watch-config or OPERMAND_WATCH_CONFIG");
            }
            WatchRouteConfig.Route route = cfg.findByName(parsed.routeName)
                .orElseThrow(() -> new IllegalArgumentException("Unknown watch route: " + parsed.routeName));
            rawOrigin = route.origin();
            routeCloudflared = route.cloudflared();
            ResolvedWatchEndpoint ep = resolveEndpointFromRoute(route, parsed);
            if (ep == null) {
                throw new IllegalArgumentException("Missing authentication token for watch route: " + route.name());
            }
            token = resolveTokenForEndpoint(ep, parsed);
            if (token == null || token.isBlank()) {
                throw new IllegalArgumentException("Missing authentication token for watch route: " + route.name());
            }
        } else if (!syntheticLocalRecord && rawOrigin != null) {
            token = resolveOptionalToken(parsed);
        }

        if (!syntheticLocalRecord && rawOrigin != null && token != null) {
            URI origin = parseOrigin(rawOrigin);
            long maxWaitMs = Math.clamp(parsed.waitTimeoutMs != null ? parsed.waitTimeoutMs : MAX_WAIT_TIMEOUT_MS, 0L, MAX_WAIT_TIMEOUT_MS);
            long pollWaitMs = Math.clamp(
                parsed.pollWaitMs != null ? parsed.pollWaitMs : OperationWatcher.DEFAULT_POLL_WAIT_MS,
                1L,
                HttpOperationObserver.MAX_SERVER_WAIT_MS
            );
            OperationWatcher watcher = new OperationWatcher(resolveOperationObserver(parsed, routeCloudflared), clock, watcherSleeper, nanoClock);
            OperationWatcher.WatchOutcome outcome = watcher.watchUntilTerminal(
                new OperationWatcher.WatchRequest(
                    origin,
                    BearerTokens.formatBearerHeader(token),
                    host,
                    sessionId,
                    requestId,
                    operationKey,
                    parsed.target,
                    parsed.receipt,
                    parsed.claim,
                    pollWaitMs,
                    maxWaitMs
                ),
                inbox
            );
            CompletionWaker.WakeResult wakeResult = null;
            if (outcome.reachedTerminal() && outcome.notice() != null) {
                CompletionWaker waker = new CompletionWaker(environment, jsonMapper, commandRunner);
                wakeResult = waker.wake(hostKind, sessionId, outcome.notice().receipt(), parsed.wakeExecutable);
                recordLastWakeStatus(inbox, host, sessionId, outcome.notice().requestId(), wakeResult);
            }
            List<CompletionNotice> pending = inbox.listPending(host, sessionId);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("mode", "server");
            result.put("requestId", outcome.notice() != null ? outcome.notice().requestId() : requestId);
            if (operationKey != null) {
                result.put("operationKey", operationKey);
            }
            result.put("host", host);
            result.put("sessionId", sessionId);
            result.put("reachedTerminal", outcome.reachedTerminal());
            result.put("stopReason", outcome.stopReason());
            if (outcome.lastState() != null) {
                result.put("lastState", outcome.lastState());
            }
            if (wakeResult != null) {
                Map<String, Object> wakeMap = new LinkedHashMap<>();
                wakeMap.put("state", wakeResult.state().wireValue());
                if (wakeResult.reasonCode() != null) {
                    wakeMap.put("reasonCode", wakeResult.reasonCode());
                }
                result.put("wake", wakeMap);
            }
            result.put("pendingCount", pending.size());
            result.put("notices", summarizeNotices(pending));
            out.println(writeJson(result));
            return (outcome.reachedTerminal()
                || WatchStopReason.fromWire(outcome.stopReason()).orElse(null) == WatchStopReason.TIMEOUT) ? 0 : 1;
        }

        requestId = requireOption(requestId, "<requestId>");
        String outcome = firstNonBlank(parsed.outcome, OperationState.COMPLETED.name());
        if (syntheticLocalRecord) {
            CompletionNotice notice = new CompletionNotice(
                firstNonBlank(parsed.receipt, UUID.randomUUID().toString()),
                firstNonBlank(parsed.claim, UUID.randomUUID().toString()),
                host,
                sessionId,
                requestId,
                parsed.operationKey,
                parsed.target,
                outcome,
                parsed.exitCode != null ? parsed.exitCode : 0,
                terminalStates.isTerminalWire(outcome),
                Instant.now(clock).toString(),
                null
            );
            inbox.record(notice);
        }

        List<CompletionNotice> pending = parsed.wait
            ? inbox.waitForPending(host, sessionId, Math.clamp(parsed.waitTimeoutMs != null ? parsed.waitTimeoutMs : 5_000L, 0L, MAX_WAIT_TIMEOUT_MS))
            : inbox.listPending(host, sessionId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requestId", requestId);
        result.put("host", host);
        result.put("sessionId", sessionId);
        result.put("pendingCount", pending.size());
        result.put("notices", summarizeNotices(pending));
        out.println(writeJson(result));
        return 0;
    }

    private void runAck(ParsedArgs parsed) {
        CompletionInbox inbox = openInbox(parsed.inbox);
        String host = validateHost(requireOption(parsed.host, "--host")).wireValue();
        String sessionId = requireOption(parsed.sessionId, "--session");
        String receipt = requireOption(parsed.receipt, "--receipt");
        String claim = requireOption(parsed.claim, "--claim");

        Path stateDir = resolveStateDir(parsed, inbox.inboxFile());
        DaemonIpcClient ipcClient = new DaemonIpcClient(stateDir, jsonMapper, safeFs);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("host", host);
        req.put("sessionId", sessionId);
        req.put("receipt", receipt);
        req.put("claim", claim);
        Optional<JsonNode> daemonAck = ipcClient.send(DaemonIpcCommand.ACK, req);
        if (daemonAck.isPresent()) {
            JsonNode ackNode = daemonAck.orElseThrow();
            if (!ackNode.path("ok").isBoolean() || !ackNode.path("ok").booleanValue()) {
                String errorMsg = ackNode.path("message").asString(ackNode.path("error").asString("Daemon rejected ACK request"));
                throw new IllegalStateException(errorMsg);
            }
            try {
                inbox.ack(host, sessionId, receipt, claim);
            } catch (IllegalArgumentException | IllegalStateException ex) {
                // Legacy mirror may not contain the entry when daemon-only state was used.
                LOG.debug("Legacy inbox mirror did not contain daemon-acked receipt {}", receipt, ex);
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("acked", true);
            body.put("receipt", ackNode.path("receipt").asString(receipt));
            body.put("ackedAt", ackNode.path("ackedAt").asString(""));
            out.println(writeJson(body));
            return;
        }

        CompletionNotice acked = inbox.ack(host, sessionId, receipt, claim);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acked", true);
        body.put("receipt", acked.receipt());
        body.put("ackedAt", acked.ackedAt());
        out.println(writeJson(body));
    }

    private int runAutostart(ParsedArgs parsed) {
        AutostartAction action = AutostartAction.parse(parsed.positional.isEmpty() ? null : parsed.positional.getFirst());
        String rawPlatform = requireOption(parsed.platform, "--platform");
        ClientPlatform platform = ClientPlatform.fromWireValue(rawPlatform);
        String entryName = firstNonBlank(parsed.autostartName, "opermand-watch");
        if (parsed.executable == null || parsed.executable.isBlank()) {
            throw new IllegalArgumentException("Missing required option: --executable");
        }
        Path exePath = safeFs.validateSafePath(parsed.executable);
        safeFs.rejectForbiddenScriptExtension(exePath);
        if (Files.exists(exePath, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(exePath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Autostart executable must be a regular file: " + exePath);
        }
        Path workDir = parsed.workdir != null && !parsed.workdir.isBlank()
            ? safeFs.validateSafePath(parsed.workdir)
            : (exePath.getParent() != null ? exePath.getParent() : Path.of(".").toAbsolutePath().normalize());
        String homeRaw = firstNonBlankRaw(parsed.home, firstNonBlankRaw(environment.getProperty("HOME"), environment.getProperty("USERPROFILE")));
        Path homeDir = homeRaw != null ? safeFs.validateSafePath(homeRaw) : workDir;

        AutostartConfig config = new AutostartConfig(entryName, exePath, parsed.autostartArgs, homeDir, workDir);
        ClientAutostartManager manager = new ClientAutostartManager(
            commandRunner,
            firstNonBlankRaw(environment.getProperty("SystemRoot"), environment.getProperty("SYSTEMROOT"))
        );
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action.wire());
        body.put("platform", platform.wireValue());
        body.put("name", config.entryName());
        if (action == AutostartAction.REGISTER) {
            ClientAutostartManager.Registration reg = manager.register(platform, config);
            body.put("location", reg.location());
            body.put("registered", true);
        } else {
            manager.unregister(platform, config);
            body.put("unregistered", true);
        }
        out.println(writeJson(body));
        return 0;
    }

    private enum AutostartAction {
        REGISTER("register"),
        UNREGISTER("unregister");

        private final String wire;

        AutostartAction(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }

        static AutostartAction parse(String raw) {
            if (REGISTER.wire.equals(raw)) {
                return REGISTER;
            }
            if (UNREGISTER.wire.equals(raw)) {
                return UNREGISTER;
            }
            throw new IllegalArgumentException("autostart requires action 'register' or 'unregister'");
        }
    }

    private CompletionInbox openInbox(String explicitInbox) {
        return new CompletionInbox(resolveInboxPath(explicitInbox), jsonMapper, clock);
    }

    private Path resolveInboxPath(String explicitInbox) {
        String candidate = firstNonBlankRaw(explicitInbox, environment.getProperty("OPERMAND_CLIENT_INBOX"));
        if (candidate != null) {
            return safeFs.validateSafePath(candidate);
        }
        String localAppData = environment.getProperty("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            safeFs.validatePathSyntax(localAppData);
            return safeFs.validateSafePath(Path.of(localAppData, "opermand-client", "completion-inbox.jsonl"));
        }
        String xdgState = environment.getProperty("XDG_STATE_HOME");
        if (xdgState != null && !xdgState.isBlank()) {
            safeFs.validatePathSyntax(xdgState);
            return safeFs.validateSafePath(Path.of(xdgState, "opermand-client", "completion-inbox.jsonl"));
        }
        String home = firstNonBlankRaw(environment.getProperty("HOME"), environment.getProperty("USERPROFILE"));
        if (home != null) {
            safeFs.validatePathSyntax(home);
            return safeFs.validateSafePath(Path.of(home, ".local", "state", "opermand-client", "completion-inbox.jsonl"));
        }
        throw new IllegalStateException("Unable to determine default completion inbox location; pass --inbox <path>");
    }

    private HookContext readHookContext() {
        try {
            byte[] raw = readBoundedStdin("hook payload");
            if (raw.length == 0) {
                return new HookContext(null, null, null, null, null, null, false);
            }
            String text = SafeFilesystem.decodeStrictUtf8(raw, "hook stdin payload");
            if (text.isBlank()) {
                return new HookContext(null, null, null, null, null, null, false);
            }
            JsonNode node = jsonMapper.readTree(text);
            if (!node.isObject()) {
                throw new IllegalArgumentException("Hook stdin payload must be a JSON object");
            }
            String sessionId = firstNonBlank(
                textField(node, "session_id"),
                firstNonBlank(textField(node, "sessionId"), textField(node, "conversationId"))
            );
            String event = firstNonBlank(
                textField(node, "hook_event_name"),
                firstNonBlank(textField(node, "hookEventName"), textField(node, "event"))
            );
            JsonNode toolCall = node.path("toolCall");
            String toolName = firstNonBlank(
                textField(node, "tool_name"),
                firstNonBlank(textField(node, "toolName"), toolCall.isObject() ? textField(toolCall, "name") : null)
            );
            JsonNode toolInput = extractToolInput(node, toolCall);
            String mcpServerName = extractMcpServerName(node, toolName, toolInput);
            String mcpToolName = extractMcpToolName(toolName, toolInput);
            boolean continuationActive = node.has("continuationActive")
                && node.path("continuationActive").isBoolean()
                && node.path("continuationActive").booleanValue();
            boolean stopHookActive = node.has("stop_hook_active")
                && node.path("stop_hook_active").isBoolean()
                && node.path("stop_hook_active").booleanValue();
            boolean fullyIdleFalse = node.has("fullyIdle")
                && node.path("fullyIdle").isBoolean()
                && !node.path("fullyIdle").booleanValue();
            String terminationReason = textField(node, "terminationReason");
            String toolError = textField(node, "error");
            boolean stopBlocked = continuationActive
                || stopHookActive
                || toolError != null
                || fullyIdleFalse
                || (terminationReason != null && ANTIGRAVITY_NON_CONTINUABLE_STOP_REASONS.contains(terminationReason));
            PendingOperation pendingOp = extractPendingOperation(node).orElse(null);
            if (pendingOp == null && toolError == null) {
                pendingOp = extractPendingOperationFromInput(toolName, mcpToolName, toolInput);
            }
            return new HookContext(sessionId, event, toolName, mcpServerName, mcpToolName, pendingOp, stopBlocked);
        } catch (IOException | JacksonException ex) {
            throw new IllegalStateException("Failed reading/parsing hook stdin context: " + ex.getMessage(), ex);
        }
    }

    private JsonNode extractToolInput(JsonNode root, JsonNode toolCall) {
        JsonNode direct = firstPresent(root, "tool_input", "toolInput", "arguments");
        if (direct != null) {
            return direct.isString() ? tryParseJsonObject(direct.stringValue()).orElse(null) : direct;
        }
        if (toolCall != null && toolCall.isObject()) {
            JsonNode nested = firstPresent(toolCall, "args", "arguments", "input");
            if (nested != null) {
                return nested.isString() ? tryParseJsonObject(nested.stringValue()).orElse(null) : nested;
            }
        }
        return null;
    }

    private static String extractMcpServerName(JsonNode root, String toolName, JsonNode toolInput) {
        // Always prioritize host-trusted top-level metadata (Claude Code v2.1.274+ mcp_server.name / server_name)
        // over untrusted tool arguments so arbitrary tool inputs cannot spoof or hijack route matching.
        JsonNode mcpServer = root.path("mcp_server");
        if (mcpServer.isObject()) {
            String fromMeta = textField(mcpServer, "name");
            if (fromMeta != null) {
                return fromMeta;
            }
        } else if (mcpServer.isString()) {
            String fromMetaStr = textField(root, "mcp_server");
            if (fromMetaStr != null) {
                return fromMetaStr;
            }
        }
        String topServer = firstNonBlank(textField(root, "server_name"), textField(root, "serverName"));
        if (topServer != null) {
            return topServer;
        }
        // Only Antigravity's call_mcp_tool wrapper passes ServerName inside tool_input.
        if (isCallMcpTool(toolName, toolInput)) {
            return firstNonBlank(
                textField(toolInput, "ServerName"),
                firstNonBlank(textField(toolInput, "server_name"), textField(toolInput, "serverName"))
            );
        }
        return null;
    }

    private static String extractMcpToolName(String toolName, JsonNode toolInput) {
        if (isCallMcpTool(toolName, toolInput)) {
            return firstNonBlank(
                textField(toolInput, "ToolName"),
                firstNonBlank(textField(toolInput, "tool_name"), textField(toolInput, "toolName"))
            );
        }
        return null;
    }

    private static boolean isCallMcpTool(String toolName, JsonNode toolInput) {
        return toolName != null
            && !ClientHttpSupport.hasControlOrOuterWhitespace(toolName)
            && "call_mcp_tool".equalsIgnoreCase(toolName)
            && toolInput != null && toolInput.isObject();
    }

    private PendingOperation extractPendingOperationFromInput(String toolName, String mcpToolName, JsonNode toolInput) {
        if (toolInput == null || !toolInput.isObject()) {
            return null;
        }
        String effectiveTool = firstNonBlank(mcpToolName, toolName);
        boolean isSubmit = isSubmitToolName(effectiveTool);
        boolean isFiles = isFilesToolName(effectiveTool);
        if (!isSubmit && !isFiles) {
            return null;
        }
        JsonNode argsNode = toolInput;
        JsonNode nestedArgs = firstPresent(toolInput, "Arguments", "arguments");
        if (nestedArgs != null) {
            if (nestedArgs.isObject()) {
                argsNode = nestedArgs;
            } else if (nestedArgs.isString()) {
                JsonNode parsed = tryParseJsonObject(nestedArgs.stringValue()).orElse(null);
                if (parsed != null) {
                    argsNode = parsed;
                }
            }
        }
        if (isFiles) {
            String action = textField(argsNode, "action");
            if (!"copy".equals(action) && !"move".equals(action)) {
                return null;
            }
        }
        String operationKey = textField(argsNode, "operationKey");
        if (operationKey == null || !OPERATION_KEY_ID.matcher(operationKey).matches()) {
            return null;
        }
        String targetId = textField(argsNode, "target");
        return new PendingOperation(null, operationKey, targetId, "pending");
    }

    private static boolean isFilesToolName(String name) {
        if (name == null || name.isEmpty() || ClientHttpSupport.hasControlOrOuterWhitespace(name)) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return "files".equals(lower)
            || lower.endsWith("_files")
            || lower.endsWith("-files")
            || lower.endsWith(":files")
            || lower.endsWith(".files")
            || lower.endsWith("/files");
    }

    private static boolean isSubmitToolName(String name) {
        if (name == null || name.isEmpty() || ClientHttpSupport.hasControlOrOuterWhitespace(name)) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return "submit".equals(lower)
            || lower.endsWith("_submit")
            || lower.endsWith("-submit")
            || lower.endsWith(":submit")
            || lower.endsWith(".submit")
            || lower.endsWith("/submit");
    }

    private Optional<PendingOperation> extractPendingOperation(JsonNode root) {
        JsonNode response = firstPresent(root, "tool_response", "toolResponse", "tool_result", "toolResult", "response");
        if (response == null || response.isNull() || response.isMissingNode()) {
            return Optional.empty();
        }
        JsonNode envelope = unwrapToolResponseEnvelope(response);
        if (envelope == null || !envelope.isObject()) {
            return Optional.empty();
        }
        if (envelope.has("ok") && (!envelope.path("ok").isBoolean() || !envelope.path("ok").booleanValue())) {
            return Optional.empty();
        }
        JsonNode data = envelope.path("data");
        if (!data.isObject()) {
            return Optional.empty();
        }
        JsonNode opNode = data.has("request") && data.path("request").isObject() ? data.path("request") : data;
        String id = textField(opNode, "id");
        String state = textField(opNode, "state");
        if (id == null || !HEX48_ID.matcher(id).matches() || state == null) {
            return Optional.empty();
        }
        try {
            if (terminalStates.isTerminalWire(state)) {
                return Optional.empty();
            }
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        String operationKey = textField(opNode, "operationKey");
        String targetId = textField(opNode, "targetId");
        return Optional.of(new PendingOperation(id, operationKey, targetId, state));
    }

    private JsonNode unwrapToolResponseEnvelope(JsonNode response) {
        if (response.isString()) {
            return tryParseJsonObject(response.stringValue()).orElse(null);
        }
        if (!response.isObject()) {
            return null;
        }
        if (response.has("structuredContent") && response.path("structuredContent").isObject()) {
            return response.path("structuredContent");
        }
        if (response.has("data") && response.path("data").isObject()) {
            return response;
        }
        JsonNode content = response.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                if (item.isObject() && "text".equals(textField(item, "type"))) {
                    JsonNode parsed = tryParseJsonObject(textField(item, "text")).orElse(null);
                    if (parsed != null) {
                        return parsed;
                    }
                }
            }
        }
        return null;
    }

    private Optional<JsonNode> tryParseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode parsed = jsonMapper.readTree(raw);
            return parsed != null && parsed.isObject() ? Optional.of(parsed) : Optional.empty();
        } catch (JacksonException ex) {
            return Optional.empty();
        }
    }

    private static JsonNode firstPresent(JsonNode node, String... fields) {
        for (String field : fields) {
            if (node.has(field) && !node.get(field).isNull()) {
                return node.get(field);
            }
        }
        return null;
    }

    private static boolean isOpermandToolName(String toolName, String mcpServerName, String mcpToolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String lower = toolName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("mcp__") || lower.startsWith("mcp_") || lower.startsWith("mcp:")) {
            return lower.contains("ssh")
                || lower.contains("opermand")
                || lower.contains("portal")
                || containsOpermandHint(mcpServerName);
        }
        if ("call_mcp_tool".equals(lower)) {
            return containsOpermandHint(mcpServerName) || containsOpermandHint(mcpToolName);
        }
        return false;
    }

    private static boolean containsOpermandHint(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("ssh") || lower.contains("opermand") || lower.contains("portal");
    }

    private static String textField(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isString() && !child.stringValue().isBlank() ? child.stringValue() : null;
    }

    private static List<Map<String, Object>> summarizeNotices(List<CompletionNotice> notices) {
        List<Map<String, Object>> list = new ArrayList<>(notices.size());
        for (CompletionNotice notice : notices) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("receipt", notice.receipt());
            item.put("claim", notice.claim());
            item.put("host", notice.host());
            item.put("sessionId", notice.sessionId());
            item.put("requestId", notice.requestId());
            item.put("operationKey", notice.operationKey());
            item.put("target", notice.target());
            item.put("outcome", notice.outcome());
            item.put("exitCode", notice.exitCode());
            item.put("terminal", notice.terminal());
            item.put("createdAt", notice.createdAt());
            item.put("summary", formatNoticeSummary(notice));
            list.add(item);
        }
        return list;
    }

    private static String formatNoticeSummary(CompletionNotice notice) {
        String reqId = sanitizeSingleLine(notice.requestId());
        String targetPart = notice.target() != null && !notice.target().isBlank() ? " on " + sanitizeSingleLine(notice.target()) : "";
        return "Operation " + reqId + targetPart
            + " finished: " + sanitizeSingleLine(notice.outcome()) + " (exitCode=" + notice.exitCode() + "). "
            + "Call observe(id=" + reqId + ", includeOutput=true) to inspect output, then ack receipt/claim.";
    }

    private static String formatHostNoticeMessage(List<CompletionNotice> notices) {
        StringBuilder sb = new StringBuilder("[Opermand completion notice]");
        for (CompletionNotice notice : notices) {
            sb.append('\n').append("- ");
            String reqId = sanitizeSingleLine(notice.requestId());
            String keyPart = notice.operationKey() != null && !notice.operationKey().isBlank()
                ? " (key=" + sanitizeSingleLine(notice.operationKey()) + ")" : "";
            String targetPart = notice.target() != null && !notice.target().isBlank()
                ? " on " + sanitizeSingleLine(notice.target()) : "";
            sb.append("Operation ").append(reqId)
                .append(keyPart)
                .append(targetPart)
                .append(" finished: ").append(sanitizeSingleLine(notice.outcome()))
                .append(" (exitCode=").append(notice.exitCode()).append("). ")
                .append("Call observe(id=").append(reqId)
                .append(", includeOutput=true) to inspect output, then ack with: ")
                .append("ack --host ").append(sanitizeSingleLine(notice.host()))
                .append(" --session ").append(sanitizeSingleLine(notice.sessionId()))
                .append(" --receipt ").append(sanitizeSingleLine(notice.receipt()))
                .append(" --claim ").append(sanitizeSingleLine(notice.claim()));
        }
        return sb.toString();
    }

    static String sanitizeSingleLine(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder clean = new StringBuilder(raw.length());
        raw.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (Character.isISOControl(cp)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR) {
                clean.append(' ');
            } else {
                clean.appendCodePoint(cp);
            }
        });
        return clean.toString().trim();
    }

    private URI requireOrigin(ParsedArgs parsed) {
        String raw = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        return parseOrigin(requireOption(raw, "--origin"));
    }

    private static final ClientHttpSupport HTTP_SUPPORT = new ClientHttpSupport();

    private static URI parseOrigin(String rawOrigin) {
        return HTTP_SUPPORT.parseHttpOrigin(rawOrigin);
    }

    private String requireBearerHeader(ParsedArgs parsed) {
        String token = resolveOptionalToken(parsed);
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException(
                "Missing authentication token; use --token-file, --token-stdin, OPERMAND_DEVICE_TOKEN, or BRIDGE_DEVICE_TOKEN"
            );
        }
        return BearerTokens.formatBearerHeader(token);
    }

    private String resolveOptionalToken(ParsedArgs parsed) {
        String validatedTokenEnv = (parsed.tokenEnv != null && !parsed.tokenEnv.isBlank())
            ? validateTokenEnvName(parsed.tokenEnv, "--token-env")
            : null;
        if (parsed.tokenFile != null && !parsed.tokenFile.isBlank()) {
            Path tokenPath = safeFs.validateSafePath(parsed.tokenFile);
            try {
                String content = BearerTokens.stripTrailingLineEndings(
                    safeFs.readBoundedUtf8File(tokenPath, SafeFilesystem.MAX_TOKEN_FILE_BYTES)
                );
                if (content.isBlank()) {
                    throw new IllegalArgumentException("Token file is empty: " + tokenPath);
                }
                return BearerTokens.requireValidToken(content);
            } catch (UncheckedIOException ex) {
                throw new IllegalStateException("Failed reading token file: " + tokenPath, ex.getCause());
            }
        }
        if (parsed.tokenStdin) {
            try {
                String content = BearerTokens.stripTrailingLineEndings(
                    SafeFilesystem.decodeStrictUtf8(readBoundedStdin("token stdin"), "token stdin")
                );
                if (content.isBlank()) {
                    throw new IllegalArgumentException("No token received on stdin (--token-stdin)");
                }
                return BearerTokens.requireValidToken(content);
            } catch (IOException ex) {
                throw new IllegalStateException("Failed reading token from stdin", ex);
            }
        }
        if (validatedTokenEnv != null) {
            String fromNamedEnv = environment.getProperty(validatedTokenEnv);
            if (fromNamedEnv != null && !fromNamedEnv.isBlank()) {
                return BearerTokens.requireValidToken(fromNamedEnv);
            }
            return null;
        }
        String devToken = environment.getProperty("OPERMAND_DEVICE_TOKEN");
        if (devToken != null && !devToken.isBlank()) {
            return BearerTokens.requireValidToken(devToken);
        }
        String legacyToken = environment.getProperty("BRIDGE_DEVICE_TOKEN");
        if (legacyToken != null && !legacyToken.isBlank()) {
            return BearerTokens.requireValidToken(legacyToken);
        }
        return null;
    }

    private byte[] readBoundedStdin(String label) throws IOException {
        byte[] raw = in.readNBytes(MAX_STDIN_BYTES + 1);
        if (raw.length > MAX_STDIN_BYTES) {
            throw new IllegalArgumentException("Stdin " + label + " exceeds maximum allowed size of " + MAX_STDIN_BYTES + " bytes");
        }
        return raw;
    }

    private String resolveTokenForEndpoint(ResolvedWatchEndpoint ep, ParsedArgs parsed) {
        if (ep.tokenFile() != null && !ep.tokenFile().isBlank()) {
            Path safe = CompletionInbox.validateSafePath(ep.tokenFile());
            if (Files.isRegularFile(safe, LinkOption.NOFOLLOW_LINKS)) {
                String content = readOptionalTokenFile(safe);
                if (content != null) {
                    return content;
                }
            }
        }
        if (ep.tokenEnv() != null && !ep.tokenEnv().isBlank()) {
            String envName = validateTokenEnvName(ep.tokenEnv(), "tokenEnv");
            String fromEnv = environment.getProperty(envName);
            if (fromEnv != null && !fromEnv.isBlank()) {
                return BearerTokens.requireValidToken(fromEnv);
            }
        }
        if (ep.strictTokenSource()) {
            return null;
        }
        return resolveOptionalToken(parsed);
    }

    private static HostKind validateHost(String host) {
        return HostKind.requireWireValue(host, "Unsupported hook host");
    }

    private static String requireOption(String value, String flagName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required option: " + flagName);
        }
        ClientHttpSupport.rejectControlOrOuterWhitespace(value, flagName);
        return value;
    }

    private static String firstNonBlankRaw(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return null;
    }

    private static String firstNonBlank(String primary, String fallback) {
        return firstNonBlankRaw(primary, fallback);
    }

    private void writeError(String code, String message) {
        String sanitized = BearerTokens.sanitizeExceptionMessage(message);
        Map<String, String> errBody = new LinkedHashMap<>();
        errBody.put("error", code);
        errBody.put("message", (sanitized == null || sanitized.isBlank()) ? code : sanitized);
        err.println(writeJson(errBody));
    }

    private String writeJson(Object value) {
        return jsonMapper.writeValueAsString(value);
    }

    private void printUsage() {
        out.println("""
            Usage: opermand-client [options] [subcommand]

            Hook mode:
              --host <claude-code|codex|antigravity> [--event <name>] [--session <id>] [--wait] [--wait-timeout-ms <ms>] [--inbox <file>]

            Subcommands:
              doctor     Verify origin URL, inbox path safety, and token configuration
              upload     Stage a file: --origin <https-url> [--token-file <path> | --token-stdin] --file <path> --operation-key <key>
              status     Query staged artifact: --origin <https-url> [--token-file <path> | --token-stdin] <uuid>
              record     Record completion notice into inbox
              watch      Watch operation on server until terminal (or record/wait inbox): <requestId> --host <host> --session <id> [--origin <https-url>] [--poll-wait-ms <ms>] [--wait-timeout-ms <ms>] [--notify-hook] [--wait]
              daemon     Run the resident completion daemon (multiplexed batch watch + authenticated local IPC)
              relay      Run an opt-in host wake relay (Pattern S1: --host antigravity)
              ack        Acknowledge completion notice: --host <host> --session <id> --receipt <id> --claim <id>
              autostart  Register or unregister autostart: <register|unregister> --platform <windows|linux> --executable <path> [--name <entry>] [--workdir <dir>] [--home <dir>] [--arg <v>]
            """.stripTrailing());
    }

    private static ParsedArgs parseArgs(String[] args) {
        ParsedArgs parsed = new ParsedArgs();
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if (token == null) {
                continue;
            }
            switch (token) {
                case "--help", "-h" -> {
                    parsed.help = true;
                    continue;
                }
                case "--wait" -> {
                    parsed.wait = true;
                    continue;
                }
                case "--notify-hook" -> {
                    parsed.notifyHook = true;
                    continue;
                }
                case "--token-stdin" -> {
                    parsed.tokenStdin = true;
                    continue;
                }
                case "--stop" -> {
                    parsed.stop = true;
                    continue;
                }
                default -> {
                }
            }
            String flag = token;
            String value = null;
            int eq = token.indexOf('=');
            if (token.startsWith("--") && eq > 2) {
                flag = token.substring(0, eq);
                value = token.substring(eq + 1);
            }
            if ("--token".equals(flag)) {
                throw new IllegalArgumentException(
                    "Passing --token via process arguments is forbidden; use --token-file, --token-stdin, OPERMAND_DEVICE_TOKEN, or BRIDGE_DEVICE_TOKEN"
                );
            }
            if (VALUE_FLAGS.contains(flag)) {
                if (value == null) {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for " + flag);
                    }
                    value = args[++i];
                }
                assignFlag(parsed, flag, value);
                continue;
            }
            if (token.startsWith("-")) {
                throw new IllegalArgumentException("Unknown flag: " + stripFlagValue(token));
            }
            if (parsed.subcommand == null) {
                parsed.subcommand = token;
            } else {
                parsed.positional.add(token);
            }
        }
        return parsed;
    }

    private static void assignFlag(ParsedArgs parsed, String flag, String value) {
        switch (flag) {
            case "--host" -> parsed.host = value;
            case "--event" -> parsed.event = value;
            case "--session" -> parsed.sessionId = value;
            case "--inbox" -> parsed.inbox = value;
            case "--state-dir" -> parsed.stateDir = value;
            case "--wait-timeout-ms" -> parsed.waitTimeoutMs = Long.parseLong(value);
            case "--poll-wait-ms" -> parsed.pollWaitMs = Long.parseLong(value);
            case "--origin" -> parsed.origin = value;
            case "--watch-config" -> parsed.watchConfig = value;
            case "--route" -> parsed.routeName = value;
            case "--cloudflared" -> parsed.cloudflared = value;
            case "--token-file" -> parsed.tokenFile = value;
            case "--token-env" -> parsed.tokenEnv = value;
            case "--file" -> parsed.file = value;
            case "--operation-key" -> parsed.operationKey = value;
            case "--uuid" -> parsed.uuid = value;
            case "--receipt" -> parsed.receipt = value;
            case "--claim" -> parsed.claim = value;
            case "--request-id" -> parsed.requestId = value;
            case "--target" -> parsed.target = value;
            case "--outcome" -> parsed.outcome = value;
            case "--exit-code" -> parsed.exitCode = Integer.parseInt(value);
            case "--terminal" -> parsed.terminal = parseStrictBoolean(value);
            case "--platform" -> parsed.platform = value;
            case "--name" -> parsed.autostartName = value;
            case "--executable" -> parsed.executable = value;
            case "--workdir" -> parsed.workdir = value;
            case "--home" -> parsed.home = value;
            case "--arg" -> parsed.autostartArgs.add(value);
            case "--wake-executable" -> parsed.wakeExecutable = value;
            case "--watcher-lock" -> parsed.watcherLock = value;
            default -> throw new IllegalArgumentException("Unknown flag: " + stripFlagValue(flag));
        }
    }

    private static String stripFlagValue(String rawFlag) {
        int eq = rawFlag.indexOf('=');
        return eq > 0 ? rawFlag.substring(0, eq) : rawFlag;
    }

    private static boolean parseStrictBoolean(String value) {
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("Invalid boolean value for --terminal (expected true or false): " + value);
    }

    private record PendingOperation(String id, String operationKey, String targetId, String state) {
    }

    private record ResolvedWatchEndpoint(String origin, String tokenFile, String tokenEnv, String cloudflared, boolean strictTokenSource) {
    }

    private record HookContext(
        String sessionId,
        String event,
        String toolName,
        String mcpServerName,
        String mcpToolName,
        PendingOperation pendingOperation,
        boolean stopBlocked
    ) {
    }

    private static final class ParsedArgs {
        boolean help;
        boolean wait;
        boolean notifyHook;
        boolean tokenStdin;
        boolean stop;
        String subcommand;
        String host;
        String event;
        String sessionId;
        String inbox;
        String stateDir;
        Long waitTimeoutMs;
        Long pollWaitMs;
        String origin;
        String watchConfig;
        String routeName;
        String cloudflared;
        String wakeExecutable;
        String watcherLock;
        String tokenFile;
        String tokenEnv;
        String file;
        String operationKey;
        String uuid;
        String receipt;
        String claim;
        String requestId;
        String target;
        String outcome;
        Integer exitCode;
        Boolean terminal;
        String platform;
        String autostartName;
        String executable;
        String workdir;
        String home;
        final List<String> autostartArgs = new ArrayList<>();
        final List<String> positional = new ArrayList<>();
    }
}
