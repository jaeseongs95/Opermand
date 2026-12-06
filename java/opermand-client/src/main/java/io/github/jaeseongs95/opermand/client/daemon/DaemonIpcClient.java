package io.github.jaeseongs95.opermand.client.daemon;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pure-JDK authenticated client for {@link DaemonIpcServer}, usable without booting a Spring context.
 */
public final class DaemonIpcClient {

    private final Path stateDir;
    private final JsonMapper jsonMapper;
    private final SafeFilesystem fs;

    public DaemonIpcClient(Path stateDir, JsonMapper jsonMapper, SafeFilesystem fs) {
        this.stateDir = Objects.requireNonNull(stateDir, "stateDir").toAbsolutePath().normalize();
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.fs = Objects.requireNonNull(fs, "fs");
    }

    /** Sends an authenticated IPC command to the running daemon; returns empty if no daemon is reachable. */
    public Optional<JsonNode> send(String command, Map<String, Object> fields) {
        Objects.requireNonNull(command, "command");
        Path endpointFile = stateDir.resolve("daemon.endpoint");
        if (!fs.isSafeRegularFile(endpointFile)) {
            return Optional.empty();
        }
        try {
            JsonNode endpoint = jsonMapper.readTree(Files.readString(endpointFile, StandardCharsets.UTF_8));
            String transport = endpoint.path("transport").asString("");
            String nonce = endpoint.path("nonce").asString("");
            if (nonce.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("nonce", nonce);
            request.put("command", command);
            if (fields != null) {
                request.putAll(fields);
            }
            byte[] payload = jsonMapper.writeValueAsString(request).getBytes(StandardCharsets.UTF_8);

            try (SocketChannel ch = openSocket(transport, endpoint)) {
                DaemonIpcServer.writeFrame(ch, payload);
                byte[] replyBytes = DaemonIpcServer.readFrame(ch);
                return Optional.of(jsonMapper.readTree(new String(replyBytes, StandardCharsets.UTF_8)));
            }
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private SocketChannel openSocket(String transport, JsonNode endpoint) throws IOException {
        if ("unix".equals(transport)) {
            String pathStr = endpoint.path("path").asString("");
            if (pathStr.isBlank()) {
                throw new IOException("Missing unix socket path in daemon.endpoint");
            }
            SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX);
            ch.connect(UnixDomainSocketAddress.of(Path.of(pathStr)));
            return ch;
        }
        if ("loopback".equals(transport)) {
            int port = endpoint.path("port").asInt(0);
            if (port <= 0 || port > 65535) {
                throw new IOException("Invalid loopback port in daemon.endpoint: " + port);
            }
            SocketChannel ch = SocketChannel.open();
            ch.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port));
            return ch;
        }
        throw new IOException("Unsupported daemon IPC transport: " + transport);
    }
}
