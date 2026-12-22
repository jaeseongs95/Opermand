package io.github.jaeseongs95.opermand.client.daemon;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskExecutor;
import io.github.jaeseongs95.opermand.client.BearerTokens;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Authenticated, non-HTTP length-prefixed JSON IPC server for the resident {@code opermand-client} daemon.
 *
 * <p>Uses {@link StandardProtocolFamily#UNIX} inside the owner-only state directory whenever the socket
 * path fits safely under Windows/POSIX {@code sun_path} limits (<= 100 UTF-8 bytes), falling back to an
 * ephemeral {@code 127.0.0.1:0} listener otherwise. Every connection MUST authenticate with the per-boot
 * 256-bit CSPRNG nonce stored in the owner-only {@code daemon.endpoint} file. Non-HTTP binary length
 * framing prevents browser CSRF and DNS-rebinding attacks regardless of transport.
 */
public final class DaemonIpcServer implements Closeable {

    private static final Logger LOG = LoggerFactory.getLogger(DaemonIpcServer.class);
    static final int MAX_FRAME_BYTES = 65_536;
    static final int MAX_AF_UNIX_PATH_UTF8_BYTES = 100;
    static final long DEFAULT_SERVER_READ_TIMEOUT_MS = 2_000L;
    static final long DEFAULT_WRITE_TIMEOUT_MS = 5_000L;
    private static final int MAX_CONCURRENT_IPC_CONNECTIONS = 64;
    private static final long ACCEPT_ERROR_BACKOFF_MS = 50L;

    private final Path endpointFile;
    private final Path unixSocketPath;
    private final JsonMapper jsonMapper;
    private final SafeFilesystem fs;
    private final TaskExecutor executor;
    private final Function<JsonNode, Map<String, Object>> handler;
    private final long requestReadTimeoutMs;

    private final ServerSocketChannel serverChannel;
    private final DaemonIpcTransport transport;
    private final int port;
    private final String nonce;
    private final byte[] nonceBytes;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    private final Semaphore connectionSlots = new Semaphore(MAX_CONCURRENT_IPC_CONNECTIONS);

    public DaemonIpcServer(
        Path stateDir,
        JsonMapper jsonMapper,
        SafeFilesystem fs,
        TaskExecutor executor,
        Function<JsonNode, Map<String, Object>> handler
    ) {
        this(stateDir, jsonMapper, fs, executor, handler, DEFAULT_SERVER_READ_TIMEOUT_MS);
    }

    DaemonIpcServer(
        Path stateDir,
        JsonMapper jsonMapper,
        SafeFilesystem fs,
        TaskExecutor executor,
        Function<JsonNode, Map<String, Object>> handler,
        long requestReadTimeoutMs
    ) {
        Path resolvedStateDir = fs.ensureOwnerDirectory(Objects.requireNonNull(stateDir, "stateDir"));
        this.endpointFile = resolvedStateDir.resolve("daemon.endpoint");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.fs = Objects.requireNonNull(fs, "fs");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.handler = Objects.requireNonNull(handler, "handler");
        this.requestReadTimeoutMs = Math.clamp(requestReadTimeoutMs, 50L, 10_000L);

        byte[] rawNonce = new byte[32];
        new SecureRandom().nextBytes(rawNonce);
        this.nonce = HexFormat.of().formatHex(rawNonce);
        this.nonceBytes = this.nonce.getBytes(StandardCharsets.UTF_8);

        BoundChannel bound = bindChannel(resolvedStateDir, this.fs);
        this.serverChannel = bound.channel();
        this.transport = bound.transport();
        this.unixSocketPath = bound.socketPath();
        this.port = bound.port();

        try {
            writeEndpointDescriptor();
            this.executor.execute(this::acceptLoop);
        } catch (RuntimeException | Error ex) {
            running.set(false);
            rollbackInitQuietly(ex);
            throw ex;
        }
    }

    private void rollbackInitQuietly(Throwable failure) {
        try {
            close();
        } catch (IOException | RuntimeException cleanupEx) {
            failure.addSuppressed(cleanupEx);
        }
    }

    public String transport() {
        return transport.wireValue();
    }

    public DaemonIpcTransport transportKind() {
        return transport;
    }

    public Path endpointFile() {
        return endpointFile;
    }

    public int port() {
        return port;
    }

    private void writeEndpointDescriptor() {
        Map<String, Object> descriptor = new LinkedHashMap<>();
        descriptor.put("schemaVersion", 1);
        descriptor.put("transport", transport.wireValue());
        if (unixSocketPath != null) {
            descriptor.put("path", unixSocketPath.toString());
        } else {
            descriptor.put("host", "127.0.0.1");
            descriptor.put("port", port);
        }
        descriptor.put("nonce", nonce);
        descriptor.put("pid", ProcessHandle.current().pid());
        fs.writeAtomicFsync(endpointFile, jsonMapper.writeValueAsString(descriptor) + "\n");
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                SocketChannel client = serverChannel.accept();
                if (client == null) {
                    continue;
                }
                if (!connectionSlots.tryAcquire()) {
                    closeQuietly(client);
                    continue;
                }
                dispatchAcceptedClient(client);
            } catch (IOException ex) {
                if (!running.get()) {
                    return;
                }
                LOG.warn("Daemon IPC accept failed; backing off {}ms", ACCEPT_ERROR_BACKOFF_MS, ex);
                if (!awaitAcceptBackoff(shutdownLatch, ACCEPT_ERROR_BACKOFF_MS)) {
                    return;
                }
            }
        }
    }

    static boolean awaitAcceptBackoff(CountDownLatch latch, long timeoutMs) {
        try {
            return !latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void dispatchAcceptedClient(SocketChannel client) {
        AtomicBoolean permitReleased = new AtomicBoolean(false);
        Runnable releaseOnce = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                connectionSlots.release();
            }
        };
        try {
            executor.execute(() -> {
                try {
                    handleConnection(client);
                } finally {
                    releaseOnce.run();
                }
            });
        } catch (RuntimeException ex) {
            LOG.warn("Failed dispatching accepted daemon IPC connection", ex);
            closeQuietly(client);
            releaseOnce.run();
        }
    }

    private void handleConnection(SocketChannel channel) {
        try (SocketChannel socket = channel) {
            byte[] payload = readFrame(socket, requestReadTimeoutMs);
            JsonNode root = jsonMapper.readTree(SafeFilesystem.decodeStrictUtf8(payload, "daemon IPC request"));
            String providedNonce = root.path("nonce").asString("");
            if (!MessageDigest.isEqual(providedNonce.getBytes(StandardCharsets.UTF_8), nonceBytes)) {
                writeResponse(socket, Map.of("ok", false, "error", "UNAUTHORIZED"));
                return;
            }
            Map<String, Object> reply;
            try {
                reply = handler.apply(root);
            } catch (IllegalArgumentException ex) {
                String sanitized = ex.getMessage() != null ? BearerTokens.sanitizeExceptionMessage(ex.getMessage()) : null;
                String msg = (sanitized != null && !sanitized.isBlank()) ? sanitized : "Invalid request";
                reply = Map.of("ok", false, "error", "INVALID_REQUEST", "message", msg);
            } catch (RuntimeException ex) {
                LOG.warn("Daemon IPC request handler failed", ex);
                reply = Map.of("ok", false, "error", "INTERNAL_ERROR");
            }
            writeResponse(socket, reply);
        } catch (IOException | JacksonException | IllegalArgumentException ex) {
            // Connection dropped, timed out, or malformed frame/UTF-8/JSON; close cleanly and free slot.
            LOG.debug("Daemon IPC connection closed after I/O, encoding, or JSON error", ex);
        }
    }

    private void writeResponse(SocketChannel socket, Map<String, Object> reply) throws IOException {
        byte[] bytes = jsonMapper.writeValueAsString(reply).getBytes(StandardCharsets.UTF_8);
        writeFrame(socket, bytes, DEFAULT_WRITE_TIMEOUT_MS);
    }

    static void writeFrame(SocketChannel channel, byte[] payload, long timeoutMs) throws IOException {
        if (payload.length > MAX_FRAME_BYTES) {
            throw new IOException("IPC frame exceeds max size: " + payload.length);
        }
        ByteBuffer buf = ByteBuffer.allocate(4 + payload.length);
        buf.putInt(payload.length);
        buf.put(payload);
        buf.flip();
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        channel.configureBlocking(false);
        transferFullyWithTimeout(channel, buf, deadlineNanos, false);
    }

    static byte[] readFrame(SocketChannel channel, long timeoutMs) throws IOException {
        long deadlineNanos = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        channel.configureBlocking(false);
        ByteBuffer lenBuf = ByteBuffer.allocate(4);
        transferFullyWithTimeout(channel, lenBuf, deadlineNanos, true);
        lenBuf.flip();
        int len = lenBuf.getInt();
        if (len <= 0 || len > MAX_FRAME_BYTES) {
            throw new IOException("Invalid IPC frame length: " + len);
        }
        ByteBuffer body = ByteBuffer.allocate(len);
        transferFullyWithTimeout(channel, body, deadlineNanos, true);
        return body.array();
    }

    private static void transferFullyWithTimeout(
        SocketChannel channel,
        ByteBuffer buf,
        long deadlineNanos,
        boolean reading
    ) throws IOException {
        Selector selector = null;
        try {
            while (buf.hasRemaining()) {
                int n = reading ? channel.read(buf) : channel.write(buf);
                if (reading && n < 0) {
                    throw new EOFException("Unexpected EOF on IPC socket");
                }
                if (n > 0) {
                    continue;
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw new SocketTimeoutException(reading ? "Timed out reading IPC frame" : "Timed out writing IPC frame");
                }
                if (selector == null) {
                    selector = Selector.open();
                    channel.register(selector, reading ? SelectionKey.OP_READ : SelectionKey.OP_WRITE);
                }
                long waitMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
                selector.select(waitMs);
                selector.selectedKeys().clear();
            }
        } finally {
            if (selector != null) {
                selector.close();
            }
        }
    }

    private static BoundChannel bindChannel(Path stateDir, SafeFilesystem fs) {
        Path sock = stateDir.resolve("d.sock");
        if (sock.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_AF_UNIX_PATH_UTF8_BYTES) {
            ServerSocketChannel unix = null;
            try {
                removeStaleUnixSocket(sock, fs);
                unix = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
                unix.bind(UnixDomainSocketAddress.of(sock), 128);
                return new BoundChannel(unix, DaemonIpcTransport.UNIX, sock, 0);
            } catch (UnsafeSocketPathException ex) {
                closeQuietly(unix);
                throw ex;
            } catch (IOException | UnsupportedOperationException ex) {
                closeQuietly(unix);
                // Fall back to hardened ephemeral loopback only for genuine transport unavailability.
                unixUnavailable(ex);
            }
        }
        ServerSocketChannel tcp = null;
        try {
            tcp = ServerSocketChannel.open();
            tcp.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 128);
            InetSocketAddress local = (InetSocketAddress) tcp.getLocalAddress();
            return new BoundChannel(tcp, DaemonIpcTransport.LOOPBACK, null, local.getPort());
        } catch (IOException ex) {
            closeQuietly(tcp);
            throw new UncheckedIOException("Failed binding daemon IPC channel", ex);
        }
    }

    private static void removeStaleUnixSocket(Path sock, SafeFilesystem fs) throws IOException {
        Path parent = sock.getParent();
        if (parent != null) {
            try {
                fs.rejectSymlinkChain(parent);
                fs.rejectReparsePoint(parent, true);
            } catch (IllegalArgumentException ex) {
                throw new UnsafeSocketPathException("Refusing unsafe daemon IPC state directory", ex);
            }
        }
        try {
            fs.rejectUnsafeSocketPath(sock, true);
        } catch (IllegalArgumentException ex) {
            throw new UnsafeSocketPathException("Refusing to replace symlink, junction, or directory at socket path: " + sock, ex);
        }
        try {
            Files.deleteIfExists(sock);
        } catch (IOException ex) {
            throw new UnsafeSocketPathException("Failed removing stale daemon IPC socket safely", ex);
        }
    }

    static void closeQuietly(Channel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException ex) {
            LOG.debug("Ignoring error while closing daemon IPC channel", ex);
        }
    }

    private static void unixUnavailable(Exception ex) {
        LOG.debug("AF_UNIX daemon IPC unavailable; falling back to loopback", ex);
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        shutdownLatch.countDown();
        closeAll(serverChannel, endpointFile, unixSocketPath);
    }

    static void closeAll(Closeable channel, Path endpointFile, Path unixSocketPath) throws IOException {
        IOException first = null;
        try {
            channel.close();
        } catch (IOException ex) {
            first = ex;
        }
        try {
            deleteRegularFileSafely(endpointFile);
        } catch (IOException ex) {
            if (first == null) {
                first = ex;
            } else {
                first.addSuppressed(ex);
            }
        }
        if (unixSocketPath != null) {
            try {
                deleteSocketFileSafely(unixSocketPath);
            } catch (IOException ex) {
                if (first == null) {
                    first = ex;
                } else {
                    first.addSuppressed(ex);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    private static void deleteRegularFileSafely(Path path) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther() || attrs.isDirectory()) {
                throw new IOException("Refusing to delete symlink, reparse point, or directory: " + path);
            }
        } catch (NoSuchFileException missing) {
            return;
        }
        Files.deleteIfExists(path);
    }

    private static void deleteSocketFileSafely(Path path) throws IOException {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isDirectory()) {
                throw new IOException("Refusing to delete symlink, junction, or directory at socket path: " + path);
            }
        } catch (NoSuchFileException missing) {
            return;
        }
        Files.deleteIfExists(path);
    }

    /** Thrown when the socket path or its parent directory fails safety checks; never triggers TCP fallback. */
    static final class UnsafeSocketPathException extends SecurityException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        UnsafeSocketPathException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private record BoundChannel(ServerSocketChannel channel, DaemonIpcTransport transport, Path socketPath, int port) {
    }
}
