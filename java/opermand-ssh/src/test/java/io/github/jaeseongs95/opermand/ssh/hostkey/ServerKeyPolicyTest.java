package io.github.jaeseongs95.opermand.ssh.hostkey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.UncheckedIOException;
import java.security.KeyPair;
import java.util.List;

import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SshSettings;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileConfigException;
import io.github.jaeseongs95.opermand.ssh.profile.PrivateFiles;
import io.github.jaeseongs95.opermand.ssh.profile.TestFiles;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.ssh.testkit.SshTestClient;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The host key policy against a real MINA client and the embedded MINA server of the test kit (,; vendor CR-18 to CR-23, cases VR-438 to
 * VR-451 of vendor-ssh-mcp-rules.md, section 5.6). The record of known hosts is a real {@code known_hosts} file in a private folder; a refused key is a refused connection.
 * The expectations were traced from vendor ssh/host-key.js; where 3.0 differs (a record on disk, blank pin, mode as a type) the test says so.
 */
@VeridgerKind("SEC")
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class ServerKeyPolicyTest {

    private static final String USER = "tester";
    private static final String PASSWORD = "secret";

    @TempDir
    Path root;

    private Path knownHosts;
    private Logger policyLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void aPrivateFolderForTheRecord() throws IOException {
        knownHosts = Files.createDirectory(root.resolve("state")).resolve("known_hosts");
        policyLogger = (Logger) LoggerFactory.getLogger(ServerKeyPolicy.class);
        appender = new ListAppender<>();
        appender.start();
        policyLogger.addAppender(appender);
    }

    @AfterEach
    void stopListening() {
        policyLogger.detachAppender(appender);
        appender.stop();
    }

    private SshSettings settings(HostKeyMode mode) {
        SshSettings defaults = SshSettings.defaults(knownHosts);
        return new SshSettings(defaults.connectTimeout(), defaults.heartbeatInterval(), defaults.heartbeatNoReplyMax(), defaults.idleProbeAfter(), defaults.execReplyTimeout(),
            defaults.channelPermits(), defaults.consecutiveOpenRejections(), mode, knownHosts);
    }

    private ServerKeyPolicy policy(HostKeyMode mode) {
        return new ServerKeyPolicy(settings(mode), TestFiles.privateFiles());
    }

    private List<String> warnMessages() {
        return appender.list.stream()
            .filter(event -> event.getLevel() == Level.WARN)
            .map(ILoggingEvent::getFormattedMessage)
            .toList();
    }

    private EmbeddedSshServer server(KeyPair hostKey) throws IOException {
        return EmbeddedSshServer.builder().hostKey(hostKey).password(USER, PASSWORD).start();
    }

    private ConnectionProfile profile(EmbeddedSshServer server, Setting<String> pin) {
        return new ConnectionProfile(server.host(), server.port(), USER, pin, Setting.unset(), AuthMethod.PASSWORD, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE,
            TtyMode.NO_TTY);
    }

    private Setting<String> pinOf(KeyPair key) {
        return Setting.given(HostKeyFingerprint.of(key.getPublic()).text());
    }

    /** Connects and logs in with the verifier the policy gives for the profile; the connection is closed again. */
    private void connect(ServerKeyPolicy policy, EmbeddedSshServer server, ConnectionProfile profile) throws IOException {
        try (SshTestClient client = SshTestClient.start(policy.verifierFor(profile)); ClientSession session = client.open(server, USER, PASSWORD)) {
            assertThat(session.isOpen()).isTrue();
        }
    }

    private void assertRefused(ServerKeyPolicy policy, EmbeddedSshServer server, ConnectionProfile profile) {
        assertThatThrownBy(() -> connect(policy, server, profile)).as("a connection whose host key is refused").isInstanceOf(IOException.class);
    }

    /** Puts the line of a host and a key in the file, as an operator or an earlier run would have. */
    private void recordHost(EmbeddedSshServer server, KeyPair key) throws IOException {
        Files.writeString(knownHosts, "[" + server.host() + "]:" + server.port() + " " + PublicKeyEntry.toString(key.getPublic()) + "\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0636")
    @Test
    @DisplayName("VR-438: a pinned key that matches is accepted in tofu mode, and the host is recorded when it was not")
    void aMatchingPinIsRecordedInTofuMode() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            connect(policy(HostKeyMode.TOFU), server, profile(server, pinOf(hostKey)));

            List<String> lines = Files.readAllLines(knownHosts);
            assertThat(lines).hasSize(1);
            assertThat(lines.getFirst()).startsWith("[" + server.host() + "]:" + server.port()).contains(PublicKeyEntry.toString(hostKey.getPublic()));
            assertThat(warnMessages()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0637")
    @Test
    @DisplayName("VR-439: a pin that does not match is refused in every mode, with HOST_KEY_PIN_MISMATCH, and nothing is recorded")
    void aWrongPinIsRefusedInEveryMode() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        KeyPair pinned = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            assertRefused(policy(HostKeyMode.TOFU), server, profile(server, pinOf(pinned)));

            assertThat(warnMessages())
                .anySatisfy(msg -> assertThat(msg)
                    .contains("HOST_KEY_PIN_MISMATCH")
                    .contains(server.host() + ":" + server.port())
                    .contains(HostKeyFingerprint.of(hostKey.getPublic()).text())
                    .contains(pinOf(pinned).orElse("")));
            assertThat(Files.readAllLines(knownHosts)).as("a mismatched pin is not recorded").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0638")
    @Test
    @DisplayName("VR-440: a pinned key that matches is accepted in strict mode, and nothing is recorded")
    void aMatchingPinIsNotRecordedInStrictMode() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            connect(policy(HostKeyMode.STRICT), server, profile(server, pinOf(hostKey)));

            assertThat(Files.readAllLines(knownHosts)).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0639")
    @Test
    @DisplayName("VR-441: a pinned key that matches is accepted when the record holds another key for the host, and the record keeps what it had")
    void aMatchingPinFillsButNeverOverwritesTheRecord() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        KeyPair recorded = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            ServerKeyPolicy policy = policy(HostKeyMode.TOFU);
            recordHost(server,recorded);
            List<String> before = Files.readAllLines(knownHosts);

            connect(policy, server, profile(server, pinOf(hostKey)));

            assertThat(Files.readAllLines(knownHosts)).isEqualTo(before);
            assertThat(warnMessages()).as("what the record says is not the business of a pinned connection").isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0640")
    @Test
    @DisplayName("VR-442: the pin did not put its key in the record, so a profile without a pin finds the other key and is refused with HOST_KEY_MISMATCH")
    void aProfileWithoutAPinSeesTheRecord() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        KeyPair recorded = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            ServerKeyPolicy policy = policy(HostKeyMode.TOFU);
            recordHost(server,recorded);
            connect(policy, server, profile(server, pinOf(hostKey)));

            assertRefused(policy, server, profile(server, Setting.unset()));

            assertThat(warnMessages()).singleElement().satisfies(msg -> assertThat(msg)
                .contains("HOST_KEY_MISMATCH")
                .contains(HostKeyFingerprint.of(hostKey.getPublic()).text())
                .contains(HostKeyFingerprint.of(recorded.getPublic()).text()));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0641")
    @Test
    @DisplayName("VR-443 (2.x와 다름: 2.x took an empty pin for no pin, which silently turns pinning off; a blank pin is a configuration error): the policy refuses to build a verifier for it")
    void aBlankPinIsNotNoPin() throws IOException {
        try (EmbeddedSshServer server = server(EmbeddedSshServer.newKeyPair())) {
            ServerKeyPolicy policy = policy(HostKeyMode.TOFU);

            assertThatThrownBy(() -> policy.verifierFor(profile(server, Setting.given("   ")))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0642")
    @Test
    @DisplayName("VR-445: in tofu mode a key that differs from the record is refused with HOST_KEY_MISMATCH, both fingerprints are reported, and the record does not change")
    void aChangedKeyIsRefused() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        KeyPair recorded = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            ServerKeyPolicy policy = policy(HostKeyMode.TOFU);
            recordHost(server,recorded);
            List<String> before = Files.readAllLines(knownHosts);

            assertRefused(policy, server, profile(server, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).isEqualTo(before);
            assertThat(warnMessages()).singleElement().satisfies(msg -> assertThat(msg)
                .contains("HOST_KEY_MISMATCH")
                .contains("expected " + HostKeyFingerprint.of(recorded.getPublic()).text())
                .contains("received " + HostKeyFingerprint.of(hostKey.getPublic()).text()));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0643")
    @Test
    @DisplayName("VR-446: in tofu mode the recorded key is accepted again, and the record does not change")
    void theRecordedKeyIsAcceptedAgain() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            recordHost(server,hostKey);
            List<String> before = Files.readAllLines(knownHosts);

            connect(policy(HostKeyMode.TOFU), server, profile(server, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).isEqualTo(before);
            assertThat(warnMessages()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0644")
    @Test
    @DisplayName("VR-447: in strict mode a host that is not recorded is refused with HOST_KEY_UNKNOWN, and nothing is recorded")
    void strictModeRefusesAnUnknownHost() throws IOException {
        try (EmbeddedSshServer server = server(EmbeddedSshServer.newKeyPair())) {
            assertRefused(policy(HostKeyMode.STRICT), server, profile(server, Setting.unset()));

            assertThat(warnMessages()).singleElement().satisfies(msg -> assertThat(msg).contains("HOST_KEY_UNKNOWN"));
            assertThat(Files.readAllLines(knownHosts)).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0645")
    @Test
    @DisplayName("VR-447: in strict mode a host that is recorded is accepted")
    void strictModeAcceptsARecordedHost() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            recordHost(server,hostKey);

            connect(policy(HostKeyMode.STRICT), server, profile(server, Setting.unset()));

            assertThat(warnMessages()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0646")
    @Test
    @DisplayName("VR-447 (non-standard port): in strict mode a record for the same host on another port, or for the host alone (which means port 22), does not record this server")
    void strictModeMatchesTheHostAndThePort() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            ServerKeyPolicy policy = policy(HostKeyMode.STRICT);
            String key = PublicKeyEntry.toString(hostKey.getPublic());
            int otherPort = server.port() == 65535 ? 65534 : server.port() + 1;
            Files.writeString(knownHosts, "[" + server.host() + "]:" + otherPort + " " + key + "\n" + server.host() + " " + key + "\n");

            assertRefused(policy, server, profile(server, Setting.unset()));

            assertThat(warnMessages()).singleElement().satisfies(msg -> assertThat(msg).contains("HOST_KEY_UNKNOWN"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0647")
    @Test
    @DisplayName("VR-447 (the line of the CI script): a record of two fields, [host]:port and the key, exactly as java/ci/openssh-linux.sh writes it, accepts the server in strict mode")
    void strictModeAcceptsALineOfTwoFields() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            ServerKeyPolicy policy = policy(HostKeyMode.STRICT);
            Files.writeString(knownHosts, "[" + server.host() + "]:" + server.port() + " " + PublicKeyEntry.toString(hostKey.getPublic()) + "\n");

            connect(policy, server, profile(server, Setting.unset()));

            assertThat(warnMessages()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0648")
    @Test
    @DisplayName("the default mode is strict, and TOFU records the first key of a host when selected")
    void theDefaultModeRecordsTheFirstKey() throws IOException {
        assertThat(SshSettings.defaults(knownHosts).hostKeyMode()).isEqualTo(HostKeyMode.STRICT);
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            connect(policy(HostKeyMode.TOFU), server, profile(server, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).singleElement().asString().contains(PublicKeyEntry.toString(hostKey.getPublic()));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0649")
    @Test
    @DisplayName("VR-449, VR-450: only strict and tofu modes exist, and an unknown spelling is refused")
    void theModeIsOneOfTwo() {
        assertThat(HostKeyMode.values()).containsExactly(HostKeyMode.TOFU, HostKeyMode.STRICT);
        assertThatThrownBy(() -> HostKeyMode.valueOf("INSECURE")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostKeyMode.valueOf("WEIRD")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0650")
    @Test
    @DisplayName("(s07): a key that was trusted stays trusted when the policy is built again, as after a restart")
    void theRecordSurvivesARestart() throws IOException {
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();
        try (EmbeddedSshServer server = server(hostKey)) {
            connect(policy(HostKeyMode.TOFU), server, profile(server, Setting.unset()));
            List<String> recorded = Files.readAllLines(knownHosts);
            assertThat(recorded).hasSize(1);

            connect(policy(HostKeyMode.STRICT), server, profile(server, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).as("the same key adds nothing").isEqualTo(recorded);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0651")
    @Test
    @DisplayName("(s08): a host that comes back with another key after a restart is refused, and the record stays as it was")
    void aChangedKeyAfterARestartIsRefused() throws IOException {
        int port = -1;
        List<String> recorded = null;
        EmbeddedSshServer second = null;
        for (int attempt = 1; attempt <= 3 && second == null; attempt++) {
            EmbeddedSshServer first = server(EmbeddedSshServer.newKeyPair());
            port = first.port();
            try (first) {
                Files.deleteIfExists(knownHosts);
                connect(policy(HostKeyMode.TOFU), first, profile(first, Setting.unset()));
                recorded = Files.readAllLines(knownHosts);
            }
            try {
                second = EmbeddedSshServer.builder().port(port).hostKey(EmbeddedSshServer.newKeyPair()).password(USER, PASSWORD).start();
            } catch (java.net.BindException busy) {
                if (attempt == 3) {
                    throw busy;
                }
            }
        }
        try (EmbeddedSshServer restarted = java.util.Objects.requireNonNull(second)) {
            assertThat(restarted.port()).isEqualTo(port);
            assertRefused(policy(HostKeyMode.TOFU), restarted, profile(restarted, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).isEqualTo(recorded);
            assertThat(warnMessages()).singleElement().satisfies(msg -> assertThat(msg).contains("HOST_KEY_MISMATCH"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0652")
    @Test
    @DisplayName("the file and its missing folders are made when they are missing, and only the owner can use them")
    void theFileIsCreatedPrivate() throws IOException {
        Path missingFolder = root.resolve("outer").resolve("created-by-the-policy");
        Path file = missingFolder.resolve("known_hosts");
        TestFiles.openUp(root);
        TestFiles.assertTheOpenEntryIsInherited(root); // the condition is real: a plain file below this folder has the entry for others

        new ServerKeyPolicy(settingsWithFile(file), TestFiles.privateFiles());

        assertThat(file).exists();
        TestFiles.assertOwnerOnly(file);
        TestFiles.assertOwnerOnly(missingFolder);
        TestFiles.assertOwnerOnly(missingFolder.getParent());
        // Neither made for them nor inherited: an implementation that keeps the inherited list and only adds the owner's entries has the entry for others here and fails.
        TestFiles.assertNoEntryForOthers(file);
        TestFiles.assertNoEntryForOthers(missingFolder);
        TestFiles.assertNoEntryForOthers(missingFolder.getParent());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0653")
    @Test
    @DisplayName("a file of known hosts that other accounts may change is used as it is: the policy is built, a first key is recorded and nobody is refused for the rights")
    void aFileOthersMayChangeIsUsed() throws IOException {
        Files.writeString(knownHosts, "");
        TestFiles.openUp(knownHosts);
        TestFiles.openUp(knownHosts.getParent());
        KeyPair hostKey = EmbeddedSshServer.newKeyPair();

        try (EmbeddedSshServer server = server(hostKey)) {
            connect(policy(HostKeyMode.TOFU), server, profile(server, Setting.unset()));

            assertThat(Files.readAllLines(knownHosts)).singleElement().satisfies(line -> assertThat(line).contains(PublicKeyEntry.toString(hostKey.getPublic())));
            assertThat(warnMessages()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0654")
    @Test
    @DisplayName("a folder in place of the file of known hosts is refused when the policy is built (KNOWN_HOSTS_UNSAFE) and stays a folder")
    void aFolderInPlaceOfTheFileIsRefused() throws IOException {
        Files.createDirectory(knownHosts);

        assertThatThrownBy(() -> policy(HostKeyMode.TOFU)).isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.KNOWN_HOSTS_UNSAFE))
            .hasMessageEndingWith("is not a regular file");
        assertThat(knownHosts).isDirectory();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0655")
    @Test
    @Tag("fs-links")
    @DisplayName("a link that points nowhere in place of the file of known hosts is refused when the policy is built as a path that is not a regular file (KNOWN_HOSTS_UNSAFE), not as an I/O failure")
    void aLinkToNowhereIsRefused() {
        TestFiles.requireOrSkip("links", TestFiles.canLink(knownHosts, root.resolve("points-nowhere")),
            "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");

        assertThatThrownBy(() -> policy(HostKeyMode.TOFU)).isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.KNOWN_HOSTS_UNSAFE))
            .hasMessageEndingWith("is not a regular file");
        assertThat(Files.isSymbolicLink(knownHosts)).as("the link is left as it was").isTrue();
        assertThat(root.resolve("points-nowhere")).as("nothing is created behind the link").doesNotExist();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0656")
    @Test
    @DisplayName("a file store on which nothing can be made private refuses to build the policy, and the file and its folder are not created")
    void aFileStoreWithoutARuleRefusesTheStart() {
        Path file = root.resolve("no-rule").resolve("known_hosts");

        assertThatThrownBy(() -> new ServerKeyPolicy(settingsWithFile(file), new PrivateFiles(List.of()))).isInstanceOf(UncheckedIOException.class);
        assertThat(file.getParent()).doesNotExist();
    }

    private SshSettings settingsWithFile(Path file) {
        return new SshSettings(SshSettings.DEFAULT_CONNECT_TIMEOUT, SshSettings.DEFAULT_HEARTBEAT_INTERVAL, SshSettings.DEFAULT_HEARTBEAT_NO_REPLY_MAX,
            SshSettings.DEFAULT_IDLE_PROBE_AFTER, SshSettings.DEFAULT_EXEC_REPLY_TIMEOUT, SshSettings.DEFAULT_CHANNEL_PERMITS, SshSettings.DEFAULT_CONSECUTIVE_OPEN_REJECTIONS,
            HostKeyMode.TOFU, file);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0657")
    @Test
    @DisplayName("tofu and strict modes do not emit warnings when built")
    void tofuAndStrictModesAreSilentWhenBuilt() {
        assertThat(policy(HostKeyMode.TOFU)).isNotNull();
        assertThat(policy(HostKeyMode.STRICT)).isNotNull();
        assertThat(warnMessages()).isEmpty();
    }
}
