package io.github.jaeseongs95.opermand.client.daemon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class DaemonIpcServerBoundaryTest {

    private static final Logger LOG = LoggerFactory.getLogger(DaemonIpcServerBoundaryTest.class);
    private final List<SimpleAsyncTaskExecutor> testExecutors = new ArrayList<>();

    private SimpleAsyncTaskExecutor newVirtualExecutor(String prefix) {
        SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor(prefix);
        exec.setVirtualThreads(true);
        testExecutors.add(exec);
        return exec;
    }

    @org.junit.jupiter.api.AfterEach
    void closeTestExecutors() {
        for (SimpleAsyncTaskExecutor exec : testExecutors) {
            exec.close();
        }
        testExecutors.clear();
    }

    private final JsonMapper json = JsonMapper.builder().build();
    private final SafeFilesystem fs = new SafeFilesystem();

    @VeridgerCase("SSH_PORTAL-TC-INT-0440")
    @Test
    @DisplayName("writeFrame rejects payloads above MAX_FRAME_BYTES and times out when peer stops reading")
    void writeFrameRejectsOversizedPayloadAndTimesOutOnBackpressure() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.setOption(StandardSocketOptions.SO_RCVBUF, 4096);
            listener.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0));
            InetSocketAddress addr = (InetSocketAddress) listener.getLocalAddress();

            try (ExecutorService acceptExec = Executors.newVirtualThreadPerTaskExecutor()) {
                CompletableFuture<SocketChannel> acceptedFuture = CompletableFuture.supplyAsync(() -> {
                    try {
                        SocketChannel peer = listener.accept();
                        peer.setOption(StandardSocketOptions.SO_RCVBUF, 4096);
                        return peer;
                    } catch (IOException ex) {
                        return null;
                    }
                }, acceptExec);

                try (SocketChannel client = SocketChannel.open()) {
                    client.setOption(StandardSocketOptions.SO_SNDBUF, 4096);
                    client.connect(addr);
                    SocketChannel peer = acceptedFuture.get(2, TimeUnit.SECONDS);
                    assertThat(peer).isNotNull();
                    try (SocketChannel peerToClose = peer) {
                        assertThat(peerToClose.isOpen()).isTrue();
                        byte[] oversized = new byte[DaemonIpcServer.MAX_FRAME_BYTES + 1];
                        assertThatThrownBy(() -> DaemonIpcServer.writeFrame(client, oversized, 100L))
                            .isInstanceOf(IOException.class)
                            .hasMessageContaining("exceeds max size");

                        byte[] maxPayload = new byte[DaemonIpcServer.MAX_FRAME_BYTES];
                        SocketTimeoutException observedTimeout = null;
                        for (int i = 0; i < 256; i++) {
                            try {
                                DaemonIpcServer.writeFrame(client, maxPayload, 30L);
                            } catch (SocketTimeoutException timeout) {
                                observedTimeout = timeout;
                                break;
                            }
                        }
                        assertThat(observedTimeout)
                            .isNotNull()
                            .hasMessageContaining("Timed out writing IPC frame");
                    }
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0441")
    @Test
    @DisplayName("DaemonIpcServer drops excess connections above 64 slots and survives malformed JSON frames")
    void dropsExcessConnectionsBeyondSlotCapAndSurvivesMalformedJson(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("cap-and-malformed");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("ipc-cap-");

        try (DaemonIpcServer server = new DaemonIpcServer(
            stateDir, json, fs, exec,
            req -> Map.of("ok", true, "cmd", req.path("command").asString("")),
            250L
        )) {
            JsonNode ep = json.readTree(Files.readString(server.endpointFile(), StandardCharsets.UTF_8));
            boolean isUnix = "unix".equals(ep.path("transport").asString(""));
            SocketAddress addr = isUnix
                ? UnixDomainSocketAddress.of(Path.of(ep.path("path").asString("")))
                : new InetSocketAddress("127.0.0.1", ep.path("port").asInt());

            List<SocketChannel> held = new ArrayList<>(64);
            List<SocketChannel> overflow = new ArrayList<>(8);
            try {
                for (int i = 0; i < 64; i++) {
                    held.add(openConnected(isUnix, addr));
                }
                // Wait until at least one overflow socket is actively rejected/closed by the 64-slot cap.
                boolean sawOverflowClosed = false;
                for (int i = 0; i < 8; i++) {
                    SocketChannel extra = openConnected(isUnix, addr);
                    overflow.add(extra);
                    if (awaitClosedByPeer(extra, 1_500L)) {
                        sawOverflowClosed = true;
                    }
                }
                assertThat(sawOverflowClosed).as("at least one overflow connection beyond 64 slots must be closed by server").isTrue();

                // Wait for the 250ms read timeout to reap idle held connections via deterministic polling.
                DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);
                Optional<JsonNode> reply = awaitIpcReply(client, "health", 3_000L);
                assertThat(reply).isPresent();
                assertThat(reply.orElseThrow().path("ok").asBoolean()).isTrue();
                assertThat(reply.orElseThrow().path("cmd").asString()).isEqualTo("health");

                // Send a valid length-prefixed frame containing malformed JSON; server must drop cleanly and stay healthy.
                try (SocketChannel malformed = openConnected(isUnix, addr)) {
                    DaemonIpcServer.writeFrame(malformed, "{not-valid-json".getBytes(StandardCharsets.UTF_8), 1_000L);
                    assertThat(awaitClosedByPeer(malformed, 1_500L)).isTrue();
                }

                Optional<JsonNode> afterMalformed = client.send("health", Map.of());
                assertThat(afterMalformed).isPresent();
                assertThat(afterMalformed.orElseThrow().path("ok").asBoolean()).isTrue();
            } finally {
                closeAllQuietly(overflow);
                closeAllQuietly(held);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0442")
    @Test
    @DisplayName("DaemonIpcServer replaces stale regular d.sock file and fails closed without loopback fallback when d.sock is a directory")
    void handlesStaleRegularSocketAndDirectoryFallbackUnderShortPath(@TempDir Path dir) throws Exception {
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("ipc-unix-");

        // Case 1: Pre-existing stale regular file at d.sock is removed before binding AF_UNIX.
        Path staleDir = createShortTempDir("st");
        try {
            Path staleSock = staleDir.resolve("d.sock");
            Files.writeString(staleSock, "stale-socket-placeholder", StandardCharsets.UTF_8);
            boolean fitsUnix = staleSock.toString().getBytes(StandardCharsets.UTF_8).length <= DaemonIpcServer.MAX_AF_UNIX_PATH_UTF8_BYTES;

            try (DaemonIpcServer server = new DaemonIpcServer(staleDir, json, fs, exec, _ -> Map.of("ok", true, "staleReplaced", true))) {
                if (fitsUnix) {
                    assertThat(server.transport()).isEqualTo("unix");
                } else {
                    assertThat(server.transport()).isEqualTo("loopback");
                }
                JsonNode reply = new DaemonIpcClient(staleDir, json, fs).send("ping", Map.of()).orElseThrow();
                assertThat(reply.path("ok").asBoolean()).isTrue();
                assertThat(reply.path("staleReplaced").asBoolean()).isTrue();
            }
        } finally {
            deleteRecursivelyQuietly(staleDir);
        }

        // Case 2: Hostile directory occupying d.sock is never deleted and fails closed (no loopback fallback when path fits AF_UNIX).
        Path blockedDir = createShortTempDir("bk");
        try {
            Path hostileSockDir = Files.createDirectory(blockedDir.resolve("d.sock"));
            boolean fitsUnix = hostileSockDir.toString().getBytes(StandardCharsets.UTF_8).length <= DaemonIpcServer.MAX_AF_UNIX_PATH_UTF8_BYTES;
            if (fitsUnix) {
                assertThatThrownBy(() -> new DaemonIpcServer(blockedDir, json, fs, exec, _ -> Map.of("ok", true)))
                    .isInstanceOf(SecurityException.class);
                assertThat(Files.isDirectory(hostileSockDir)).isTrue();
            } else {
                try (DaemonIpcServer server = new DaemonIpcServer(blockedDir, json, fs, exec, _ -> Map.of("ok", true, "fallback", true))) {
                    assertThat(server.transport()).isEqualTo("loopback");
                    assertThat(Files.isDirectory(hostileSockDir)).isTrue();
                }
            }
        } finally {
            deleteRecursivelyQuietly(blockedDir);
        }

        // Case 3: INVALID_REQUEST reply sanitizes Bearer secrets from IllegalArgumentException messages.
        Path sanitizeDir = dir.resolve("sanitize-err");
        try (DaemonIpcServer _ = new DaemonIpcServer(
            sanitizeDir, json, fs, exec,
            _ -> { throw new IllegalArgumentException("bad input Authorization: Bearer SECRET_IPC_LEAK_99"); }
        )) {
            JsonNode reply = new DaemonIpcClient(sanitizeDir, json, fs).send("ping", Map.of()).orElseThrow();
            assertThat(reply.path("ok").asBoolean()).isFalse();
            assertThat(reply.path("error").asString()).isEqualTo("INVALID_REQUEST");
            assertThat(reply.path("message").asString())
                .doesNotContain("SECRET_IPC_LEAK_99");
        }

        // Case 4: closeAll refuses symlink/junction without deleting victim file.
        Path victimDir = Files.createDirectories(dir.resolve("closeall-victim-dir"));
        Path victimFile = Files.writeString(victimDir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
        Path linkEp = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            dir.resolve("closeall-link-ep"), victimDir
        );
        try {
            assertThatThrownBy(() -> DaemonIpcServer.closeAll(() -> { }, linkEp, null))
                .isInstanceOf(IOException.class);
            assertThat(Files.exists(victimFile)).isTrue();
        } finally {
            Files.deleteIfExists(linkEp);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0443")
    @Test
    @DisplayName("DaemonIpcServer.close() propagates endpoint cleanup IOException while still closing the listener")
    void closePropagatesEndpointCleanupFailureWhileClosingListener(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("close-error-state");
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("ipc-close-");

        DaemonIpcServer server = new DaemonIpcServer(stateDir, json, fs, exec, _ -> Map.of("ok", true));
        Path ep = server.endpointFile();
        Path nested = ep.resolve("blocker");
        try {
            Files.deleteIfExists(ep);
            Files.createDirectories(nested);

            assertThatThrownBy(server::close)
                .isInstanceOf(IOException.class);
            assertThat(new DaemonIpcClient(stateDir, json, fs).send("status", Map.of())).isEmpty();
        } finally {
            Files.deleteIfExists(nested);
            Files.deleteIfExists(ep);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0444")
    @Test
    @DisplayName("awaitAcceptBackoff returns true on timeout, false on shutdown signal, and restores interrupt; closeQuietly handles close IOException")
    void backoffAndCloseQuietlyHandleShutdownInterruptAndCloseFailure() {
        CountDownLatch openLatch = new CountDownLatch(1);
        assertThat(DaemonIpcServer.awaitAcceptBackoff(openLatch, 1L)).isTrue();

        openLatch.countDown();
        assertThat(DaemonIpcServer.awaitAcceptBackoff(openLatch, 1_000L)).isFalse();

        CountDownLatch interruptLatch = new CountDownLatch(1);
        Thread.currentThread().interrupt();
        try {
            assertThat(DaemonIpcServer.awaitAcceptBackoff(interruptLatch, 1_000L)).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            boolean _ = Thread.interrupted();
        }

        java.util.concurrent.atomic.AtomicInteger closeAttempts = new java.util.concurrent.atomic.AtomicInteger();
        java.nio.channels.Channel failing = new java.nio.channels.Channel() {
            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() throws IOException {
                closeAttempts.incrementAndGet();
                throw new IOException("channel close failure");
            }
        };
        org.assertj.core.api.Assertions.assertThatCode(() -> {
            DaemonIpcServer.closeQuietly(failing);
            DaemonIpcServer.closeQuietly(null);
        }).doesNotThrowAnyException();
        assertThat(closeAttempts.get()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0445")
    @Test
    @DisplayName("closeAll attaches secondary delete failures via addSuppressed when server channel and socket paths fail together")
    void closeAllPreservesAllSuppressedFailures(@TempDir Path dir) throws IOException {
        Path nonEmptyEndpointDir = Files.createDirectories(dir.resolve("ep-dir"));
        Files.writeString(nonEmptyEndpointDir.resolve("keep"), "x");
        Path nonEmptySockDir = Files.createDirectories(dir.resolve("sock-dir"));
        Files.writeString(nonEmptySockDir.resolve("keep"), "y");
        IOException channelFailure = new IOException("channel-close-failed");

        assertThatThrownBy(() -> DaemonIpcServer.closeAll(
            () -> { throw channelFailure; },
            nonEmptyEndpointDir,
            nonEmptySockDir
        ))
            .isSameAs(channelFailure)
            .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(2));

        assertThatThrownBy(() -> DaemonIpcServer.closeAll(
            () -> { },
            dir.resolve("missing-ep"),
            nonEmptySockDir
        )).isInstanceOf(IOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0446")
    @Test
    @DisplayName("DaemonIpcClient logs sanitized WARN without path or secrets when daemon.endpoint is a directory or link")
    void ipcClientWarnsWhenEndpointMetadataIsNotRegularFile(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("ipc-link-ep");
        fs.ensureOwnerDirectory(stateDir);
        Path ep = stateDir.resolve("daemon.endpoint");
        DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);

        ch.qos.logback.classic.Logger clientLogger =
            (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DaemonIpcClient.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
            new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        clientLogger.addAppender(appender);
        try {
            // Missing endpoint stays silent.
            assertThat(client.send("status", Map.of())).isEmpty();
            assertThat(appender.list).isEmpty();

            // Directory or junction/symlink at daemon.endpoint logs sanitized WARN without path.
            Path victimDir = Files.createDirectories(dir.resolve("victim-secret-dir"));
            Files.writeString(victimDir.resolve("secret.txt"), "SECRET_ENDPOINT_VALUE", StandardCharsets.UTF_8);
            Path linkEp = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(ep, victimDir);
            try {
                assertThat(client.send("status", Map.of())).isEmpty();
                assertThat(appender.list).anyMatch(event ->
                    event.getLevel() == ch.qos.logback.classic.Level.WARN
                        && event.getFormattedMessage().contains("not a regular file")
                        && !event.getFormattedMessage().contains("victim-secret-dir")
                        && !event.getFormattedMessage().contains("SECRET_ENDPOINT_VALUE")
                );
            } finally {
                Files.deleteIfExists(linkEp);
            }
        } finally {
            clientLogger.detachAppender(appender);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0447")
    @Test
    @DisplayName("DaemonIpcClient refuses blank unix paths, directories at socket path, and out-of-range loopback ports")
    void ipcClientRejectsMalformedUnixAndLoopbackEndpoints(@TempDir Path dir) throws IOException {
        Path stateDir = dir.resolve("ipc-bad-ep");
        fs.ensureOwnerDirectory(stateDir);
        Path ep = stateDir.resolve("daemon.endpoint");
        DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);

        fs.writeAtomicFsync(ep, "{\"schemaVersion\":1,\"transport\":\"unix\",\"path\":\"   \",\"nonce\":\"abc\"}\n");
        assertThat(client.send("status", Map.of())).isEmpty();

        Path dirAsSock = Files.createDirectories(stateDir.resolve("dir.sock"));
        fs.writeAtomicFsync(ep, "{\"schemaVersion\":1,\"transport\":\"unix\",\"path\":" + json.writeValueAsString(dirAsSock.toString()) + ",\"nonce\":\"abc\"}\n");
        assertThat(client.send("status", Map.of())).isEmpty();

        fs.writeAtomicFsync(ep, "{\"schemaVersion\":1,\"transport\":\"loopback\",\"port\":0,\"nonce\":\"abc\"}\n");
        assertThat(client.send("status", Map.of())).isEmpty();

        fs.writeAtomicFsync(ep, "{\"schemaVersion\":1,\"transport\":\"loopback\",\"port\":70000,\"nonce\":\"abc\"}\n");
        assertThat(client.send("status", Map.of())).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0448")
    @Test
    @DisplayName("DaemonIpcServer drops malformed JSON frames cleanly and awaitAcceptBackoff honors shutdown, timeout, and interrupt")
    void malformedJsonFrameAndAcceptBackoffBoundaries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("ipc-malformed-json");
        fs.ensureOwnerDirectory(stateDir);
        SimpleAsyncTaskExecutor exec = newVirtualExecutor("ipc-json-");
        try (DaemonIpcServer server = new DaemonIpcServer(stateDir, json, fs, exec, _ -> Map.of("ok", true, "pong", true))) {
            JsonNode ep = json.readTree(Files.readString(server.endpointFile(), StandardCharsets.UTF_8));
            boolean isUnix = "unix".equals(ep.path("transport").asString(""));
            SocketAddress addr = isUnix
                ? UnixDomainSocketAddress.of(Path.of(ep.path("path").asString("")))
                : new InetSocketAddress(InetAddress.getLoopbackAddress(), ep.path("port").asInt());

            try (SocketChannel bad = openConnected(isUnix, addr)) {
                DaemonIpcServer.writeFrame(bad, "{malformed-json".getBytes(StandardCharsets.UTF_8), 2_000L);
                assertThatThrownBy(() -> DaemonIpcServer.readFrame(bad, 2_000L))
                    .isInstanceOf(IOException.class);
            }

            DaemonIpcClient client = new DaemonIpcClient(stateDir, json, fs);
            var reply = client.send("ping", Map.of());
            assertThat(reply).isPresent();
            assertThat(reply.get().path("pong").asBoolean(false)).isTrue();
        }

        // awaitAcceptBackoff: signaled latch returns false, unsignaled latch times out and returns true, interrupt returns false and preserves flag.
        CountDownLatch signaled = new CountDownLatch(1);
        signaled.countDown();
        assertThat(DaemonIpcServer.awaitAcceptBackoff(signaled, 50L)).isFalse();
        assertThat(DaemonIpcServer.awaitAcceptBackoff(new CountDownLatch(1), 1L)).isTrue();

        Thread.currentThread().interrupt();
        try {
            assertThat(DaemonIpcServer.awaitAcceptBackoff(new CountDownLatch(1), 50L)).isFalse();
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            boolean _ = Thread.interrupted();
        }
    }

    private static SocketChannel openConnected(boolean isUnix, SocketAddress addr) throws IOException {
        SocketChannel sc = isUnix ? SocketChannel.open(StandardProtocolFamily.UNIX) : SocketChannel.open();
        sc.connect(addr);
        return sc;
    }

    private static void closeAllQuietly(List<SocketChannel> channels) {
        for (SocketChannel sc : channels) {
            try {
                sc.close();
            } catch (IOException ex) {
                LOG.debug("Ignoring test socket close failure during cleanup", ex);
            }
        }
    }

    private static boolean awaitClosedByPeer(SocketChannel channel, long timeoutMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        ByteBuffer probe = ByteBuffer.allocate(1);
        channel.configureBlocking(false);
        try {
            while (System.nanoTime() < deadline) {
                try {
                    int n = channel.read(probe);
                    if (n < 0) {
                        return true;
                    }
                } catch (IOException ex) {
                    return true;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10L));
            }
            return false;
        } finally {
            if (channel.isOpen()) {
                channel.configureBlocking(true);
            }
        }
    }

    private static Optional<JsonNode> awaitIpcReply(DaemonIpcClient client, String cmd, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            Optional<JsonNode> reply = client.send(cmd, Map.of());
            if (reply.isPresent()) {
                return reply;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25L));
        }
        return Optional.empty();
    }

    private static Path createShortTempDir(String prefix) throws IOException {
        return Files.createTempDirectory(prefix);
    }

    private static void deleteRecursivelyQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ex) {
                    LOG.debug("Ignoring test temp entry delete failure for {}", p, ex);
                }
            });
        } catch (IOException ex) {
            LOG.debug("Ignoring test temp directory walk failure for {}", root, ex);
        }
    }
}
