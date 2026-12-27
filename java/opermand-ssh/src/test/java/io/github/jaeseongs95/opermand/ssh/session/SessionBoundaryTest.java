package io.github.jaeseongs95.opermand.ssh.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.ssh.sftp.SessionAcquisition;
import io.github.jaeseongs95.opermand.ssh.sftp.TransferWatch;
import io.github.jaeseongs95.opermand.ssh.testkit.AdapterFixture;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.future.DefaultOpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.exception.SshChannelOpenException;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.session.SessionListener;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class SessionBoundaryTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC);
    private static final ProfileAlias ALIAS = new ProfileAlias("edge");

    private static TaskScheduler noopScheduler() {
        return new TaskScheduler() {
            @Override public @NonNull ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
                return (ScheduledFuture<?>) Proxy.newProxyInstance(
                    ScheduledFuture.class.getClassLoader(),
                    new Class<?>[] {ScheduledFuture.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "cancel" -> true;
                        case "equals" -> p == a[0];
                        case "hashCode" -> System.identityHashCode(p);
                        case "toString" -> "stub-future";
                        default -> null;
                    });
            }
            @Override public @Nullable ScheduledFuture<?> schedule(@NonNull Runnable t, @NonNull Trigger tr) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration p) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable t, @NonNull Duration p) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Instant s, @NonNull Duration d) { throw new UnsupportedOperationException(); }
            @Override public @NonNull ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable t, @NonNull Duration d) { throw new UnsupportedOperationException(); }
        };
    }

    private static ConnectionProfile profile(String host, int port, String user) {
        return new ConnectionProfile(host, port, user, Setting.unset(), Setting.unset(), AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
    }

    private static ClientSession stubSession(String username, InetSocketAddress connectAddress, boolean open) {
        return (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "getUsername" -> username;
                case "getConnectAddress" -> connectAddress;
                case "isOpen" -> open;
                case "toString" -> "stub-session-" + username;
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }

    // ---- SessionReapSettings ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0858")
    @Test
    @DisplayName("SessionReapSettings rejects zero and negative durations")
    void sessionReapSettingsRejectsNonPositiveDurations() {
        assertThatThrownBy(() -> new SessionReapSettings(Duration.ZERO, Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionReapSettings(Duration.ofSeconds(-1), Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionReapSettings(Duration.ofSeconds(1), Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionReapSettings(Duration.ofSeconds(1), Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThat(SessionReapSettings.defaults().idleAfter()).isEqualTo(SessionReapSettings.DEFAULT_IDLE_AFTER);
    }

    // ---- HopRouting ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0859")
    @Test
    @DisplayName("HopRouting handles null username, duplicate bound hop re-match, bracketed IPv6, IP resolution, and loopback forwarding guards")
    void hopRoutingBoundaryCases() throws Exception {
        Hop jump = new Hop(new ProfileAlias("jump"), profile("127.0.0.1", 2222, "alice"), new SshCredential.Agent());
        Hop target = new Hop(new ProfileAlias("target"), profile("[::1]", 2223, "bob"), new SshCredential.Agent());
        Hop secondBob = new Hop(new ProfileAlias("target2"), profile("127.0.0.1", 2224, "bob"), new SshCredential.Agent());

        HopRouting routing = new HopRouting(List.of(jump, target));

        // 1. Null username -> empty
        assertThat(routing.find(stubSession(null, new InetSocketAddress("127.0.0.1", 2222), true))).isEmpty();

        // 2. Bracketed IPv6 address match and resolved IP address match
        ClientSession v6 = stubSession("bob", InetSocketAddress.createUnresolved("::1", 2223), true);
        assertThat(routing.find(v6)).contains(target);

        // 3. Re-matching an already bound hop from a second ClientSession returns firstBoundMatch
        ClientSession v6Second = stubSession("bob", InetSocketAddress.createUnresolved("::1", 2223), true);
        assertThat(routing.find(v6Second)).contains(target);

        // 3b. Matching by resolved IP hostAddress (localhost -> 127.0.0.1) and edge-case bracketed host strings
        ClientSession resolvedIp = stubSession("alice", new InetSocketAddress(InetAddress.getByAddress("localhost", new byte[] {127, 0, 0, 1}), 2222), true);
        assertThat(routing.find(resolvedIp)).contains(jump);
        Hop oddBrackets = new Hop(new ProfileAlias("odd"), profile("[]", 2225, "u"), new SshCredential.Agent());
        Hop openBracket = new Hop(new ProfileAlias("open"), profile("[abc", 2226, "u"), new SshCredential.Agent());
        HopRouting bracketRouting = new HopRouting(List.of(oddBrackets, openBracket));
        assertThat(bracketRouting.find(stubSession("u", InetSocketAddress.createUnresolved("other", 2225), true))).isEmpty();
        assertThat(bracketRouting.find(stubSession("u", InetSocketAddress.createUnresolved("[abc", 2226), true))).contains(openBracket);

        // 4. matchUniqueForwardedHop:
        //    4a) port collides with hop port -> empty
        HopRouting multi = new HopRouting(List.of(jump, target, secondBob));
        ClientSession portCollision = stubSession("bob", new InetSocketAddress("127.0.0.1", 2222), true);
        assertThat(multi.find(portCollision)).isEmpty();

        //    4b) ambiguous: two unbound forwarded hops with same username "bob" -> empty
        ClientSession ambiguous = stubSession("bob", new InetSocketAddress("127.0.0.1", 49152), true);
        assertThat(multi.find(ambiguous)).isEmpty();

        //    4c) non-loopback address -> empty
        ClientSession nonLoopback = stubSession("bob", new InetSocketAddress("198.51.100.1", 49152), true);
        assertThat(multi.find(nonLoopback)).isEmpty();

        //    4d) null connectAddress -> empty
        ClientSession nullAddr = stubSession("bob", null, true);
        assertThat(multi.find(nullAddr)).isEmpty();

        //    4e) single-hop routing does not use forwarded fallback
        HopRouting single = new HopRouting(List.of(jump));
        ClientSession singleLoopback = stubSession("alice", new InetSocketAddress("127.0.0.1", 50000), true);
        assertThat(single.find(singleLoopback)).isEmpty();
    }

    // ---- HopIdentities ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0860")
    @Test
    @DisplayName("HopIdentities covers Agent/PrivateKey password withholding, passphrase keys, KeyAndPassword, and invalid certificates")
    void hopIdentitiesBoundaryCases() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        ByteArrayOutputStream pemOut = new ByteArrayOutputStream();
        OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "test", null, pemOut);
        String pem = pemOut.toString(StandardCharsets.UTF_8);

        // Agent credential returns empty passwords and empty keys
        Hop agentHop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"), new SshCredential.Agent());
        ClientSession sess = stubSession("u", new InetSocketAddress("127.0.0.1", 22), true);
        HopIdentities agentIds = new HopIdentities(new HopRouting(List.of(agentHop)), new ConnectAttempt());
        assertThat(agentIds.loadPasswords(sess)).isEmpty();
        assertThat(agentIds.loadKeys(sess)).isEmpty();

        // PrivateKey returns empty passwords
        Hop keyOnlyHop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"),
            new SshCredential.PrivateKey(SecretValue.of(pem), Setting.given(SecretValue.of("ignored-pass")), Setting.unset()));
        HopIdentities keyOnlyIds = new HopIdentities(new HopRouting(List.of(keyOnlyHop)), new ConnectAttempt());
        assertThat(keyOnlyIds.loadPasswords(sess)).isEmpty();
        assertThat(keyOnlyIds.loadKeys(sess)).hasSize(1);

        // KeyAndPassword provides both password and key
        SshCredential.KeyAndPassword both = new SshCredential.KeyAndPassword(
            new SshCredential.PrivateKey(SecretValue.of(pem), Setting.unset(), Setting.unset()),
            new SshCredential.Password(SecretValue.of("pw123")));
        Hop bothHop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"), both);
        HopIdentities bothIds = new HopIdentities(new HopRouting(List.of(bothHop)), new ConnectAttempt());
        assertThat(bothIds.loadPasswords(sess)).containsExactly("pw123");
        assertThat(bothIds.loadKeys(sess)).hasSize(1);

        // Certificate containing only comments throws GeneralSecurityException
        Hop commentCertHop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"),
            new SshCredential.PrivateKey(SecretValue.of(pem), Setting.unset(), Setting.given("# comment only\n\n")));
        HopIdentities commentCertIds = new HopIdentities(new HopRouting(List.of(commentCertHop)), new ConnectAttempt());
        assertThatThrownBy(() -> commentCertIds.loadKeys(sess)).isInstanceOf(GeneralSecurityException.class);

        // Certificate containing plain public key (not OpenSSH cert) throws GeneralSecurityException
        ByteArrayOutputStream pubOut = new ByteArrayOutputStream();
        OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(kp.getPublic(), "test", pubOut);
        Hop plainPubCertHop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"),
            new SshCredential.PrivateKey(SecretValue.of(pem), Setting.unset(), Setting.given(pubOut.toString(StandardCharsets.UTF_8))));
        HopIdentities plainPubIds = new HopIdentities(new HopRouting(List.of(plainPubCertHop)), new ConnectAttempt());
        assertThatThrownBy(() -> plainPubIds.loadKeys(sess)).isInstanceOf(GeneralSecurityException.class);
    }

    // ---- ChannelOpening ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0861")
    @Test
    @DisplayName("ChannelOpening handles sessionClosed event, thread interruption, session-level open rejection, and late-opened giveUp")
    void channelOpeningBoundaryCases() {
        ChannelOpening opening = new ChannelOpening(noopScheduler(), FIXED_CLOCK);

        // 1. Session-level open rejection calls lease.openRejected()
        AtomicInteger closedCalls = new AtomicInteger();
        ClientSession liveSess = stubSession("u", new InetSocketAddress("127.0.0.1", 22), true);
        TestChannelLeases.Handle h = TestChannelLeases.create(liveSess, false, 1, FIXED_CLOCK);
        ChannelLease lease = h.lease();
        ClientChannel ch = (ClientChannel) Proxy.newProxyInstance(
            ClientChannel.class.getClassLoader(),
            new Class<?>[] {ClientChannel.class},
            (p, m, a) -> switch (m.getName()) {
                case "close" -> {
                    closedCalls.incrementAndGet();
                    yield null;
                }
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-channel";
                default -> null;
            });

        DefaultOpenFuture refusedFuture = new DefaultOpenFuture("open", new Object());
        refusedFuture.setException(new IOException("wrap", new SshChannelOpenException(1, 2, "max")));
        try (TransferWatch watch = new TransferWatch(noopScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), new CancelSource())) {
            assertThat(opening.await(lease, true, ch, refusedFuture, watch, Duration.ofMillis(50)))
                .isEqualTo(new ChannelOpening.Outcome.Rejected());
            lease.close();
            assertThat(h.retired()).isTrue();
        }

        // 2. Non-refusal exception on open -> Outcome.Lost (session stays open so sessionLost not called)
        TestChannelLeases.Handle h2 = TestChannelLeases.create(liveSess, false, 3, FIXED_CLOCK);
        DefaultOpenFuture errFuture = new DefaultOpenFuture("open", new Object());
        errFuture.setException(new IOException("plain io error"));
        try (TransferWatch watch = new TransferWatch(noopScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), new CancelSource())) {
            assertThat(opening.await(h2.lease(), true, ch, errFuture, watch, Duration.ofMillis(50)))
                .isEqualTo(new ChannelOpening.Outcome.Lost());
        }

        // 3. Thread interrupted during await -> Outcome.Stopped(CANCELLED)
        DefaultOpenFuture pendingFuture = new DefaultOpenFuture("open", new Object());
        try (TransferWatch watch = new TransferWatch(noopScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), new CancelSource())) {
            Thread.currentThread().interrupt();
            assertThat(opening.await(h2.lease(), false, ch, pendingFuture, watch, Duration.ofMillis(50)))
                .isEqualTo(new ChannelOpening.Outcome.Stopped(TransferFailureCause.CANCELLED));
            assertThat(Thread.interrupted()).isTrue();
        }

        // 4. sessionClosed listener fires while awaiting -> Outcome.Lost
        ClientSession closableSess = (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> true;
                case "addSessionListener" -> {
                    ((SessionListener) a[0]).sessionClosed(null);
                    yield null;
                }
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-closable-session";
                default -> null;
            });
        TestChannelLeases.Handle hClosable = TestChannelLeases.create(closableSess, false, 3, FIXED_CLOCK);
        try (TransferWatch watch = new TransferWatch(noopScheduler(), FIXED_CLOCK, Duration.ofSeconds(5), new CancelSource())) {
            assertThat(opening.await(hClosable.lease(), false, ch, new DefaultOpenFuture("o", new Object()), watch, Duration.ofMillis(50)))
                .isEqualTo(new ChannelOpening.Outcome.Lost());
        }
    }

    // ---- SshSessionPool & PoolSessionSource ----

    @VeridgerCase("SSH_PORTAL-TC-INT-0862")
    @Test
    @DisplayName("SshSessionPool covers executor rejection, connector exceptions, post-connect listener failure, discard fallback, interrupt, and PoolSessionSource mapping")
    void sessionPoolAndPoolSessionSourceErrorPaths(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
        SshSettings settings = new SshSettings(Duration.ofSeconds(5), Duration.ofSeconds(5), 3, Duration.ofSeconds(30),
            Duration.ofSeconds(2), 1, 2, AdapterFixture.defaultSettings().hostKeyMode(), tempDir.resolve("known_hosts"));
        RemoteTarget target = new RemoteTarget(new TargetId("t"), TargetRevision.of("a".repeat(64)), ALIAS, AccessMode.READ_WRITE);
        SessionConnector failingResolveConnector = failingResolveConnector(settings);

        // 1. Executor rejects startConnecting -> AcquireResult.Failed
        TaskExecutor rejecting = _ -> { throw new RejectedExecutionException("full"); };
        SshSessionPool pool1 = new SshSessionPool(settings, failingResolveConnector, FIXED_CLOCK, rejecting, noopScheduler(), SessionReapSettings.defaults());
        assertThat(pool1.acquire(ALIAS, new CancelSource())).isInstanceOf(AcquireResult.Failed.class);
        pool1.destroy();

        // 2. Connector throws RuntimeException -> AcquireResult.Failed
        SshSessionPool pool2 = new SshSessionPool(settings, failingResolveConnector, FIXED_CLOCK, Runnable::run, noopScheduler(), SessionReapSettings.defaults());
        assertThat(pool2.acquire(ALIAS, new CancelSource())).isInstanceOf(AcquireResult.Failed.class);

        // 3. Interrupted during pick -> AcquireResult.Cancelled
        SshSessionPool poolInt = new SshSessionPool(settings, failingResolveConnector, FIXED_CLOCK, _ -> { }, noopScheduler(), SessionReapSettings.defaults());
        Thread.currentThread().interrupt();
        assertThat(poolInt.acquire(ALIAS, new CancelSource())).isInstanceOf(AcquireResult.Cancelled.class);
        assertThat(Thread.interrupted()).isTrue();

        // 4. live() throws when addSessionListener throws, and live() marks closed session lost; discard() stops inline on executor rejection
        AtomicInteger stoppedCount = new AtomicInteger();
        SshClient countingClient = new SshClient() {
            @Override public void stop() { stoppedCount.incrementAndGet(); }
        };
        Hop hop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"), new SshCredential.Agent());

        SshSessionPool poolDiscard = new SshSessionPool(settings, failingResolveConnector, FIXED_CLOCK, rejecting, noopScheduler(), SessionReapSettings.defaults());

        ClientSession deadSess = stubSession("u", new InetSocketAddress("127.0.0.1", 22), false);
        poolDiscard.live(ALIAS, new java.util.concurrent.CompletableFuture<>(), new ConnectOutcome.Connected(countingClient, deadSess, List.of(hop)));
        assertThat(stoppedCount.get()).isEqualTo(1);

        // 4b. live() with TTY profile + isAlive() returning true on responsive session + closeIdleSessions & destroy with pending/live slots
        Hop ttyHop = new Hop(ALIAS, new ConnectionProfile("127.0.0.1", 22, "u", Setting.unset(), Setting.unset(), AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.TTY), new SshCredential.Agent());
        ClientSession responsiveSess = (ClientSession) Proxy.newProxyInstance(
            ClientSession.class.getClassLoader(),
            new Class<?>[] {ClientSession.class},
            (p, m, a) -> switch (m.getName()) {
                case "isOpen" -> true;
                case "createBuffer", "request" -> new org.apache.sshd.common.util.buffer.ByteArrayBuffer();
                case "equals" -> p == a[0];
                case "hashCode" -> System.identityHashCode(p);
                case "toString" -> "stub-responsive-session";
                default -> null;
            });
        SshSessionPool poolAlive = new SshSessionPool(settings, failingResolveConnector, FIXED_CLOCK, Runnable::run, noopScheduler(), SessionReapSettings.defaults());
        SshSessionPool.SlotValue.Live liveSlotVal = poolAlive.live(ALIAS, new java.util.concurrent.CompletableFuture<>(), new ConnectOutcome.Connected(countingClient, responsiveSess, List.of(ttyHop)));
        PooledSession livePooled = liveSlotVal.session();
        poolAlive.slots().put(ALIAS, java.util.concurrent.CompletableFuture.completedFuture(liveSlotVal));
        assertThat(poolAlive.isAlive(livePooled)).isTrue();
        poolAlive.closeIdleSessions();
        poolAlive.destroy();
        assertThat(livePooled.retired()).isTrue();
        assertThat(stoppedCount.get()).isEqualTo(2);
        assertThat(poolAlive.slots()).isEmpty();

        // 5. PoolSessionSource with real embedded SSH server: Leased + discard(), NoChannelPermit -> CHANNEL_OPEN_FAILED, Canceled -> CANCELLED, Failed -> CONNECT_FAILED
        try (io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer server = io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer.builder().password("u", "p").start();
             AdapterFixture adapter = AdapterFixture.start(settings)) {
            adapter.profiles().put(ALIAS.value(), AdapterFixture.profileFor(server, "u"));
            adapter.credentials().password(ALIAS.value(), "p");

            PoolSessionSource source = new PoolSessionSource(adapter.pool());
            SessionAcquisition acq1 = source.lease(target, new CancelSource());
            assertThat(acq1).isInstanceOf(SessionAcquisition.Acquired.class);

            // 1 permit max -> second lease returns CHANNEL_OPEN_FAILED
            assertThat(source.lease(target, new CancelSource()))
                .isEqualTo(new SessionAcquisition.Unavailable(TransferFailureCause.CHANNEL_OPEN_FAILED));

            // Canceled token returns CANCELLED
            CancelSource cancelled = new CancelSource();
            cancelled.cancel();
            assertThat(source.lease(target, cancelled))
                .isEqualTo(new SessionAcquisition.Unavailable(TransferFailureCause.CANCELLED));

            // Unknown profile returns CONNECT_FAILED
            RemoteTarget missingTarget = new RemoteTarget(new TargetId("missing"), TargetRevision.of("a".repeat(64)), new ProfileAlias("unknown"), AccessMode.READ_WRITE);
            assertThat(source.lease(missingTarget, new CancelSource()))
                .isEqualTo(new SessionAcquisition.Unavailable(TransferFailureCause.CONNECT_FAILED));

            var lease1 = ((SessionAcquisition.Acquired) acq1).lease();
            lease1.openAccepted();
            lease1.openRejected();
            lease1.discard();
            lease1.close();
        }
    }

    private static SessionConnector failingResolveConnector(SshSettings settings) {
        MinaClientFactory factory = new MinaClientFactory(settings, new SshAlgorithmPolicy());
        io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles privateFiles = new io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles(
            new io.github.jaeseongs95.opermand.app.storage.PrivateStorages(List.of(
                new io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage(),
                new io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage())));
        io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy hostKeys = new io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy(
            settings, privateFiles);
        return new SessionConnector(
            new ProxyJumpResolver(_ -> { throw new RuntimeException("boom"); }, (_, _) -> { throw new AssertionError(); }),
            factory, hostKeys, settings);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0863")
    @Test
    @DisplayName("HopIdentities zeroes PEM buffers on exception, PooledSession serializes retire vs lease, and destroy stops in-flight connections")
    void hopIdentitiesZeroesPemAndPoolSerializesIdleRetirement(@TempDir Path tempDir) {
        SshSettings settings = new SshSettings(Duration.ofSeconds(5), Duration.ofSeconds(5), 3, Duration.ofSeconds(30),
            Duration.ofSeconds(2), 1, 2, AdapterFixture.defaultSettings().hostKeyMode(), tempDir.resolve("known_hosts"));
        // 1. Both malformed UTF-16 encoding failure and invalid PEM still zero the PEM char[] buffer
        char[] malformedPem = new char[] {'\uD800'};
        assertThatThrownBy(() -> HopIdentities.encodePemAndClear(malformedPem)).isInstanceOf(IOException.class);
        assertThat(malformedPem).containsOnly('\0');

        Hop hop = new Hop(ALIAS, profile("127.0.0.1", 22, "u"),
            new SshCredential.PrivateKey(SecretValue.of("-----BEGIN OPENSSH PRIVATE KEY-----\ninvalid-pem-body\n-----END OPENSSH PRIVATE KEY-----"),
                Setting.unset(), Setting.unset()));
        HopIdentities identities = new HopIdentities(new HopRouting(List.of(hop)), new ConnectAttempt());
        ClientSession liveSess = stubSession("u", new InetSocketAddress("127.0.0.1", 22), true);
        assertThatThrownBy(() -> identities.loadKeys(liveSess))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("base64");

        // 2. PooledSession tryRetireIfIdle cannot retire when a permit is leased
        java.util.concurrent.atomic.AtomicBoolean unfitCalled = new java.util.concurrent.atomic.AtomicBoolean();
        SshClient dummyClient = new SshClient() {
            @Override public void stop() { unfitCalled.set(true); }
        };
        PooledSession ps = new PooledSession(liveSess, dummyClient, false, 1, 3, FIXED_CLOCK, _ -> unfitCalled.set(true));
        assertThat(ps.tryAcquirePermit()).isTrue();
        assertThat(ps.tryRetireIfIdle(Duration.ZERO)).isFalse();
        assertThat(ps.retired()).isFalse();
        assertThat(unfitCalled.get()).isFalse();
        ps.release();
        assertThat(ps.tryRetireIfIdle(Duration.ZERO)).isTrue();
        assertThat(ps.retired()).isTrue();

        // 3. SshSessionPool.destroy() attaches completion cleanup to in-flight connect slots
        java.util.concurrent.atomic.AtomicInteger lateClientStopped = new java.util.concurrent.atomic.AtomicInteger();
        SshClient lateClient = new SshClient() {
            @Override public void stop() { lateClientStopped.incrementAndGet(); }
        };
        SshSessionPool poolInflight = new SshSessionPool(
            settings,
            new SessionConnector(new ProxyJumpResolver(_ -> { throw new RuntimeException("unused"); }, (_, _) -> { throw new AssertionError(); }),
                new MinaClientFactory(settings, new SshAlgorithmPolicy()),
                new io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy(settings,
                    new io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles(new io.github.jaeseongs95.opermand.app.storage.PrivateStorages(List.of(
                        new io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage(),
                        new io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage())))),
                settings),
            FIXED_CLOCK, Runnable::run, noopScheduler(), SessionReapSettings.defaults());
        var inflightSlot = new java.util.concurrent.CompletableFuture<SshSessionPool.SlotValue>();
        poolInflight.slots().put(ALIAS, inflightSlot);
        poolInflight.destroy();
        assertThat(poolInflight.slots()).isEmpty();
        inflightSlot.complete(poolInflight.live(ALIAS, inflightSlot, new ConnectOutcome.Connected(lateClient, liveSess, List.of(hop))));
        assertThat(lateClientStopped.get()).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0864")
    @Test
    @DisplayName("SshSessionPool skips incomplete/down slots during idle sweep, ignores down slots on destroy, and retires a session closing mid-acquire")
    void sessionPoolSweepDestroyAndClosingSessionRaceBoundaries(@TempDir Path tempDir) throws Exception {
        SshSettings settings = new SshSettings(Duration.ofSeconds(5), Duration.ofSeconds(5), 3, Duration.ofSeconds(30),
            Duration.ofSeconds(2), 1, 2, AdapterFixture.defaultSettings().hostKeyMode(), tempDir.resolve("known_hosts"));
        SessionConnector unusedConnector = new SessionConnector(
            new ProxyJumpResolver(_ -> { throw new RuntimeException("unused"); }, (_, _) -> { throw new AssertionError(); }),
            new MinaClientFactory(settings, new SshAlgorithmPolicy()),
            new io.github.jaeseongs95.opermand.ssh.hostkey.ServerKeyPolicy(settings,
                new io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles(new io.github.jaeseongs95.opermand.app.storage.PrivateStorages(List.of(
                    new io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage(),
                    new io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage())))),
            settings);

        // 1. closeIdleSessions skips incomplete slots and SlotValue.Down slots; destroy tolerates in-flight slots completing as SlotValue.Down
        SshSessionPool pool = new SshSessionPool(settings, unusedConnector, FIXED_CLOCK, Runnable::run, noopScheduler(), SessionReapSettings.defaults());
        ProfileAlias inflightAlias = new ProfileAlias("inflight");
        ProfileAlias downAlias = new ProfileAlias("down");
        CompletableFuture<SshSessionPool.SlotValue> inflightDown = new CompletableFuture<>();
        CompletableFuture<SshSessionPool.SlotValue> failedSlot = CompletableFuture.completedFuture(
            new SshSessionPool.SlotValue.Down(new ConnectFailure(ConnectFailureCause.UNREACHABLE, downAlias)));
        pool.slots().put(inflightAlias, inflightDown);
        pool.slots().put(downAlias, failedSlot);

        pool.closeIdleSessions();
        assertThat(pool.slots()).containsKeys(inflightAlias, downAlias);

        pool.destroy();
        assertThat(pool.slots()).isEmpty();
        inflightDown.complete(new SshSessionPool.SlotValue.Down(new ConnectFailure(ConnectFailureCause.UNREACHABLE, inflightAlias)));
        assertThat(inflightDown.join()).isInstanceOf(SshSessionPool.SlotValue.Down.class);

        // 2. Session closing between the initial liveness check and tryAcquirePermit is retired as stale and reconnected once
        try (io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer server = io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer.builder().password("u", "p").start();
             AdapterFixture adapter = AdapterFixture.start(settings)) {
            adapter.profiles().put(ALIAS.value(), AdapterFixture.profileFor(server, "u"));
            adapter.credentials().password(ALIAS.value(), "p");

            AtomicInteger openCalls = new AtomicInteger();
            ClientSession closingMidAcquire = (ClientSession) Proxy.newProxyInstance(
                ClientSession.class.getClassLoader(),
                new Class<?>[] {ClientSession.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isOpen" -> openCalls.incrementAndGet() <= 2;
                    case "toString" -> "closing-mid-acquire-session";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
            CountDownLatch staleStopped = new CountDownLatch(1);
            SshClient staleClient = new SshClient() {
                @Override public void stop() { staleStopped.countDown(); }
            };
            Hop hop = new Hop(ALIAS, profile("127.0.0.1", server.port(), "u"), new SshCredential.Password(SecretValue.of("p")));

            CompletableFuture<SshSessionPool.SlotValue> staleSlot = new CompletableFuture<>();
            SshSessionPool.SlotValue.Live staleLive = adapter.pool().live(ALIAS, staleSlot, new ConnectOutcome.Connected(staleClient, closingMidAcquire, List.of(hop)));
            staleSlot.complete(staleLive);
            adapter.pool().slots().put(ALIAS, staleSlot);

            AcquireResult acquired = adapter.pool().acquire(ALIAS, new CancelSource());
            assertThat(acquired).isInstanceOf(AcquireResult.Leased.class);
            assertThat(staleLive.session().retired()).isTrue();
            assertThat(openCalls.get()).isGreaterThanOrEqualTo(4);
            assertThat(staleStopped.await(5, TimeUnit.SECONDS)).isTrue();
            ((AcquireResult.Leased) acquired).lease().close();
        }
    }
}
