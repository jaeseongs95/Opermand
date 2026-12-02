package io.github.jaeseongs95.opermand.client.cli;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.env.Environment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.TerminalOperationStates;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;
import io.github.jaeseongs95.opermand.client.inbox.CompletionNotice;
import io.github.jaeseongs95.opermand.client.upload.ClientUploadService;
import io.github.jaeseongs95.opermand.client.upload.HttpUploadTransport;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;

/**
 * Command and hook dispatcher for the Opermand 3.x PC client CLI.
 */
public final class ClientCommand {

    public static final long MAX_WAIT_TIMEOUT_MS = 86_340_000L;
    private static final int MAX_STDIN_BYTES = 65_536;
    private static final Set<String> SUPPORTED_HOSTS = Set.of("claude-code", "codex", "antigravity");
    private static final Set<String> VALUE_FLAGS = Set.of(
        "--host",
        "--event",
        "--session",
        "--inbox",
        "--wait-timeout-ms",
        "--origin",
        "--token",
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
        "--wake-executable"
    );

    private final Environment environment;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final PrintStream out;
    private final PrintStream err;
    private final InputStream in;
    private final UploadTransport uploadTransport;
    private final Digester digester;
    private final TerminalOperationStates terminalStates = new TerminalOperationStates();

    public ClientCommand(Environment environment, JsonMapper jsonMapper, Clock clock, PrintStream out, PrintStream err, InputStream in) {
        this(
            environment,
            jsonMapper,
            clock,
            out,
            err,
            in,
            new HttpUploadTransport(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build(), jsonMapper),
            new Sha256Digester()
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
        Digester digester
    ) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.in = Objects.requireNonNull(in, "in");
        this.uploadTransport = Objects.requireNonNull(uploadTransport, "uploadTransport");
        this.digester = Objects.requireNonNull(digester, "digester");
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
                case "ack" -> runAck(parsed);
                default -> {
                    writeError("UNKNOWN_SUBCOMMAND", "Unsupported subcommand: " + parsed.subcommand);
                    yield 1;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException ex) {
            writeError("INVALID_REQUEST", ex.getMessage());
            return 1;
        }
    }

    private int runHook(ParsedArgs parsed) {
        String host = validateHost(parsed.host);
        HookContext context = readHookContext();
        String sessionId = firstNonBlank(parsed.sessionId, context.sessionId);
        String event = firstNonBlank(parsed.event, context.event);

        CompletionInbox inbox = openInbox(parsed.inbox);
        List<CompletionNotice> pending;
        if (parsed.wait) {
            long waitMs = Math.clamp(parsed.waitTimeoutMs != null ? parsed.waitTimeoutMs : MAX_WAIT_TIMEOUT_MS, 0L, MAX_WAIT_TIMEOUT_MS);
            pending = inbox.waitForPending(host, sessionId, waitMs);
            if ("claude-code".equals(host) && !pending.isEmpty()) {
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
            pending = inbox.listPending(host, sessionId);
        }

        if (!pending.isEmpty()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("host", host);
            if (event != null) {
                payload.put("event", event);
            }
            payload.put("notices", summarizeNotices(pending));
            out.println(writeJson(payload));
        }
        return 0;
    }

    private int runDoctor(ParsedArgs parsed) {
        Path inboxPath = resolveInboxPath(parsed.inbox);
        CompletionInbox.validateSafePath(inboxPath);
        String rawOrigin = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        String normalizedOrigin = null;
        if (rawOrigin != null) {
            normalizedOrigin = parseOrigin(rawOrigin).toString();
        }
        boolean tokenConfigured = firstNonBlank(parsed.token, environment.getProperty("BRIDGE_MCP_TOKEN")) != null;
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("ok", true);
        report.put("inbox", inboxPath.toString());
        if (parsed.host != null) {
            report.put("host", validateHost(parsed.host));
        }
        if (normalizedOrigin != null) {
            report.put("origin", normalizedOrigin);
        }
        report.put("tokenConfigured", tokenConfigured);
        out.println(writeJson(report));
        return 0;
    }

    private int runUpload(ParsedArgs parsed) {
        URI origin = requireOrigin(parsed);
        String authHeader = requireBearerHeader(parsed);
        String fileRaw = requireOption(parsed.file, "--file");
        String keyRaw = requireOption(parsed.operationKey, "--operation-key");
        Path file = Path.of(fileRaw);
        RequestKey operationKey = new RequestKey(keyRaw);

        ClientUploadService service = new ClientUploadService(uploadTransport, digester);
        ClientUploadService.StagedUploadResult result = service.upload(origin, authHeader, operationKey, file);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("uuid", result.uuid().text());
        out.println(writeJson(body));
        return 0;
    }

    private int runStatus(ParsedArgs parsed) {
        URI origin = requireOrigin(parsed);
        String authHeader = requireBearerHeader(parsed);
        String uuidRaw = firstNonBlank(parsed.uuid, parsed.positional.isEmpty() ? null : parsed.positional.get(0));
        ArtifactUuid uuid = ArtifactUuid.parse(requireOption(uuidRaw, "--uuid"));

        UploadTransport.StagedStatus status = uploadTransport.stat(origin, authHeader, uuid);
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
        String host = validateHost(requireOption(parsed.host, "--host"));
        String sessionId = requireOption(parsed.sessionId, "--session");
        String requestId = requireOption(parsed.requestId, "--request-id");
        String receipt = firstNonBlank(parsed.receipt, UUID.randomUUID().toString());
        String claim = firstNonBlank(parsed.claim, UUID.randomUUID().toString());
        String outcome = firstNonBlank(parsed.outcome, "COMPLETED");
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
        String requestId = firstNonBlank(parsed.requestId, parsed.positional.isEmpty() ? null : parsed.positional.get(0));
        requestId = requireOption(requestId, "<requestId>");
        String host = validateHost(requireOption(parsed.host, "--host"));
        String sessionId = requireOption(parsed.sessionId, "--session");
        CompletionInbox inbox = openInbox(parsed.inbox);

        String outcome = firstNonBlank(parsed.outcome, "COMPLETED");
        if (parsed.notifyHook || parsed.outcome != null || parsed.receipt != null) {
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

    private int runAck(ParsedArgs parsed) {
        CompletionInbox inbox = openInbox(parsed.inbox);
        String host = validateHost(requireOption(parsed.host, "--host"));
        String sessionId = requireOption(parsed.sessionId, "--session");
        String receipt = requireOption(parsed.receipt, "--receipt");
        String claim = requireOption(parsed.claim, "--claim");

        CompletionNotice acked = inbox.ack(host, sessionId, receipt, claim);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("acked", true);
        body.put("receipt", acked.receipt());
        body.put("ackedAt", acked.ackedAt());
        out.println(writeJson(body));
        return 0;
    }

    private CompletionInbox openInbox(String explicitInbox) {
        return new CompletionInbox(resolveInboxPath(explicitInbox), jsonMapper, clock);
    }

    private Path resolveInboxPath(String explicitInbox) {
        String candidate = firstNonBlank(explicitInbox, environment.getProperty("OPERMAND_CLIENT_INBOX"));
        if (candidate != null) {
            return CompletionInbox.validateSafePath(candidate);
        }
        String localAppData = environment.getProperty("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Path.of(localAppData, "opermand-client", "completion-inbox.jsonl");
        }
        String xdgState = environment.getProperty("XDG_STATE_HOME");
        if (xdgState != null && !xdgState.isBlank()) {
            return Path.of(xdgState, "opermand-client", "completion-inbox.jsonl");
        }
        String home = firstNonBlank(environment.getProperty("HOME"), environment.getProperty("USERPROFILE"));
        if (home != null) {
            return Path.of(home, ".local", "state", "opermand-client", "completion-inbox.jsonl");
        }
        throw new IllegalStateException("Unable to determine default completion inbox location; pass --inbox <path>");
    }

    private HookContext readHookContext() {
        try {
            if (in.available() <= 0) {
                return new HookContext(null, null);
            }
            byte[] raw = in.readNBytes(MAX_STDIN_BYTES);
            String text = new String(raw, StandardCharsets.UTF_8).trim();
            if (text.isEmpty() || !text.startsWith("{")) {
                return new HookContext(null, null);
            }
            JsonNode node = jsonMapper.readTree(text);
            String sessionId = firstNonBlank(textField(node, "session_id"), textField(node, "sessionId"));
            String event = firstNonBlank(textField(node, "hook_event_name"), textField(node, "event"));
            return new HookContext(sessionId, event);
        } catch (IOException | RuntimeException ignored) {
            return new HookContext(null, null);
        }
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
            list.add(item);
        }
        return list;
    }

    private URI requireOrigin(ParsedArgs parsed) {
        String raw = firstNonBlank(parsed.origin, environment.getProperty("BRIDGE_ORIGIN"));
        return parseOrigin(requireOption(raw, "--origin"));
    }

    private static URI parseOrigin(String rawOrigin) {
        URI uri = URI.create(rawOrigin.trim());
        String scheme = uri.getScheme();
        if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("Origin must use http or https: " + rawOrigin);
        }
        if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Origin must not contain userinfo, query, or fragment: " + rawOrigin);
        }
        return uri;
    }

    private String requireBearerHeader(ParsedArgs parsed) {
        String token = firstNonBlank(parsed.token, environment.getProperty("BRIDGE_MCP_TOKEN"));
        return "Bearer " + requireOption(token, "--token");
    }

    private static String validateHost(String host) {
        if (host == null || !SUPPORTED_HOSTS.contains(host)) {
            throw new IllegalArgumentException("Unsupported hook host: " + host);
        }
        return host;
    }

    private static String requireOption(String value, String flagName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing required option: " + flagName);
        }
        return value.trim();
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.trim();
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback.trim();
        }
        return null;
    }

    private void writeError(String code, String message) {
        Map<String, String> errBody = new LinkedHashMap<>();
        errBody.put("error", code);
        errBody.put("message", message == null ? code : message);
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
              doctor   Verify origin URL, inbox path safety, and token configuration
              upload   Stage a file: --origin <url> --token <token> --file <path> --operation-key <key>
              status   Query staged artifact: --origin <url> --token <token> <uuid>
              record   Record completion notice into inbox
              watch    Watch or record request notice in inbox: <requestId> --host <host> --session <id> [--notify-hook] [--wait]
              ack      Acknowledge completion notice: --host <host> --session <id> --receipt <id> --claim <id>
            """.stripTrailing());
    }

    private static ParsedArgs parseArgs(String[] args) {
        ParsedArgs parsed = new ParsedArgs();
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if (token == null) {
                continue;
            }
            if ("--help".equals(token) || "-h".equals(token)) {
                parsed.help = true;
                continue;
            }
            if ("--wait".equals(token)) {
                parsed.wait = true;
                continue;
            }
            if ("--notify-hook".equals(token)) {
                parsed.notifyHook = true;
                continue;
            }
            String flag = token;
            String value = null;
            int eq = token.indexOf('=');
            if (token.startsWith("--") && eq > 2) {
                flag = token.substring(0, eq);
                value = token.substring(eq + 1);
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
                throw new IllegalArgumentException("Unknown flag: " + token);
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
            case "--wait-timeout-ms" -> parsed.waitTimeoutMs = Long.parseLong(value);
            case "--origin" -> parsed.origin = value;
            case "--token" -> parsed.token = value;
            case "--file" -> parsed.file = value;
            case "--operation-key" -> parsed.operationKey = value;
            case "--uuid" -> parsed.uuid = value;
            case "--receipt" -> parsed.receipt = value;
            case "--claim" -> parsed.claim = value;
            case "--request-id" -> parsed.requestId = value;
            case "--target" -> parsed.target = value;
            case "--outcome" -> parsed.outcome = value;
            case "--exit-code" -> parsed.exitCode = Integer.parseInt(value);
            case "--terminal" -> parsed.terminal = Boolean.parseBoolean(value);
            case "--wake-executable" -> {
                // Accepted for backwards-compatible CLI invocations; ignored in 3.x Java launcher.
            }
            default -> throw new IllegalArgumentException("Unknown flag: " + flag);
        }
    }

    private record HookContext(String sessionId, String event) {
    }

    private static final class ParsedArgs {
        boolean help;
        boolean wait;
        boolean notifyHook;
        String subcommand;
        String host;
        String event;
        String sessionId;
        String inbox;
        Long waitTimeoutMs;
        String origin;
        String token;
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
        final List<String> positional = new ArrayList<>();
    }
}
