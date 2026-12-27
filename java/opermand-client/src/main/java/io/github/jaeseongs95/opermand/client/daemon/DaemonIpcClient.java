package io.github.jaeseongs95.opermand.client.daemon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.jaeseongs95.opermand.client.ClientHttpSupport;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JDK authenticated client for {@link DaemonIpcServer}, usable without booting a Spring context.
 */
public final class DaemonIpcClient {

    private static final Logger LOG = LoggerFactory.getLogger(DaemonIpcClient.class);
    static final long DEFAULT_READ_TIMEOUT_BUFFER_MS = 5_000L;
    private static final long MAX_IPC_WAIT_HINT_MS = 60_000L;
    private static final int MAX_ENDPOINT_FILE_BYTES = 16_384;

    private final Path stateDir;
    private final JsonMapper jsonMapper;
    private final SafeFilesystem fs;
    private final long readTimeoutBufferMs;

    public DaemonIpcClient(Path stateDir, JsonMapper jsonMapper, SafeFilesystem fs) {
        this(stateDir, jsonMapper, fs, DEFAULT_READ_TIMEOUT_BUFFER_MS);
    }

    public DaemonIpcClient(Path stateDir, JsonMapper jsonMapper, SafeFilesystem fs, long readTimeoutBufferMs) {
        this.fs = Objects.requireNonNull(fs, "fs");
        Objects.requireNonNull(stateDir, "stateDir");
        this.fs.validatePathSyntax(stateDir);
        this.stateDir = stateDir.toAbsolutePath().normalize();
        this.fs.validatePathSyntax(this.stateDir);
        this.jsonMapper = ClientHttpSupport.strictJsonMapper(Objects.requireNonNull(jsonMapper, "jsonMapper"));
        this.readTimeoutBufferMs = Math.clamp(readTimeoutBufferMs, 50L, 30_000L);
    }

    /** Sends a typed authenticated IPC command to the running daemon; returns empty if no daemon is reachable. */
    public Optional<JsonNode> send(DaemonIpcCommand command, Map<String, Object> fields) {
        Objects.requireNonNull(command, "command");
        return send(command.wireValue(), fields);
    }

    /** Sends an authenticated IPC command to the running daemon; returns empty if no daemon is reachable. */
    public Optional<JsonNode> send(String command, Map<String, Object> fields) {
        Objects.requireNonNull(command, "command");
        try {
            fs.rejectSymlinkChain(stateDir);
            fs.rejectReparsePoint(stateDir, true);
            Path endpointFile = stateDir.resolve("daemon.endpoint");
            BasicFileAttributes endpointAttrs;
            try {
                endpointAttrs = Files.readAttributes(endpointFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                return Optional.empty();
            }
            if (!endpointAttrs.isRegularFile() || endpointAttrs.isSymbolicLink() || endpointAttrs.isOther()) {
                LOG.warn("Daemon IPC endpoint metadata rejected by safety check (not a regular file)");
                return Optional.empty();
            }
            JsonNode endpoint = jsonMapper.readTree(fs.readBoundedUtf8File(endpointFile, MAX_ENDPOINT_FILE_BYTES));
            if (endpoint == null || !endpoint.isObject()) {
                LOG.warn("Daemon IPC endpoint metadata is not a JSON object");
                return Optional.empty();
            }
            String transport = endpoint.path("transport").asString("");
            String nonce = endpoint.path("nonce").asString("");
            if (nonce.isBlank()) {
                LOG.warn("Daemon IPC endpoint metadata is missing required nonce");
                return Optional.empty();
            }
            Map<String, Object> request = new LinkedHashMap<>();
            if (fields != null) {
                request.putAll(fields);
            }
            request.put("nonce", nonce);
            request.put("command", command);
            byte[] payload = jsonMapper.writeValueAsString(request).getBytes(StandardCharsets.UTF_8);
            long readTimeoutMs = computeReadTimeoutMs(fields);

            try (SocketChannel ch = openSocket(transport, endpoint)) {
                DaemonIpcServer.writeFrame(ch, payload, readTimeoutBufferMs);
                byte[] replyBytes = DaemonIpcServer.readFrame(ch, readTimeoutMs);
                JsonNode reply = jsonMapper.readTree(SafeFilesystem.decodeStrictUtf8(replyBytes, "daemon IPC response"));
                return reply != null && reply.isObject() ? Optional.of(reply) : Optional.empty();
            }
        } catch (NoSuchFileException | ConnectException ex) {
            return Optional.empty();
        } catch (IllegalArgumentException ex) {
            LOG.warn("Daemon IPC endpoint rejected by safety check ({})", ex.getClass().getSimpleName());
            return Optional.empty();
        } catch (JacksonException ex) {
            LOG.warn("Daemon IPC endpoint or response JSON is malformed ({})", ex.getClass().getSimpleName());
            return Optional.empty();
        } catch (IOException | UncheckedIOException ex) {
            LOG.debug("Daemon IPC request unavailable ({})", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private long computeReadTimeoutMs(Map<String, Object> fields) {
        long hintMs = 0L;
        if (fields != null) {
            hintMs = Math.max(extractLongHint(fields.get("timeoutMs")), extractLongHint(fields.get("waitMs")));
        }
        return Math.clamp(hintMs, 0L, MAX_IPC_WAIT_HINT_MS) + readTimeoutBufferMs;
    }

    private static long extractLongHint(Object value) {
        if (value instanceof Number num) {
            return num.longValue();
        }
        return 0L;
    }

    private SocketChannel openSocket(String transport, JsonNode endpoint) throws IOException {
        DaemonIpcTransport resolved = DaemonIpcTransport.fromWireValue(transport)
            .orElseThrow(() -> new IllegalArgumentException("Unsupported daemon IPC transport"));
        return switch (resolved) {
            case UNIX -> {
                String pathStr = endpoint.path("path").asString("");
                if (pathStr.isBlank()) {
                    throw new IllegalArgumentException("Missing unix socket path in daemon.endpoint");
                }
                fs.validatePathSyntax(pathStr);
                Path rawSock = Path.of(pathStr);
                fs.validatePathSyntax(rawSock);
                Path sockPath = rawSock.toAbsolutePath().normalize();
                if (!Objects.equals(sockPath.getParent(), stateDir)) {
                    throw new IllegalArgumentException("Unix socket path escapes daemon state directory");
                }
                fs.rejectSymlinkChain(stateDir);
                fs.rejectReparsePoint(stateDir, true);
                fs.rejectUnsafeSocketPath(sockPath, false);
                SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX);
                try {
                    ch.connect(UnixDomainSocketAddress.of(sockPath));
                } catch (IOException | RuntimeException ex) {
                    try {
                        ch.close();
                    } catch (IOException closeEx) {
                        ex.addSuppressed(closeEx);
                    }
                    throw ex;
                }
                yield ch;
            }
            case LOOPBACK -> {
                int port = endpoint.path("port").asInt(0);
                if (port <= 0 || port > 65535) {
                    throw new IllegalArgumentException("Invalid loopback port in daemon.endpoint");
                }
                SocketChannel ch = SocketChannel.open();
                try {
                    ch.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port));
                } catch (IOException | RuntimeException ex) {
                    try {
                        ch.close();
                    } catch (IOException closeEx) {
                        ex.addSuppressed(closeEx);
                    }
                    throw ex;
                }
                yield ch;
            }
        };
    }
}
