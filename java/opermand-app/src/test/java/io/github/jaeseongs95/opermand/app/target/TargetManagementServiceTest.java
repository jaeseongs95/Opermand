package io.github.jaeseongs95.opermand.app.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshConnectionTester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class TargetManagementServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
    private static final String PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU";

    private static final class InMemoryTargetStore implements ManagedTargetStore {
        private boolean initialized;
        private long version;
        private Instant updatedAt = NOW;
        private final Map<ProfileAlias, ManagedProfileRecord> profiles = new LinkedHashMap<>();
        private final Map<TargetId, ManagedTargetRecord> targets = new LinkedHashMap<>();

        private record Checkpoint(boolean initialized, long version, Instant updatedAt,
            Map<ProfileAlias, ManagedProfileRecord> profiles, Map<TargetId, ManagedTargetRecord> targets) {
        }

        Checkpoint checkpoint() {
            return new Checkpoint(initialized, version, updatedAt, new LinkedHashMap<>(profiles), new LinkedHashMap<>(targets));
        }

        void restore(Checkpoint cp) {
            this.initialized = cp.initialized();
            this.version = cp.version();
            this.updatedAt = cp.updatedAt();
            this.profiles.clear();
            this.profiles.putAll(cp.profiles());
            this.targets.clear();
            this.targets.putAll(cp.targets());
        }

        @Override
        public boolean isInitialized() {
            return initialized;
        }

        @Override
        public ManagedTargetSnapshot loadAll() {
            return new ManagedTargetSnapshot(version, updatedAt, List.copyOf(profiles.values()), List.copyOf(targets.values()));
        }

        @Override
        public void initializeSeed(ManagedTargetSnapshot initial) {
            initialized = true;
            version = initial.version();
            updatedAt = initial.updatedAt();
            profiles.clear();
            targets.clear();
            for (ManagedProfileRecord p : initial.profiles()) profiles.put(p.alias(), p);
            for (ManagedTargetRecord t : initial.targets()) targets.put(t.target().id(), t);
        }

        @Override
        public boolean advanceVersion(long expectedVersion, Instant at) {
            if (!initialized || version != expectedVersion) {
                return false;
            }
            version++;
            updatedAt = at;
            return true;
        }

        @Override
        public void upsertProfile(ManagedProfileRecord profile) {
            profiles.put(profile.alias(), profile);
        }

        @Override
        public void upsertTarget(ManagedTargetRecord target) {
            targets.put(target.target().id(), target);
        }

        @Override
        public void deleteTarget(TargetId id) {
            targets.remove(id);
        }

        @Override
        public void deleteProfile(ProfileAlias alias) {
            profiles.remove(alias);
        }
    }

    private static final class MemorySecretStore implements TargetSecretStore {
        final Map<String, String> stored = new HashMap<>();
        final AtomicInteger seq = new AtomicInteger();

        @Override
        public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
            String id = String.format("%048x", seq.incrementAndGet());
            stored.put(id, alias.value() + ":" + kind.name());
            return id;
        }

        @Override
        public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
            return stored.containsKey(secretId)
                ? new SecretResolution.Found(SecretValue.of("ok"))
                : new SecretResolution.Missing();
        }

        @Override
        public void deleteIfExists(String secretId) {
            stored.remove(secretId);
        }
    }

    private static final class InMemoryTxManager implements PlatformTransactionManager {
        private final InMemoryTargetStore store;
        private InMemoryTargetStore.Checkpoint checkpoint;

        InMemoryTxManager(InMemoryTargetStore store) {
            this.store = store;
        }

        @Override
        public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
            checkpoint = store.checkpoint();
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(@NonNull TransactionStatus status) {
            checkpoint = null;
        }

        @Override
        public void rollback(@NonNull TransactionStatus status) {
            if (checkpoint != null) {
                store.restore(checkpoint);
                checkpoint = null;
            }
        }
    }

    private static TargetManagementPort.AttachTargetCommand directAttach(String id, String host, String via, SecretValue pw) {
        return directAttach(1L, id, host, via, pw);
    }

    private static TargetManagementPort.AttachTargetCommand directAttach(
        long expectedVersion, String id, String host, String via, SecretValue pw
    ) {
        return new TargetManagementPort.AttachTargetCommand(
            expectedVersion, id, "Display " + id, TargetOs.LINUX, true, ProfileMode.DIRECT,
            host, 22, "ops", PIN, via, AuthMethod.PASSWORD,
            null, "/srv", false, null, false,
            null, pw, null, null, null,
            "/srv", "/usr/bin/python3", null, null, 12, 4
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0487")
    @Test
    @DisplayName("attaches, updates with secret keep/replace/clear + eviction, probes connection, and detaches cleanly with audit trail")
    void fullLifecycleWorksEndToEnd() {
        ManagedProfileRecord jump = new ManagedProfileRecord(
            new ProfileAlias("bastion"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("bastion.internal", 22, "jump", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(jump), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        MemorySecretStore secretStore = new MemorySecretStore();
        AtomicBoolean busy = new AtomicBoolean();
        List<ProfileAlias> evicted = new ArrayList<>();
        List<AuditEvent> audits = new ArrayList<>();
        AtomicBoolean failProbe = new AtomicBoolean();

        TargetManagementService svc = new TargetManagementService(
            registry, store, secretStore,
            _ -> busy.get() ? new ActiveTargetWorkCheck.TargetBusyStatus(1, 0) : new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            evicted::add,
            _ -> failProbe.get()
                ? new SshConnectionTester.ConnectionTestResult.Unreachable("AUTHENTICATION_FAILED", "denied")
                : new SshConnectionTester.ConnectionTestResult.Reachable(12L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        svc.run();
        assertThat(store.isInitialized()).isTrue();

        // 1. Attach direct Linux node via bastion jump host with write-only password (stored for _ro and _rw = 2 blobs)
        var attached = svc.attach(directAttach("web01", "10.0.0.10", "bastion", SecretValue.of("pw-1")), "owner-1");
        assertThat(attached.version()).isEqualTo(2L);
        assertThat(attached.target().hasStoredPassword()).isTrue();
        assertThat(secretStore.stored).hasSize(2);
        assertThat(registry.lookup(new TargetId("web01"))).isInstanceOf(TargetLookup.Found.class);
        assertThat(audits.getLast().action()).isEqualTo(AuditAction.TARGET_ATTACHED);

        // 2. Test reachable & unreachable
        assertThat(svc.testConnection(new TargetId("web01"), "owner-1").reachable()).isTrue();
        failProbe.set(true);
        assertThat(svc.testConnection(new TargetId("web01"), "owner-1").statusCode()).isEqualTo("AUTHENTICATION_FAILED");

        // 3. Update replacing password and clearing later -> obsolete secrets cleaned & sessions evicted
        svc.update(new TargetId("web01"), new TargetManagementPort.UpdateTargetCommand(
            2L, "Web 01 Edited", TargetOs.LINUX, false, ProfileMode.DIRECT,
            "10.0.0.11", 2222, "ops", PIN, "bastion", AuthMethod.PASSWORD,
            null, "/srv/v2", false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.CLEAR, null, SecretUpdateAction.KEEP, null,
            null, null, "/srv/v2", null, null, null, 20, 5
        ), "owner-1");
        assertThat(secretStore.stored).isEmpty();
        assertThat(evicted).contains(new ProfileAlias("web01_ro"), new ProfileAlias("web01_rw"));
        assertThat(registry.lookup(new TargetId("web01"))).isInstanceOf(TargetLookup.Disabled.class);
        assertThat(audits.getLast().action()).isEqualTo(AuditAction.TARGET_UPDATED);

        // 4. Busy detach blocked with TARGET_BUSY and carries active counts
        busy.set(true);
        assertThatThrownBy(() -> svc.detach(new TargetId("web01"), 3L, "owner-1"))
            .isInstanceOf(TargetManagementException.class)
            .satisfies(e -> {
                TargetManagementException ex = (TargetManagementException) e;
                assertThat(ex.error()).isEqualTo(TargetManagementError.BUSY);
                assertThat(ex.activeOperations()).isEqualTo(1L);
                assertThat(ex.openDesktopLeases()).isZero();
            });

        // 5. Idle detach succeeds
        busy.set(false);
        var deleted = svc.detach(new TargetId("web01"), 3L, "owner-1");
        assertThat(deleted.version()).isEqualTo(4L);
        assertThat(registry.lookup(new TargetId("web01"))).isInstanceOf(TargetLookup.NotRegistered.class);
        assertThat(audits.getLast().action()).isEqualTo(AuditAction.TARGET_DETACHED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0488")
    @Test
    @DisplayName("rolls back pre-written secret files on tx failure and rejects invalid/conflict inputs")
    void validatesFailuresAndCleansUpSecretsOnRollback() {
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        MemorySecretStore secretStore = new MemorySecretStore();
        AtomicBoolean failAudit = new AtomicBoolean();

        TargetManagementService svc = new TargetManagementService(
            registry, store, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {
                if (failAudit.get()) {
                    throw new IllegalStateException("simulated tx abort");
                }
            },
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        svc.run();

        // Revision conflict
        assertThatThrownBy(() -> svc.attach(
            new TargetManagementPort.AttachTargetCommand(
                99L, "n1", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null
            ), "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.REVISION_CONFLICT);

        // ID > 29 chars in direct mode
        assertThatThrownBy(() -> svc.attach(directAttach("a".repeat(30), "h", null, null), "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.INVALID_CONFIG);

        // TX failure cleans up pre-written secrets
        failAudit.set(true);
        assertThatThrownBy(() -> svc.attach(directAttach("n1", "h", null, SecretValue.of("pw-secret")), "owner"))
            .isInstanceOf(IllegalStateException.class);
        assertThat(secretStore.stored).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0489")
    @Test
    @DisplayName("supports EXISTING_PROFILES, WINDOWS runtime, switching direct->existing, reverse-jump eviction, and enforces all jump/secret/pin boundaries")
    void coversExistingProfilesWindowsAndValidationBoundaries() {
        ManagedProfileRecord extRo = new ManagedProfileRecord(
            new ProfileAlias("ext_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ext.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord extRw = new ManagedProfileRecord(
            new ProfileAlias("ext_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ext.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(extRo, extRw), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        MemorySecretStore secretStore = new MemorySecretStore();
        List<ProfileAlias> evicted = new ArrayList<>();
        AtomicBoolean failReadProbe = new AtomicBoolean();
        AtomicBoolean failAudit = new AtomicBoolean();

        TargetManagementService svc = new TargetManagementService(
            registry, store, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            evicted::add,
            alias -> failReadProbe.get() && alias.value().endsWith("_ro")
                ? new SshConnectionTester.ConnectionTestResult.Unreachable("AUTHENTICATION_FAILED", "read denied")
                : new SshConnectionTester.ConnectionTestResult.Reachable(7L),
            _ -> {
                if (failAudit.get()) {
                    throw new IllegalStateException("abort update");
                }
            },
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );

        // Lazy initialize on list()/testConnection() + correlation key truncation/control rejection
        assertThat(svc.list().version()).isEqualTo(1L);

        // Attach Windows target in EXISTING_PROFILES mode (32-char ID allowed since it does not auto-create _ro/_rw)
        var winAttached = svc.attach(new TargetManagementPort.AttachTargetCommand(
            1L, "winbox_existing_30char_target_id", "Win Box", TargetOs.WINDOWS, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null,
            null, null, false, null, false,
            null, null, null, "ext_ro", "ext_rw",
            null, null, "C:\\Work", "C:\\Python\\python.exe", 8, 2
        ), "o".repeat(150));
        assertThat(winAttached.version()).isEqualTo(2L);
        assertThat(winAttached.target().profileMode()).isEqualTo("existing");

        // Attach direct node 'jumpnode', then 'leaf' referencing 'jumpnode_rw' as via jump host
        var jumpAttached = svc.attach(new TargetManagementPort.AttachTargetCommand(
            2L, "jumpnode", "Jump", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "jump.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, "/srv", false, null, false,
            SecretValue.of("pem"), SecretValue.of("pw"), SecretValue.of("phrase"),
            null, null, "/srv", null, null, null, null, null
        ), "   ");
        assertThat(jumpAttached.version()).isEqualTo(3L);

        var leafAttached = svc.attach(new TargetManagementPort.AttachTargetCommand(
            3L, "leaf", "Leaf", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "leaf.internal", 22, "ops", PIN, "jumpnode_rw", AuthMethod.AGENT,
            null, "/srv", false, null, false,
            null, null, null, null, null, "/srv", null, null, null, null, null
        ), "bad\nactor");
        assertThat(leafAttached.version()).isEqualTo(4L);

        // Test connection where write succeeds but read fails
        failReadProbe.set(true);
        var partialFail = svc.testConnection(new TargetId("jumpnode"), "owner");
        assertThat(partialFail.reachable()).isFalse();
        assertThat(partialFail.statusCode()).isEqualTo("AUTHENTICATION_FAILED");
        failReadProbe.set(false);

        // Updating jumpnode evicts reverse jump dependent 'leaf_rw' + self-jump rejected
        assertThatThrownBy(() -> svc.update(new TargetId("jumpnode"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Jump", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "jump.internal", 22, "ops", PIN, "jumpnode_rw", AuthMethod.KEY,
            null, "/srv", false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, "/srv", null, null, null, null, null
        ), "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.INVALID_CONFIG);

        // Update jumpnode host -> reverse dependent leaf_rw is evicted; DB failure during update rolls back new secret
        int secretCountBefore = secretStore.stored.size();
        failAudit.set(true);
        assertThatThrownBy(() -> svc.update(new TargetId("jumpnode"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Jump", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "jump2.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, "/srv", false, null, false,
            SecretUpdateAction.REPLACE, SecretValue.of("new-pem"), SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, "/srv", null, null, null, null, null
        ), "owner")).isInstanceOf(IllegalStateException.class);
        assertThat(secretStore.stored).hasSize(secretCountBefore);
        failAudit.set(false);

        evicted.clear();
        var jumpUpdated = svc.update(new TargetId("jumpnode"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Jump", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "jump2.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, "/srv", false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, "/srv", null, null, null, null, null
        ), "owner");
        assertThat(jumpUpdated.version()).isEqualTo(5L);
        assertThat(evicted).contains(new ProfileAlias("leaf_ro"), new ProfileAlias("leaf_rw"));

        // Detaching jumpnode while leaf still uses jumpnode_rw as jump host fails with PROFILE_IN_USE
        assertThatThrownBy(() -> svc.detach(new TargetId("jumpnode"), 5L, "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.PROFILE_IN_USE);

        // Switch leaf from DIRECT -> EXISTING_PROFILES (orphaned leaf_ro/leaf_rw deleted) and convert OS Linux -> Windows
        var leafSwitched = svc.update(new TargetId("leaf"), new TargetManagementPort.UpdateTargetCommand(
            5L, "Leaf Ext", TargetOs.WINDOWS, false, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null,
            null, null, false, null, false,
            null, null, null, null, null, null,
            "ext_ro", "ext_rw", null, null, "C:\\Leaf", null, 5, 2
        ), "owner");
        assertThat(leafSwitched.version()).isEqualTo(6L);
        assertThat(leafSwitched.target().profileMode()).isEqualTo("existing");

        // Now jumpnode can be detached cleanly and stored secrets removed
        var jumpDetached = svc.detach(new TargetId("jumpnode"), 6L, "owner");
        assertThat(jumpDetached.version()).isEqualTo(7L);
        assertThat(secretStore.stored).isEmpty();

        // Validation & lifecycle rejection matrix
        assertThatThrownBy(() -> svc.attach(directAttach(7L, "leaf", "h", null, null), "o"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.ALREADY_EXISTS);
        assertThatThrownBy(() -> svc.update(new TargetId("missing"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, TargetOs.LINUX, true, null, null, 22, null, null, null, null,
            null, null, false, null, false, null, null, null, null, null, null,
            "ext_ro", "ext_rw", null, null, null, null, null, null
        ), "o")).extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.NOT_FOUND);
        assertThatThrownBy(() -> svc.detach(new TargetId("missing"), 7L, "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.NOT_FOUND);
        assertThatThrownBy(() -> svc.testConnection(new TargetId("missing"), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.NOT_FOUND);

        // Invalid attach/update field combinations
        List<TargetManagementPort.AttachTargetCommand> invalidAttaches = List.of(
            // Self-jump via _ro
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad1", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, "bad1_ro", AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null),
            // Unknown via
            directAttach(7L, "bad2", "h.internal", "no_such_via", null),
            // Invalid port
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad3", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 70000, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null),
            // Invalid pin
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad4", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", "SHA256:short", null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null),
            // Windows target with POSIX workdir
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad5", null, TargetOs.WINDOWS, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, "/posix", false, null, false, null, null, null, null, null, null, null, null, null, null, null),
            // Windows target with tty=true
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad6", null, TargetOs.WINDOWS, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, true, null, null, null, null, null, null, null, null, null, null, null),
            // Linux target with windowsWorkdir
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad7", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, "C:\\Win", null, null, null),
            // Existing mode with identical read & write profiles
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad8", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, "ext_rw", "ext_rw", null, null, null, null, null, null),
            // Existing mode with missing profile
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad9", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, "ext_ro", "missing_rw", null, null, null, null, null, null),
            // Out-of-range queueCapacity
            new TargetManagementPort.AttachTargetCommand(
                7L, "bad10", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, 2000, null),
            // Oversized password secret > 4096 bytes
            directAttach(7L, "bad11", "h.internal", null, SecretValue.of("p".repeat(5000)))
        );
        for (TargetManagementPort.AttachTargetCommand bad : invalidAttaches) {
            assertThatThrownBy(() -> svc.attach(bad, "o"))
                .isInstanceOf(TargetManagementException.class)
                .extracting(e -> ((TargetManagementException) e).error())
                .isEqualTo(TargetManagementError.INVALID_CONFIG);
        }

        // Null secretStore rejects stored secret write with SECRET_ERROR
        TargetManagementService noVaultSvc = new TargetManagementService(
            registry, store, null, _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {}, _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        assertThatThrownBy(() -> noVaultSvc.attach(directAttach(7L, "nv1", "h.internal", null, SecretValue.of("pw")), "o"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.SECRET_ERROR);

        // Additional boundary validations: null OS, alias collisions, cyclic/deep jump chains, profile_in_use on readProfile, empty REPLACE secret, snapshot negative version
        assertThatThrownBy(() -> new ManagedTargetSnapshot(-1L, NOW, List.of(), List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            7L, "   ", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
            null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            7L, "noos", null, null, true, ProfileMode.DIRECT,
            "h", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
            null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.attach(directAttach(7L, "ext", "h.internal", null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.PROFILE_IN_USE);
        assertThatThrownBy(() -> svc.update(new TargetId("winbox_existing_30char_target_id"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.update(new TargetId("leaf"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, null, true, ProfileMode.DIRECT,
            "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.update(new TargetId("leaf"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null, "ext_rw", "ext_rw", null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.update(new TargetId("leaf"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null, "ext_ro", "missing_rw", null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.update(new TargetId("leaf"), new TargetManagementPort.UpdateTargetCommand(
            7L, null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "leaf.internal", 22, "ops", PIN, null, AuthMethod.PASSWORD, null, null, false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.REPLACE, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);

        // Whitespace host, oversized optional keyRef, and >5-hop / cyclic jump chain checks
        assertThatThrownBy(() -> svc.attach(directAttach(7L, "badhost", "bad host", null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            7L, "longref", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, "k".repeat(1025), null, false, null, false,
            null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);

        // Seed deep/cyclic jump profiles + shared readProfile for delete PROFILE_IN_USE verification
        ManagedProfileRecord j1 = new ManagedProfileRecord(new ProfileAlias("j1"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("j1.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j2")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord j2 = new ManagedProfileRecord(new ProfileAlias("j2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("j2.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j1")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord chainStart = new ManagedProfileRecord(new ProfileAlias("c1"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c1.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("c2")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord c2 = new ManagedProfileRecord(new ProfileAlias("c2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c2.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("c3")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord c3 = new ManagedProfileRecord(new ProfileAlias("c3"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c3.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("c4")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord c4 = new ManagedProfileRecord(new ProfileAlias("c4"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c4.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("c5")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord c5 = new ManagedProfileRecord(new ProfileAlias("c5"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c5.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("c6")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord c6 = new ManagedProfileRecord(new ProfileAlias("c6"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("c6.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedTargetSnapshot jumpSeed = new ManagedTargetSnapshot(1L, NOW, List.of(j1, j2, chainStart, c2, c3, c4, c5, c6, extRo, extRw), List.of());
        InMemoryTargetStore jumpStore = new InMemoryTargetStore();
        TargetManagementService jumpSvc = new TargetManagementService(
            new LiveTargetRegistry(jumpSeed, new Sha256Digester()), jumpStore, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(jumpStore), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), jumpSeed
        );
        jumpSvc.run();
        assertThatThrownBy(() -> jumpSvc.attach(directAttach(1L, "cyc", "h.internal", "j1", null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> jumpSvc.attach(directAttach(1L, "deep", "h.internal", "c1", null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);

        // Detaching a target whose owned profile is used by another target's readProfile fails with PROFILE_IN_USE
        jumpSvc.attach(directAttach(1L, "owner1", "h.internal", null, null), "o");
        jumpSvc.attach(new TargetManagementPort.AttachTargetCommand(
            2L, "borrower", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "owner1_ro", "owner1_rw", null, null, null, null, null, null), "o");
        assertThatThrownBy(() -> jumpSvc.detach(new TargetId("owner1"), 3L, "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.PROFILE_IN_USE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0490")
    @Test
    @DisplayName("rejects invalid identifiers, mismatched existing profiles, direct-alias hijack, concurrent CAS conflicts, and preserves matching desktop settings")
    void enforcesDomainInvariantsAndConcurrencyConflicts() {
        ManagedProfileRecord extRo = new ManagedProfileRecord(
            new ProfileAlias("ex_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            true, Setting.given("svc/k"), null, null, null, NOW
        );
        ManagedProfileRecord extRw = new ManagedProfileRecord(
            new ProfileAlias("ex_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_WRITE, TtyMode.TTY),
            true, Setting.given("svc/k"), null, null, null, NOW
        );
        ManagedProfileRecord ext2Ro = new ManagedProfileRecord(
            new ProfileAlias("ex2_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord ext2Rw = new ManagedProfileRecord(
            new ProfileAlias("ex2_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord otherHostRw = new ManagedProfileRecord(
            new ProfileAlias("other_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("other.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord hijackRo = new ManagedProfileRecord(
            new ProfileAlias("hijack_ro"), new TargetId("other_owner"), TargetOrigin.MANAGED,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        // Existing target with desktop settings & credentialRevision = v2 to test preservation & revision bump collision
        io.github.jaeseongs95.opermand.domain.target.Target deskTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("desknode"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Desk"),
            new ProfileAlias("ex_ro"), new ProfileAlias("ex_rw"), new ProfileAlias("v2"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(), new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.ManagedXvnc(
                io.github.jaeseongs95.opermand.domain.target.Toggle.ON,
                new io.github.jaeseongs95.opermand.domain.target.DesktopGeometry(1280, 720)),
            Setting.unset()
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(
            1L, NOW, List.of(extRo, extRw, ext2Ro, ext2Rw, otherHostRw, hijackRo),
            List.of(new ManagedTargetRecord(deskTarget, TargetOrigin.MANAGED, NOW))
        );
        InMemoryTargetStore store = new InMemoryTargetStore();
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        MemorySecretStore secretStore = new MemorySecretStore();

        TargetManagementService svc = new TargetManagementService(
            registry, store, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(2L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        svc.run();

        // Bad targetId chars, blank/bad profile aliases, control chars in host, mismatched existing profiles -> INVALID_CONFIG
        for (TargetManagementPort.AttachTargetCommand bad : List.of(
            directAttach(1L, "BAD_UPPER", "h.internal", null, null),
            directAttach(1L, "ctlhost", "bad\u0001host", null, null),
            new TargetManagementPort.AttachTargetCommand(
                1L, "ex1", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, "   ", "ex_rw", null, null, null, null, null, null),
            new TargetManagementPort.AttachTargetCommand(
                1L, "ex2", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, "BAD!ALIAS", "ex_rw", null, null, null, null, null, null),
            new TargetManagementPort.AttachTargetCommand(
                1L, "ex3", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, "ex_ro", "other_rw", null, null, null, null, null, null)
        )) {
            assertThatThrownBy(() -> svc.attach(bad, "owner"))
                .extracting(e -> ((TargetManagementException) e).error())
                .isEqualTo(TargetManagementError.INVALID_CONFIG);
        }

        // Preserve desktop settings on Linux->Linux update + switch profiles (bumps v2 -> v3 safely)
        var deskUpdated = svc.update(new TargetId("desknode"), new TargetManagementPort.UpdateTargetCommand(
            1L, "Desk Renamed", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex2_ro", "ex2_rw", "/srv", null, null, null, null, null
        ), "owner");
        assertThat(deskUpdated.version()).isEqualTo(2L);
        assertThat(deskUpdated.target().credentialRevision()).isEqualTo("v3");

        // Attach 'hijack' using existing profiles then attempt switch to DIRECT while 'hijack_ro' belongs to other_owner -> PROFILE_IN_USE
        svc.attach(new TargetManagementPort.AttachTargetCommand(
            2L, "hijack", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "ex_ro", "ex_rw", null, null, null, null, null, null), "owner");
        assertThatThrownBy(() -> svc.update(new TargetId("hijack"), new TargetManagementPort.UpdateTargetCommand(
            3L, null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY, "~/.ssh/id", "/srv", true, "svc/k", true,
            null, null, null, null, null, null, null, null, "/srv", null, null, null, null, null
        ), "owner"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.PROFILE_IN_USE);

        // Simulate concurrent advanceVersion() failure -> REVISION_CONFLICT
        ManagedTargetStore racingCasStore = new ManagedTargetStore() {
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() { return store.loadAll(); }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return false; }
            @Override public void upsertProfile(ManagedProfileRecord profile) {}
            @Override public void upsertTarget(ManagedTargetRecord target) {}
            @Override public void deleteTarget(TargetId id) {}
            @Override public void deleteProfile(ProfileAlias alias) {}
        };
        TargetManagementService casSvc = new TargetManagementService(
            registry, racingCasStore, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        casSvc.run();
        assertThatThrownBy(() -> casSvc.attach(directAttach(3L, "race1", "h.internal", null, null), "owner"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.REVISION_CONFLICT);

        // Lazy init via testConnection(), inferred profileMode on update (DIRECT & EXISTING_PROFILES),
        // default profileMode=null & auth=null on attach, secret REPLACE over existing & CLEAR over absent,
        // and concurrent ALREADY_EXISTS inside transaction.
        InMemoryTargetStore lazyStore = new InMemoryTargetStore();
        LiveTargetRegistry lazyRegistry = new LiveTargetRegistry(seed, new Sha256Digester());
        MemorySecretStore lazySecrets = new MemorySecretStore();
        TargetManagementService lazySvc = new TargetManagementService(
            lazyRegistry, lazyStore, lazySecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(3L),
            _ -> {}, new InMemoryTxManager(lazyStore), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        assertThat(lazySvc.testConnection(new TargetId("desknode"), "owner").reachable()).isTrue();

        // Attach with null profileMode (defaults to DIRECT), null auth (defaults to KEY), tty=true on Linux, and stored privateKey
        var inferredDirect = lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
            1L, "dirauto", null, TargetOs.LINUX, true, null,
            "dir.internal", 22, "ops", PIN, null, null,
            "~/.ssh/id", "/srv", false, null, true,
            SecretValue.of("pem-v1"), null, null, null, null,
            "/srv", "/usr/bin/python3", null, null, 4, 2
        ), "owner");
        assertThat(inferredDirect.version()).isEqualTo(2L);
        assertThat(lazySecrets.stored).hasSize(2);

        // Update with null profileMode infers DIRECT, replaces existing privateKey (pruning old secret IDs),
        // clears absent password (no-op), toggles cert & keychainEntry
        var directUpdated = lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            2L, "Dir Auto", TargetOs.LINUX, true, null,
            "dir.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            "~/.ssh/id", "/srv", true, "kc/entry", false,
            SecretUpdateAction.REPLACE, SecretValue.of("pem-v2"), SecretUpdateAction.CLEAR, null, SecretUpdateAction.KEEP, null,
            null, null, "/srv", "/usr/bin/python3", null, null, 4, 2
        ), "owner");
        assertThat(directUpdated.version()).isEqualTo(3L);
        assertThat(directUpdated.target().profileMode()).isEqualTo("direct");
        assertThat(directUpdated.target().hasStoredKey()).isTrue();
        assertThat(lazySecrets.stored).hasSize(2);

        // Update desknode with null profileMode infers EXISTING_PROFILES and switches only readProfile
        var inferredExisting = lazySvc.update(new TargetId("desknode"), new TargetManagementPort.UpdateTargetCommand(
            3L, "Desk", TargetOs.LINUX, true, null,
            null, 22, null, null, null, null,
            null, null, false, null, false,
            null, null, null, null, null, null,
            "ex2_ro", "ex_rw", null, null, null, null, null, null
        ), "owner");
        assertThat(inferredExisting.version()).isEqualTo(4L);
        assertThat(inferredExisting.target().profileMode()).isEqualTo("existing");

        // Boundary validation rejections: port 0, blank host, Linux with windowsPython, maxConcurrency 0,
        // REPLACE with empty SecretValue, and version < 1
        assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
            4L, "p0", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h.internal", 0, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.attach(directAttach(4L, "blankh", "   ", null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        for (String hiddenOnly : List.of("\n\r\t", "\uFEFF", "\u2028", "\u2029", "\u202E")) {
            assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
                4L, "hiddendn", hiddenOnly, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null), "o"))
                .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
            assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
                4L, "hiddenvia", "Hidden Via", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, hiddenOnly, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null), "o"))
                .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
            assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
                4L, "hiddenkr", "Hidden KR", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                hiddenOnly, null, false, null, false, null, null, null, null, null, null, null, null, null, null, null), "o"))
                .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
            assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
                4L, "hiddenpy", "Hidden PY", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
                null, null, false, null, false, null, null, null, null, null, null, null, hiddenOnly, null, null, null), "o"))
                .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        }
        assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
            4L, "winpy", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, false, null, null, null, null, null, null, null, null, "C:\\Python\\python.exe", null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.attach(new TargetManagementPort.AttachTargetCommand(
            4L, "zeroC", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
            "h.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, false, null, null, null, null, null, null, null, null, null, null, 0), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Dir", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "dir.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, false,
            SecretUpdateAction.REPLACE, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.detach(new TargetId("dirauto"), 0L, "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.REVISION_CONFLICT);

        // Self-jump rejection, EXISTING-mode missing/duplicate profile validation, direct-to-existing profile cleanup, and no-op direct update
        assertThatThrownBy(() -> lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Dir", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "dir.internal", 22, "ops", PIN, "dirauto_ro", AuthMethod.KEY,
            null, null, false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Dir", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex_ro", "ex_ro", null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Dir", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex_ro", "no_such_rw", null, null, null, null, null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error()).isEqualTo(TargetManagementError.INVALID_CONFIG);

        // No-op direct update preserves credentialRevision, then switching direct -> existing cleans up previously owned profiles
        var noOpDir = lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Dir Renamed", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "dir.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null), "o");
        assertThat(noOpDir.version()).isEqualTo(5L);
        var switchedToExisting = lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            5L, "Dir Existing", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex_ro", "ex_rw", null, null, null, null, null, null), "o");
        assertThat(switchedToExisting.version()).isEqualTo(6L);
        assertThat(switchedToExisting.target().profileMode()).isEqualTo("existing");
        // Existing-mode update keeping identical profiles preserves credentialRevision
        var keepExisting = lazySvc.update(new TargetId("dirauto"), new TargetManagementPort.UpdateTargetCommand(
            6L, "Dir Existing 2", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex_ro", "ex_rw", null, null, null, null, null, null), "o");
        assertThat(keepExisting.version()).isEqualTo(7L);

        // Concurrent attach race: target appears inside DB transaction after pre-check -> ALREADY_EXISTS
        AtomicInteger loadCount = new AtomicInteger();
        ManagedTargetStore racingDupStore = new ManagedTargetStore() {
            @Override public boolean isInitialized() { return lazyStore.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() {
                ManagedTargetSnapshot base = lazyStore.loadAll();
                if (loadCount.incrementAndGet() >= 2) {
                    var extra = new ArrayList<>(base.targets());
                    extra.add(new ManagedTargetRecord(
                        new io.github.jaeseongs95.opermand.domain.target.Target(
                            new TargetId("racedup"),
                            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Race"),
                            new ProfileAlias("ex_ro"), new ProfileAlias("ex_rw"), new ProfileAlias("v1"),
                            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
                            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
                            Setting.unset(), new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
                            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
                            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop(),
                            Setting.unset()
                        ), TargetOrigin.MANAGED, NOW));
                    return new ManagedTargetSnapshot(base.version(), base.updatedAt(), base.profiles(), extra);
                }
                return base;
            }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { lazyStore.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return true; }
            @Override public void upsertProfile(ManagedProfileRecord profile) {}
            @Override public void upsertTarget(ManagedTargetRecord target) {}
            @Override public void deleteTarget(TargetId id) {}
            @Override public void deleteProfile(ProfileAlias alias) {}
        };
        TargetManagementService dupSvc = new TargetManagementService(
            lazyRegistry, racingDupStore, lazySecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(lazyStore), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        dupSvc.run();
        loadCount.set(0);
        assertThatThrownBy(() -> dupSvc.attach(directAttach(7L, "racedup", "h.internal", null, null), "o"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.ALREADY_EXISTS);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0491")
    @Test
    @DisplayName("evicts transitive 3-hop jump dependents, validates readProfile jump chains, and isolates deleteSecretsBestEffort failures")
    void evictsTransitiveJumpDependentsAndIsolatesSecretDeleteFailures() {
        ManagedProfileRecord j1 = new ManagedProfileRecord(
            new ProfileAlias("j1"), null, TargetOrigin.MANAGED,
            new ConnectionProfile("j1.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord j2 = new ManagedProfileRecord(
            new ProfileAlias("j2"), null, TargetOrigin.MANAGED,
            new ConnectionProfile("j2.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j1")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord j3 = new ManagedProfileRecord(
            new ProfileAlias("j3"), null, TargetOrigin.MANAGED,
            new ConnectionProfile("j3.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j2")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord leafRo = new ManagedProfileRecord(
            new ProfileAlias("leaf_ro"), new TargetId("leaf"), TargetOrigin.MANAGED,
            new ConnectionProfile("leaf.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j3")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord leafRw = new ManagedProfileRecord(
            new ProfileAlias("leaf_rw"), new TargetId("leaf"), TargetOrigin.MANAGED,
            new ConnectionProfile("leaf.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("j3")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        io.github.jaeseongs95.opermand.domain.target.Target leafTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("leaf"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Leaf"),
            new ProfileAlias("leaf_ro"), new ProfileAlias("leaf_rw"), new ProfileAlias("rev1"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(), new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop(),
            Setting.unset()
        );
        TargetSecretStore throwingDeleteSecrets = new TargetSecretStore() {
            @Override public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
                return alias.value() + "-" + kind.name();
            }
            @Override public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
                return new SecretResolution.Missing();
            }
            @Override public void deleteIfExists(String secretId) {
                throw new IllegalStateException("simulated secret store IO failure");
            }
        };
        ManagedProfileRecord j1Holder = new ManagedProfileRecord(
            new ProfileAlias("j1_ro"), new TargetId("bastion"), TargetOrigin.MANAGED,
            new ConnectionProfile("j1.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        io.github.jaeseongs95.opermand.domain.target.Target bastionTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("bastion"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Bastion"),
            new ProfileAlias("j1_ro"), new ProfileAlias("j1"), new ProfileAlias("rev1"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(), new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop(),
            Setting.unset()
        );
        ManagedTargetSnapshot fullSeed = new ManagedTargetSnapshot(1L, NOW, List.of(j1Holder, j1, j2, j3, leafRo, leafRw),
            List.of(new ManagedTargetRecord(bastionTarget, TargetOrigin.MANAGED, NOW), new ManagedTargetRecord(leafTarget, TargetOrigin.MANAGED, NOW)));
        LiveTargetRegistry registry = new LiveTargetRegistry(fullSeed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        List<ProfileAlias> evicted = new ArrayList<>();
        TargetManagementService svc = new TargetManagementService(
            registry, store, throwingDeleteSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            evicted::add,
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(5L),
            _ -> {},
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            fullSeed
        );
        svc.run();

        // Updating bastion rotates j1 -> transitive dependents j2, j3, leaf_ro, leaf_rw must ALL be evicted
        svc.update(new TargetId("bastion"), new TargetManagementPort.UpdateTargetCommand(
            1L, "Bastion Edited", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "j1_ro", "j1", null, null, null, null, null, null
        ), "owner-1");
        assertThat(evicted).contains(new ProfileAlias("j1"), new ProfileAlias("j2"), new ProfileAlias("j3"),
            new ProfileAlias("leaf_ro"), new ProfileAlias("leaf_rw"));

        // Invalid readProfile cycle in EXISTING_PROFILES mode must be refused before DB write
        ManagedProfileRecord cyc1 = new ManagedProfileRecord(
            new ProfileAlias("cyc1"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("cyc.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("cyc2")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord cyc2 = new ManagedProfileRecord(
            new ProfileAlias("cyc2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("cyc2.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("cyc1")),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedProfileRecord okRw = new ManagedProfileRecord(
            new ProfileAlias("cyc_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("cyc.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW);
        ManagedTargetSnapshot cycSeed = new ManagedTargetSnapshot(1L, NOW, List.of(cyc1, cyc2, okRw), List.of());
        InMemoryTargetStore cycStore = new InMemoryTargetStore();
        TargetManagementService cycSvc = new TargetManagementService(
            new LiveTargetRegistry(cycSeed, new Sha256Digester()), cycStore, throwingDeleteSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(cycStore), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), cycSeed
        );
        cycSvc.run();
        assertThatThrownBy(() -> cycSvc.attach(new TargetManagementPort.AttachTargetCommand(
            1L, "cyctgt", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "cyc1", "cyc_rw", null, null, null, null, null, null
        ), "owner-1")).isInstanceOf(TargetManagementException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0492")
    @Test
    @DisplayName("isolates secret deletion errors on detach, rejects dangling jumps/write-alias collisions/missing readProfile, and handles partial-owner & ro-secret views")
    void coversSecretDeleteIsolationDanglingJumpMissingPostCommitAndProfileReuseEdges() {
        ManagedProfileRecord onlyRw = new ManagedProfileRecord(
            new ProfileAlias("onlyrw_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("rw.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord sharedRo = new ManagedProfileRecord(
            new ProfileAlias("shared_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("shared.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.PASSWORD, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord danglingJumpRo = new ManagedProfileRecord(
            new ProfileAlias("dangling_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("shared.internal", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("ghost_hop")),
                AuthMethod.PASSWORD, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord sharedRw = new ManagedProfileRecord(
            new ProfileAlias("shared_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("shared.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.PASSWORD, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        // Target 'mixed' owns its readProfile (with ro-only stored secrets) while using an unowned writeProfile
        ManagedProfileRecord mixedRo = new ManagedProfileRecord(
            new ProfileAlias("mixed_ro"), new TargetId("mixed"), TargetOrigin.MANAGED,
            new ConnectionProfile("mixed.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), "k-ro", "p-ro", "ph-ro", NOW
        );
        ManagedProfileRecord mixedRw = new ManagedProfileRecord(
            new ProfileAlias("mixed_ext_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("mixed.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        io.github.jaeseongs95.opermand.domain.target.Target mixedTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("mixed"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Mixed"),
            new ProfileAlias("mixed_ro"), new ProfileAlias("mixed_ext_rw"), new ProfileAlias("v1"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop(),
            Setting.unset()
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(
            1L, NOW,
            List.of(onlyRw, sharedRo, danglingJumpRo, sharedRw, mixedRo, mixedRw),
            List.of(new ManagedTargetRecord(mixedTarget, TargetOrigin.MANAGED, NOW))
        );
        InMemoryTargetStore store = new InMemoryTargetStore();
        AtomicInteger deleteAttempts = new AtomicInteger();
        TargetSecretStore throwingDeleteSecrets = new TargetSecretStore() {
            @Override
            public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
                return alias.value() + "-" + kind.name();
            }

            @Override
            public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
                return new SecretResolution.Missing();
            }

            @Override
            public void deleteIfExists(String secretId) {
                deleteAttempts.incrementAndGet();
                throw new IllegalStateException("simulated secret delete failure");
            }
        };
        TargetManagementService svc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), store, throwingDeleteSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(4L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        svc.run();

        // 1. list() presents mixed target with ro-only stored secrets
        var inventory = svc.list();
        assertThat(inventory.targets()).anySatisfy(view -> {
            assertThat(view.id()).isEqualTo("mixed");
            assertThat(view.profileMode()).isEqualTo("existing");
            assertThat(view.hasStoredKey()).isTrue();
            assertThat(view.hasStoredPassword()).isTrue();
            assertThat(view.hasStoredPassphrase()).isTrue();
            assertThat(view.trustedHostKey()).isEqualTo(PIN);
        });

        // 2. Updating 'mixed' with null profileMode infers EXISTING_PROFILES because rw is not owned by 'mixed'
        var mixedUpdated = svc.update(new TargetId("mixed"), new TargetManagementPort.UpdateTargetCommand(
            1L, "Mixed Updated", TargetOs.LINUX, true, null,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "shared_ro", "shared_rw", null, null, null, null, null, null
        ), "owner");
        assertThat(mixedUpdated.version()).isEqualTo(2L);
        assertThat(mixedUpdated.target().profileMode()).isEqualTo("existing");
        // Switching away from mixed_ro triggered best-effort deletion of its 3 secrets despite store exceptions
        assertThat(deleteAttempts.get()).isGreaterThanOrEqualTo(3);

        // 3. Attach + detach direct target with stored secret succeeds even when secretStore.deleteIfExists throws
        var ephemeral = svc.attach(directAttach(2L, "ephem", "ephem.internal", null, SecretValue.of("pw-ephem")), "owner");
        assertThat(ephemeral.version()).isEqualTo(3L);
        int beforeDetachDeletes = deleteAttempts.get();
        var detached = svc.detach(new TargetId("ephem"), 3L, "owner");
        assertThat(detached.version()).isEqualTo(4L);
        assertThat(deleteAttempts.get()).isGreaterThan(beforeDetachDeletes);

        // 4. Direct attach where ONLY writeAlias ('onlyrw_rw') already exists -> PROFILE_IN_USE
        assertThatThrownBy(() -> svc.attach(directAttach(4L, "onlyrw", "rw.internal", null, null), "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.PROFILE_IN_USE);

        // 5. EXISTING_PROFILES attach with dangling jump profile -> INVALID_CONFIG ("Unknown jump SSH profile")
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            4L, "dang", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "dangling_ro", "shared_rw", null, null, null, null, null, null
        ), "owner"))
            .isInstanceOf(TargetManagementException.class)
            .hasMessageContaining("Unknown jump SSH profile")
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.INVALID_CONFIG);

        // 6. Missing readProfile (while writeProfile exists) on both attach and update -> INVALID_CONFIG
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            4L, "missro", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "no_such_ro", "shared_rw", null, null, null, null, null, null
        ), "owner"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.INVALID_CONFIG);
        assertThatThrownBy(() -> svc.update(new TargetId("mixed"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Mixed", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "no_such_ro", "shared_rw", null, null, null, null, null, null
        ), "owner"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.INVALID_CONFIG);

        // 7. Borrower referencing ONLY owner2_rw as writeProfile (with shared_ro as readProfile) blocks detach
        svc.attach(directAttach(4L, "owner2", "shared.internal", null, null), "owner");
        svc.attach(new TargetManagementPort.AttachTargetCommand(
            5L, "borrower2", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "shared_ro", "owner2_rw", null, null, null, null, null, null
        ), "owner");
        assertThatThrownBy(() -> svc.detach(new TargetId("owner2"), 6L, "owner"))
            .extracting(e -> ((TargetManagementException) e).error())
            .isEqualTo(TargetManagementError.PROFILE_IN_USE);

        // 8. Store that drops the inserted target before returning committed snapshot triggers IllegalStateException
        ManagedTargetStore droppingStore = new ManagedTargetStore() {
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() { return store.loadAll(); }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return true; }
            @Override public void upsertProfile(ManagedProfileRecord profile) {}
            @Override public void upsertTarget(ManagedTargetRecord target) {}
            @Override public void deleteTarget(TargetId id) {}
            @Override public void deleteProfile(ProfileAlias alias) {}
        };
        TargetManagementService droppingSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), droppingStore, throwingDeleteSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        droppingSvc.run();
        assertThatThrownBy(() -> droppingSvc.attach(directAttach(6L, "dropped", "d.internal", null, null), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("missing after commit");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0493")
    @Test
    @DisplayName("tracks direct-mode field changes, keeps retained owned profiles on mode switch, resets incompatible desktop on OS change, and enforces null/blank/length bounds")
    void coversDirectUpdateChangeDetectionDesktopOsResetAndInputBoundaryBranches() {
        ManagedProfileRecord extRo = new ManagedProfileRecord(
            new ProfileAlias("ex_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord extRw1 = new ManagedProfileRecord(
            new ProfileAlias("ex_rw1"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord extRw2 = new ManagedProfileRecord(
            new ProfileAlias("ex_rw2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        io.github.jaeseongs95.opermand.domain.target.Target deskTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("deskreset"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Desk Reset"),
            new ProfileAlias("ex_ro"), new ProfileAlias("ex_rw1"), new ProfileAlias("v1"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.ManagedXvnc(
                io.github.jaeseongs95.opermand.domain.target.Toggle.ON,
                new io.github.jaeseongs95.opermand.domain.target.DesktopGeometry(1280, 720)),
            Setting.unset()
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(
            1L, NOW, List.of(extRo, extRw1, extRw2),
            List.of(new ManagedTargetRecord(deskTarget, TargetOrigin.MANAGED, NOW))
        );
        InMemoryTargetStore store = new InMemoryTargetStore();
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        MemorySecretStore secrets = new MemorySecretStore();
        TargetManagementService svc = new TargetManagementService(
            registry, store, secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {}, new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        svc.run();

        // 1. Update deskreset switching ONLY writeProfile (ex_rw1 -> ex_rw2) and changing OS LINUX -> WINDOWS resets incompatible ManagedXvnc desktop
        var osReset = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            1L, "Desk Win", TargetOs.WINDOWS, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "ex_ro", "ex_rw2", null, null, "   ", "   ", null, null
        ), null);
        assertThat(osReset.version()).isEqualTo(2L);
        assertThat(osReset.target().credentialRevision()).isEqualTo("v2");
        assertThat(osReset.target().os()).isEqualTo("windows");

        // 2. Switch EXISTING_PROFILES target -> DIRECT mode (existingRo == null && existingRw == null)
        var toDirect = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            2L, "   ", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, "   ", AuthMethod.KEY,
            "   ", null, false, null, false,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, "   ", "   ", null, null, null, null
        ), null);
        assertThat(toDirect.version()).isEqualTo(3L);
        assertThat(toDirect.target().profileMode()).isEqualTo("direct");
        assertThat(toDirect.target().displayName()).isEqualTo("deskreset");
        String revAfterDirect = toDirect.target().credentialRevision();

        // 3. Direct updates toggling ONLY tty, ONLY cert, ONLY keychainEntry, password REPLACE, and passphrase REPLACE/CLEAR each bump credentialRevision
        var ttyChanged = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            3L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, false, null, true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(ttyChanged.target().credentialRevision()).isNotEqualTo(revAfterDirect);

        var certChanged = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            4L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, true, null, true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(certChanged.target().credentialRevision()).isNotEqualTo(ttyChanged.target().credentialRevision());

        var kcChanged = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            5L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, true, "kc/new", true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(kcChanged.target().credentialRevision()).isNotEqualTo(certChanged.target().credentialRevision());

        var pwReplaced = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            6L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, true, "kc/new", true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.REPLACE, SecretValue.of("pw-new"), SecretUpdateAction.KEEP, null,
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(pwReplaced.target().hasStoredPassword()).isTrue();

        var phraseReplaced = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            7L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, true, "kc/new", true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.REPLACE, SecretValue.of("ph-new"),
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(phraseReplaced.target().hasStoredPassphrase()).isTrue();

        var phraseCleared = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            8L, "Desk", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ex.internal", 22, "ops", PIN, null, AuthMethod.KEY,
            null, null, true, "kc/new", true,
            SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null, SecretUpdateAction.CLEAR, null,
            null, null, null, null, null, null, null, null
        ), "owner");
        assertThat(phraseCleared.target().hasStoredPassphrase()).isFalse();

        // 4. Switch DIRECT -> EXISTING_PROFILES keeping owned 'deskreset_ro' while dropping 'deskreset_rw'
        var keepOneOwned = svc.update(new TargetId("deskreset"), new TargetManagementPort.UpdateTargetCommand(
            9L, "Desk Hybrid", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null,
            "deskreset_ro", "ex_rw1", null, null, null, null, null, null
        ), "owner");
        assertThat(keepOneOwned.version()).isEqualTo(10L);
        assertThat(keepOneOwned.target().readProfile()).isEqualTo("deskreset_ro");

        // 5. Direct Windows target with tty=false and blank optional fields succeeds
        var winDirect = svc.attach(new TargetManagementPort.AttachTargetCommand(
            10L, "windir", "   ", TargetOs.WINDOWS, true, ProfileMode.DIRECT,
            "win.internal", 22, "ops", PIN, "   ", AuthMethod.KEY,
            "   ", "   ", false, "   ", false,
            null, null, null, null, null,
            "   ", "   ", "C:\\Work", "C:\\Python\\python.exe", 10, 5
        ), null);
        assertThat(winDirect.version()).isEqualTo(11L);
        assertThat(winDirect.target().os()).isEqualTo("windows");

        // 6. Null targetId, null readProfile, out-of-range capacities, null/too-long host, and control-char keyRef rejected
        for (TargetManagementPort.AttachTargetCommand invalid : List.of(
            directAttach(11L, null, "h.internal", null, null),
            new TargetManagementPort.AttachTargetCommand(
                11L, "nread", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null, null, null, false, null, false,
                null, null, null, null, "ex_rw1", null, null, null, null, null, null),
            new TargetManagementPort.AttachTargetCommand(
                11L, "qzero", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
                null, null, null, null, null, null, null, null, null, 0, null),
            new TargetManagementPort.AttachTargetCommand(
                11L, "cmax", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, null, null, false, null, false,
                null, null, null, null, null, null, null, null, null, null, 1001),
            directAttach(11L, "nullh", null, null, null),
            directAttach(11L, "longh", "a".repeat(254), null, null),
            new TargetManagementPort.AttachTargetCommand(
                11L, "ctlref", null, TargetOs.LINUX, true, ProfileMode.DIRECT,
                "h.internal", 22, "ops", PIN, null, AuthMethod.KEY, "bad\u0007ref", null, false, null, false,
                null, null, null, null, null, null, null, null, null, null, null)
        )) {
            assertThatThrownBy(() -> svc.attach(invalid, "owner"))
                .isInstanceOf(TargetManagementException.class)
                .extracting(e -> ((TargetManagementException) e).error())
                .isEqualTo(TargetManagementError.INVALID_CONFIG);
        }

        // 7. Wrapped IllegalArgumentException causes are preserved on TargetManagementException
        assertThatThrownBy(() -> svc.attach(directAttach(11L, "bad target id!", "h.internal", null, null), "owner"))
            .isInstanceOfSatisfying(TargetManagementException.class, ex -> {
                assertThat(ex.error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
                assertThat(ex.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            11L, "badalias", null, TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, "bad alias!", "ex_rw1", null, null, null, null, null, null), "owner"))
            .isInstanceOfSatisfying(TargetManagementException.class, ex -> {
                assertThat(ex.error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
                assertThat(ex.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0494")
    @Test
    @DisplayName("preserves committed secrets on post-commit failures, isolates eviction errors, exposes enum wire values, and truncates surrogate actor keys safely")
    void preservesCommittedSecretsOnPostCommitFailureAndIsolatesEviction() {
        assertThat(TargetOrigin.BOOTSTRAP.wire()).isEqualTo("bootstrap");
        assertThat(TargetOrigin.MANAGED.wire()).isEqualTo("managed");
        assertThat(ProfileMode.DIRECT.wire()).isEqualTo("direct");
        assertThat(ProfileMode.EXISTING_PROFILES.wire()).isEqualTo("existing");

        InMemoryTargetStore store = new InMemoryTargetStore();
        MemorySecretStore secrets = new MemorySecretStore();
        List<AuditEvent> audits = new ArrayList<>();
        AtomicBoolean failEvict = new AtomicBoolean();
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(), List.of());

        TargetManagementService svc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()),
            store,
            secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            alias -> {
                if (failEvict.get()) {
                    throw new IllegalStateException("evict boom for " + alias.value());
                }
            },
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(2L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        svc.run();

        // 1. Surrogate pair at char index 127 in actor correlation key must not produce a broken lone high surrogate
        String actorWithBoundaryEmoji = "a".repeat(AuditEvent.MAX_CORRELATION_KEY_CHARS - 1) + "\uD83D\uDE00";
        var attached = svc.attach(directAttach(1L, "postok", "ok.internal", null, SecretValue.of("pw-initial")), actorWithBoundaryEmoji);
        assertThat(attached.version()).isEqualTo(2L);
        assertThat(audits.getLast().correlationKey()).hasSize(AuditEvent.MAX_CORRELATION_KEY_CHARS - 1);
        assertThat(secrets.stored).hasSize(2);

        // 2. Post-commit eviction failure during update is isolated: obsolete secrets are cleaned and new secrets remain intact
        failEvict.set(true);
        java.util.Set<String> beforeUpdateSecretIds = java.util.Set.copyOf(secrets.stored.keySet());
        var updated = svc.update(new TargetId("postok"), new TargetManagementPort.UpdateTargetCommand(
            2L, "Post OK", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "ok.internal", 22, "ops", PIN, null, AuthMethod.PASSWORD,
            null, "/srv", false, null, false,
            SecretUpdateAction.KEEP, null,
            SecretUpdateAction.REPLACE, SecretValue.of("pw-rotated"),
            SecretUpdateAction.KEEP, null,
            null, null, "/srv", "/usr/bin/python3", null, null, 12, 4
        ), "owner");
        assertThat(updated.version()).isEqualTo(3L);
        assertThat(secrets.stored).hasSize(2);
        assertThat(secrets.stored.keySet()).doesNotContainAnyElementsOf(beforeUpdateSecretIds);
        assertThat(secrets.stored.values()).containsExactlyInAnyOrder("postok_ro:PASSWORD", "postok_rw:PASSWORD");

        // 3. Post-commit eviction failure during detach is isolated: owned secrets are still deleted
        var detached = svc.detach(new TargetId("postok"), 3L, "owner");
        assertThat(detached.version()).isEqualTo(4L);
        assertThat(secrets.stored).isEmpty();
        failEvict.set(false);

        // 4. Post-commit failure on attach (snapshot omits target after commit) must NEVER delete committed createdSecrets
        ManagedTargetStore postCommitDroppingAttachStore = new ManagedTargetStore() {
            private boolean committedWrite;
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() {
                ManagedTargetSnapshot snap = store.loadAll();
                if (!committedWrite) {
                    return snap;
                }
                return new ManagedTargetSnapshot(snap.version(), snap.updatedAt(), snap.profiles(),
                    snap.targets().stream().filter(t -> !t.target().id().equals(new TargetId("keepsec"))).toList());
            }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return store.advanceVersion(expectedVersion, at); }
            @Override public void upsertProfile(ManagedProfileRecord profile) { store.upsertProfile(profile); }
            @Override public void upsertTarget(ManagedTargetRecord target) {
                store.upsertTarget(target);
                committedWrite = true;
            }
            @Override public void deleteTarget(TargetId id) { store.deleteTarget(id); }
            @Override public void deleteProfile(ProfileAlias alias) { store.deleteProfile(alias); }
        };
        TargetManagementService attachPostFailSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()),
            postCommitDroppingAttachStore,
            secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        attachPostFailSvc.run();
        assertThatThrownBy(() -> attachPostFailSvc.attach(
            directAttach(4L, "keepsec", "keep.internal", null, SecretValue.of("pw-committed-attach")), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("missing after commit");
        assertThat(secrets.stored).hasSize(2);
        assertThat(secrets.stored.values()).containsExactlyInAnyOrder("keepsec_ro:PASSWORD", "keepsec_rw:PASSWORD");
        java.util.Set<String> keepSecAttachIds = java.util.Set.copyOf(secrets.stored.keySet());

        // 5. Post-commit failure on update (after obsolete secrets cleanup) must NEVER delete committed createdSecrets
        ManagedTargetStore postCommitDroppingUpdateStore = new ManagedTargetStore() {
            private boolean committedUpdate;
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() {
                ManagedTargetSnapshot snap = store.loadAll();
                if (!committedUpdate) {
                    return snap;
                }
                return new ManagedTargetSnapshot(snap.version(), snap.updatedAt(), snap.profiles(),
                    snap.targets().stream().filter(t -> !t.target().id().equals(new TargetId("keepsec"))).toList());
            }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return store.advanceVersion(expectedVersion, at); }
            @Override public void upsertProfile(ManagedProfileRecord profile) { store.upsertProfile(profile); }
            @Override public void upsertTarget(ManagedTargetRecord target) {
                store.upsertTarget(target);
                committedUpdate = true;
            }
            @Override public void deleteTarget(TargetId id) { store.deleteTarget(id); }
            @Override public void deleteProfile(ProfileAlias alias) { store.deleteProfile(alias); }
        };
        TargetManagementService updatePostFailSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()),
            postCommitDroppingUpdateStore,
            secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        updatePostFailSvc.run();
        assertThatThrownBy(() -> updatePostFailSvc.update(new TargetId("keepsec"), new TargetManagementPort.UpdateTargetCommand(
            5L, "Keep Sec Updated", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "keep.internal", 22, "ops", PIN, null, AuthMethod.PASSWORD,
            null, "/srv", false, null, false,
            SecretUpdateAction.KEEP, null,
            SecretUpdateAction.REPLACE, SecretValue.of("pw-committed-update"),
            SecretUpdateAction.KEEP, null,
            null, null, "/srv", "/usr/bin/python3", null, null, 12, 4
        ), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("missing after commit");
        assertThat(secrets.stored).hasSize(2);
        assertThat(secrets.stored.keySet()).doesNotContainAnyElementsOf(keepSecAttachIds);
        assertThat(secrets.stored.values()).containsExactlyInAnyOrder("keepsec_ro:PASSWORD", "keepsec_rw:PASSWORD");

        // 6. Post-commit registry.publish failure on attach (missing profile in returned snapshot) must NEVER delete committed createdSecrets
        ManagedTargetStore publishFailingAttachStore = new ManagedTargetStore() {
            private boolean committedWrite;
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() {
                ManagedTargetSnapshot snap = store.loadAll();
                if (!committedWrite) {
                    return snap;
                }
                return new ManagedTargetSnapshot(
                    snap.version(),
                    snap.updatedAt(),
                    snap.profiles().stream().filter(p -> !p.alias().equals(new ProfileAlias("pubfail_ro"))).toList(),
                    snap.targets()
                );
            }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return store.advanceVersion(expectedVersion, at); }
            @Override public void upsertProfile(ManagedProfileRecord profile) { store.upsertProfile(profile); }
            @Override public void upsertTarget(ManagedTargetRecord target) {
                store.upsertTarget(target);
                committedWrite = true;
            }
            @Override public void deleteTarget(TargetId id) { store.deleteTarget(id); }
            @Override public void deleteProfile(ProfileAlias alias) { store.deleteProfile(alias); }
        };
        TargetManagementService publishFailAttachSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()),
            publishFailingAttachStore,
            secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        publishFailAttachSvc.run();
        assertThatThrownBy(() -> publishFailAttachSvc.attach(
            directAttach(6L, "pubfail", "pubfail.internal", null, SecretValue.of("pw-publish-attach")), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unknown SSH profile");
        assertThat(secrets.stored.values()).contains("pubfail_ro:PASSWORD", "pubfail_rw:PASSWORD");
        java.util.Set<String> pubFailAttachIds = secrets.stored.entrySet().stream()
            .filter(e -> e.getValue().startsWith("pubfail_"))
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());
        assertThat(pubFailAttachIds).hasSize(2);

        // 7. Post-commit registry.publish failure on update must NEVER delete newly committed createdSecrets
        ManagedTargetStore publishFailingUpdateStore = new ManagedTargetStore() {
            private boolean committedUpdate;
            @Override public boolean isInitialized() { return store.isInitialized(); }
            @Override public ManagedTargetSnapshot loadAll() {
                ManagedTargetSnapshot snap = store.loadAll();
                if (!committedUpdate) {
                    return snap;
                }
                return new ManagedTargetSnapshot(
                    snap.version(),
                    snap.updatedAt(),
                    snap.profiles().stream().filter(p -> !p.alias().equals(new ProfileAlias("pubfail_rw"))).toList(),
                    snap.targets()
                );
            }
            @Override public void initializeSeed(ManagedTargetSnapshot initial) { store.initializeSeed(initial); }
            @Override public boolean advanceVersion(long expectedVersion, Instant at) { return store.advanceVersion(expectedVersion, at); }
            @Override public void upsertProfile(ManagedProfileRecord profile) { store.upsertProfile(profile); }
            @Override public void upsertTarget(ManagedTargetRecord target) {
                store.upsertTarget(target);
                committedUpdate = true;
            }
            @Override public void deleteTarget(TargetId id) { store.deleteTarget(id); }
            @Override public void deleteProfile(ProfileAlias alias) { store.deleteProfile(alias); }
        };
        TargetManagementService publishFailUpdateSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()),
            publishFailingUpdateStore,
            secrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        publishFailUpdateSvc.run();
        assertThatThrownBy(() -> publishFailUpdateSvc.update(new TargetId("pubfail"), new TargetManagementPort.UpdateTargetCommand(
            7L, "Pub Fail Updated", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "pubfail.internal", 22, "ops", PIN, null, AuthMethod.PASSWORD,
            null, "/srv", false, null, false,
            SecretUpdateAction.KEEP, null,
            SecretUpdateAction.REPLACE, SecretValue.of("pw-publish-update"),
            SecretUpdateAction.KEEP, null,
            null, null, "/srv", "/usr/bin/python3", null, null, 12, 4
        ), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unknown SSH profile");
        java.util.Set<String> pubFailAfterUpdateIds = secrets.stored.entrySet().stream()
            .filter(e -> e.getValue().startsWith("pubfail_"))
            .map(Map.Entry::getKey)
            .collect(java.util.stream.Collectors.toSet());
        assertThat(pubFailAfterUpdateIds).hasSize(4);
        assertThat(pubFailAfterUpdateIds).containsAll(pubFailAttachIds);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0495")
    @Test
    @DisplayName("ProfileMode and SecretUpdateAction canonical wire formatting and fromWire parsing handle valid, alias, case, whitespace, and invalid values")
    void profileModeAndSecretUpdateActionWireRoundTrip() {
        assertThat(ProfileMode.DIRECT.wire()).isEqualTo("direct");
        assertThat(ProfileMode.EXISTING_PROFILES.wire()).isEqualTo("existing");
        assertThat(ProfileMode.fromWire("direct")).contains(ProfileMode.DIRECT);
        assertThat(ProfileMode.fromWire("  DIRECT  ")).contains(ProfileMode.DIRECT);
        assertThat(ProfileMode.fromWire("existing")).contains(ProfileMode.EXISTING_PROFILES);
        assertThat(ProfileMode.fromWire(" EXISTING_PROFILES ")).contains(ProfileMode.EXISTING_PROFILES);
        assertThat(ProfileMode.fromWire(null)).isEmpty();
        assertThat(ProfileMode.fromWire("")).isEmpty();
        assertThat(ProfileMode.fromWire("   ")).isEmpty();
        assertThat(ProfileMode.fromWire("unknown")).isEmpty();

        assertThat(SecretUpdateAction.KEEP.wire()).isEqualTo("keep");
        assertThat(SecretUpdateAction.REPLACE.wire()).isEqualTo("replace");
        assertThat(SecretUpdateAction.CLEAR.wire()).isEqualTo("clear");
        assertThat(SecretUpdateAction.fromWire("keep")).contains(SecretUpdateAction.KEEP);
        assertThat(SecretUpdateAction.fromWire("  REPLACE\t")).contains(SecretUpdateAction.REPLACE);
        assertThat(SecretUpdateAction.fromWire("ClEaR")).contains(SecretUpdateAction.CLEAR);
        assertThat(SecretUpdateAction.fromWire(null)).isEmpty();
        assertThat(SecretUpdateAction.fromWire("")).isEmpty();
        assertThat(SecretUpdateAction.fromWire("   ")).isEmpty();
        assertThat(SecretUpdateAction.fromWire("delete")).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0496")
    @Test
    @DisplayName("TargetManagementService delegates hidden Unicode and control-character checks to Utf8Text across fields and correlation keys")
    void targetManagementRejectsInvisibleFillersControlPaddingAndLoneSurrogates() {
        ManagedProfileRecord jump = new ManagedProfileRecord(
            new ProfileAlias("bastion"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("bastion.internal", 22, "jump", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(jump), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        MemorySecretStore secretStore = new MemorySecretStore();
        List<AuditEvent> audits = new ArrayList<>();
        TargetManagementService svc = new TargetManagementService(
            registry, store, secretStore,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            audits::add,
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        svc.run();

        for (String bad : List.of("/srv/" + (char) 0x3164 + "app", "/srv/\u034Fapp", "/srv/" + (char) 0xFFA0 + "app", "/srv/" + (char) 0x115F + "app", "/srv/\uD800app", "\0/srv/app\n")) {
            TargetManagementPort.AttachTargetCommand badWorkdir = new TargetManagementPort.AttachTargetCommand(
                1L, "node01", "Node 01", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, bad, false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            );
            assertThatThrownBy(() -> svc.attach(badWorkdir, "owner"))
                .as("workdir %s", bad)
                .isInstanceOf(TargetManagementException.class)
                .extracting("error")
                .isEqualTo(TargetManagementError.INVALID_CONFIG);

            TargetManagementPort.AttachTargetCommand badKeyRef = new TargetManagementPort.AttachTargetCommand(
                1L, "node01", "Node 01", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.KEY,
                bad, "/srv", false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            );
            assertThatThrownBy(() -> svc.attach(badKeyRef, "owner"))
                .as("keyRef %s", bad)
                .isInstanceOf(TargetManagementException.class)
                .extracting("error")
                .isEqualTo(TargetManagementError.INVALID_CONFIG);
        }

        TargetManagementPort.AttachTargetCommand badControlId = new TargetManagementPort.AttachTargetCommand(
            1L, "\0node01\n", "Node 01", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
            null, "/srv", false, null, false, null, null, null,
            null, null, "/srv", null, null, null, 10, 4
        );
        assertThatThrownBy(() -> svc.attach(badControlId, "owner"))
            .isInstanceOf(TargetManagementException.class)
            .extracting("error")
            .isEqualTo(TargetManagementError.INVALID_CONFIG);

        // Actor containing invisible filler or lone surrogate is dropped from audit correlationKey
        svc.attach(directAttach("node02", "10.0.0.12", "bastion", SecretValue.of("pw-2")), "owner" + (char) 0x3164 + "spoof");
        assertThat(audits.getLast().correlationKey()).isNull();
        svc.testConnection(new TargetId("node02"), "owner\uD800spoof");
        assertThat(audits.getLast().correlationKey()).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0497")
    @Test
    @DisplayName("rejects non-canonical SHA256_PIN trailing bits and never reuses seeded vN credential revisions")
    void rejectsNonCanonicalPinAndAdvancesPastSeededCredentialRevision() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        int lastIdx = alphabet.indexOf(PIN.charAt(PIN.length() - 1));
        String nonCanonicalPin = PIN.substring(0, PIN.length() - 1) + alphabet.charAt(lastIdx ^ 1);

        ManagedProfileRecord ro = new ManagedProfileRecord(
            new ProfileAlias("seed_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("seed.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord rw = new ManagedProfileRecord(
            new ProfileAlias("seed_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("seed.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord ro2 = new ManagedProfileRecord(
            new ProfileAlias("seed_ro2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("seed2.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord rw2 = new ManagedProfileRecord(
            new ProfileAlias("seed_rw2"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("seed2.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        io.github.jaeseongs95.opermand.domain.target.Target seededTarget = new io.github.jaeseongs95.opermand.domain.target.Target(
            new TargetId("seeded"),
            io.github.jaeseongs95.opermand.domain.target.TargetDisplayName.of("Seeded"),
            new ProfileAlias("seed_ro"), new ProfileAlias("seed_rw"), new ProfileAlias("v3"),
            io.github.jaeseongs95.opermand.domain.target.Toggle.ON, TargetOs.LINUX,
            io.github.jaeseongs95.opermand.domain.target.WindowsRuntime.none(),
            Setting.unset(), new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.CapacityOverride.Inherited(),
            new io.github.jaeseongs95.opermand.domain.target.DesktopSettings.NoDesktop(),
            Setting.unset()
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(
            1L, NOW, List.of(ro, rw, ro2, rw2), List.of(new ManagedTargetRecord(seededTarget, TargetOrigin.BOOTSTRAP, NOW))
        );
        InMemoryTargetStore store = new InMemoryTargetStore();
        TargetManagementService svc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), store, new MemorySecretStore(),
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L), _ -> {},
            new InMemoryTxManager(store), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        svc.run();

        assertThatThrownBy(() -> svc.attach(new TargetManagementPort.AttachTargetCommand(
            1L, "badpin", "Bad Pin", TargetOs.LINUX, true, ProfileMode.DIRECT,
            "10.0.0.10", 22, "ops", nonCanonicalPin, null, AuthMethod.AGENT,
            null, "/srv", false, null, false, null, null, null,
            null, null, "/srv", null, null, null, 10, 4
        ), "owner"))
            .isInstanceOfSatisfying(TargetManagementException.class,
                ex -> assertThat(ex.error()).isEqualTo(TargetManagementError.INVALID_CONFIG));

        var first = svc.update(new TargetId("seeded"), new TargetManagementPort.UpdateTargetCommand(
            1L, "Seeded", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null, "seed_ro2", "seed_rw2", null, null, null, null, null, null
        ), "owner");
        assertThat(first.target().credentialRevision()).isEqualTo("v4");

        var second = svc.update(new TargetId("seeded"), new TargetManagementPort.UpdateTargetCommand(
            2L, "Seeded", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
            null, 22, null, null, null, null, null, null, false, null, false,
            null, null, null, null, null, null, "seed_ro", "seed_rw", null, null, null, null, null, null
        ), "owner");
        assertThat(second.target().credentialRevision()).isEqualTo("v5");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0498")
    @Test
    @DisplayName("rejects control and hidden Unicode across every target string field before blank checks")
    void rejectsHiddenUnicodeMatrixAcrossAllStringFields() {
        ManagedProfileRecord ro = new ManagedProfileRecord(
            new ProfileAlias("ex_ro"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord rw = new ManagedProfileRecord(
            new ProfileAlias("ex_rw"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("ex.internal", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(ro, rw), List.of());
        LiveTargetRegistry registry = new LiveTargetRegistry(seed, new Sha256Digester());
        InMemoryTargetStore store = new InMemoryTargetStore();
        TargetManagementService svc = new TargetManagementService(
            registry, store, new MemorySecretStore(),
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0),
            _ -> {},
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L),
            _ -> {},
            new InMemoryTxManager(store),
            new Sha256Digester(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            seed
        );
        svc.run();

        List<String> hiddenValues = List.of("\n\r\t", "\u200B", "\u202E", "\uFEFF", Character.toString(0x3164), "\u034F", Character.toString(0xFFA0), "\uDB40\uDC20", "\uD800");
        for (String bad : hiddenValues) {
            assertInvalidFieldMessage(svc, "targetId", new TargetManagementPort.AttachTargetCommand(
                1L, bad, "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, "/srv", false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "host", new TargetManagementPort.AttachTargetCommand(
                1L, "node-host", "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                bad, 22, "ops", PIN, null, AuthMethod.AGENT,
                null, "/srv", false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "user", new TargetManagementPort.AttachTargetCommand(
                1L, "node-user", "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, bad, PIN, null, AuthMethod.AGENT,
                null, "/srv", false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "trustedHostKey", new TargetManagementPort.AttachTargetCommand(
                1L, "node-pin", "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", bad, null, AuthMethod.AGENT,
                null, "/srv", false, null, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "keychainEntry", new TargetManagementPort.AttachTargetCommand(
                1L, "node-kc", "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, "/srv", false, bad, false, null, null, null,
                null, null, "/srv", null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "allowedRoot", new TargetManagementPort.AttachTargetCommand(
                1L, "node-root", "Node", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, "/srv", false, null, false, null, null, null,
                null, null, bad, null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "windowsWorkdir", new TargetManagementPort.AttachTargetCommand(
                1L, "node-wwd", "Node", TargetOs.WINDOWS, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, null, false, null, false, null, null, null,
                null, null, null, null, bad, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "windowsPython", new TargetManagementPort.AttachTargetCommand(
                1L, "node-wpy", "Node", TargetOs.WINDOWS, true, ProfileMode.DIRECT,
                "10.0.0.10", 22, "ops", PIN, null, AuthMethod.AGENT,
                null, null, false, null, false, null, null, null,
                null, null, null, null, null, bad, 10, 4
            ));
            assertInvalidFieldMessage(svc, "readProfile", new TargetManagementPort.AttachTargetCommand(
                1L, "node-rp", "Node", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null,
                null, null, false, null, false, null, null, null,
                bad, "ex_rw", null, null, null, null, 10, 4
            ));
            assertInvalidFieldMessage(svc, "writeProfile", new TargetManagementPort.AttachTargetCommand(
                1L, "node-wp", "Node", TargetOs.LINUX, true, ProfileMode.EXISTING_PROFILES,
                null, 22, null, null, null, null,
                null, null, false, null, false, null, null, null,
                "ex_ro", bad, null, null, null, null, 10, 4
            ));
        }
    }

    private static void assertInvalidFieldMessage(TargetManagementService svc, String field, TargetManagementPort.AttachTargetCommand cmd) {
        assertThatThrownBy(() -> svc.attach(cmd, "owner"))
            .as("field %s", field)
            .isInstanceOfSatisfying(TargetManagementException.class, ex -> {
                assertThat(ex.error()).isEqualTo(TargetManagementError.INVALID_CONFIG);
                assertThat(ex.getMessage()).isEqualTo(field + " has invalid characters");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1013")
    @Test
    @DisplayName("attach and update preserve committed secrets on post-commit RuntimeException and clean up exactly once on pre-commit RuntimeException or Error")
    void attachAndUpdatePreserveSecretsPostCommitAndCleanOncePreCommit() {
        ManagedTargetSnapshot seed = new ManagedTargetSnapshot(1L, NOW, List.of(), List.of());
        InMemoryTargetStore store = new InMemoryTargetStore();
        AtomicInteger deleteCalls = new AtomicInteger();
        AtomicBoolean failCleanup = new AtomicBoolean();
        var trackingSecrets = new TargetSecretStore() {
            final Map<String, String> stored = new HashMap<>();
            final AtomicInteger seq = new AtomicInteger();

            @Override
            public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) {
                String id = String.format("%048x", seq.incrementAndGet());
                stored.put(id, alias.value() + ":" + kind.name());
                return id;
            }

            @Override
            public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) {
                return stored.containsKey(secretId) ? new SecretResolution.Found(SecretValue.of("ok")) : new SecretResolution.Missing();
            }

            @Override
            public void deleteIfExists(String secretId) {
                deleteCalls.incrementAndGet();
                stored.remove(secretId);
                if (failCleanup.get()) {
                    throw new IllegalStateException("cleanup boom");
                }
            }
        };

        final class TxStatus extends SimpleTransactionStatus {
            final boolean readOnly;
            TxStatus(boolean readOnly) {
                this.readOnly = readOnly;
            }
        }

        // 1. Post-commit RuntimeException on attach (afterCommit already fired) preserves committed secrets
        AtomicBoolean failAttachAfterCommit = new AtomicBoolean();
        PlatformTransactionManager afterCommitFailTx = new PlatformTransactionManager() {
            private InMemoryTargetStore.Checkpoint cp;
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition def) {
                boolean readOnly = def != null && def.isReadOnly();
                if (!readOnly) {
                    cp = store.checkpoint();
                }
                return new TxStatus(readOnly);
            }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (((TxStatus) status).readOnly) {
                    return;
                }
                cp = null;
                if (failAttachAfterCommit.get()) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                        .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
                    throw new IllegalStateException("afterCommit failure");
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) {
                if (!((TxStatus) status).readOnly && cp != null) {
                    store.restore(cp);
                    cp = null;
                }
            }
        };
        TargetManagementService syncAttachSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), store, trackingSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> { },
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L), _ -> { },
            afterCommitFailTx, new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        syncAttachSvc.run();
        failAttachAfterCommit.set(true);
        int beforeAttach = deleteCalls.get();
        int storedBeforeAttach = trackingSecrets.stored.size();
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> syncAttachSvc.attach(
                directAttach(1L, "pcattach", "10.0.0.20", null, SecretValue.of("pw-keep")), "owner"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("afterCommit failure");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(trackingSecrets.stored.size()).isEqualTo(storedBeforeAttach + 2);
        assertThat(deleteCalls.get()).isEqualTo(beforeAttach);

        // 2. Pre-commit RuntimeException on attach deletes the 2 created secrets exactly once (not twice)
        InMemoryTargetStore preCommitStore = new InMemoryTargetStore();
        AtomicBoolean failPreCommit = new AtomicBoolean();
        AtomicBoolean throwError = new AtomicBoolean();
        PlatformTransactionManager preCommitFailTx = new PlatformTransactionManager() {
            private InMemoryTargetStore.Checkpoint cp;
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition def) {
                boolean readOnly = def != null && def.isReadOnly();
                if (!readOnly) {
                    cp = preCommitStore.checkpoint();
                }
                return new TxStatus(readOnly);
            }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (((TxStatus) status).readOnly || !failPreCommit.get()) {
                    return;
                }
                if (cp != null) {
                    preCommitStore.restore(cp);
                    cp = null;
                }
                if (throwError.get()) {
                    throw new AssertionError("pre-commit fatal error");
                }
                throw new IllegalStateException("pre-commit runtime error");
            }
            @Override public void rollback(@NonNull TransactionStatus status) {
                if (!((TxStatus) status).readOnly && cp != null) {
                    preCommitStore.restore(cp);
                    cp = null;
                }
            }
        };
        TargetManagementService preCommitSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), preCommitStore, trackingSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> { },
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L), _ -> { },
            preCommitFailTx, new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        preCommitSvc.run();
        failPreCommit.set(true);
        int beforeRuntime = deleteCalls.get();
        assertThatThrownBy(() -> preCommitSvc.attach(
            directAttach(1L, "preex", "10.0.0.21", null, SecretValue.of("pw-clean")), "owner"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("pre-commit runtime error");
        assertThat(deleteCalls.get() - beforeRuntime).isEqualTo(2);

        // 3. Pre-commit Error deletes the 2 created secrets exactly once and attaches cleanup failure as suppressed
        throwError.set(true);
        failCleanup.set(true);
        int beforeError = deleteCalls.get();
        assertThatThrownBy(() -> preCommitSvc.attach(
            directAttach(1L, "preerr", "10.0.0.22", null, SecretValue.of("pw-clean-err")), "owner"))
            .isInstanceOfSatisfying(AssertionError.class, err -> {
                assertThat(err).hasMessageContaining("pre-commit fatal error");
                assertThat(err.getSuppressed()).anyMatch(s -> s instanceof IllegalStateException && s.getMessage().contains("cleanup boom"));
            });
        assertThat(deleteCalls.get() - beforeError).isEqualTo(2);

        // 4. Post-commit RuntimeException on update preserves newly created secrets
        failCleanup.set(false);
        InMemoryTargetStore updStore = new InMemoryTargetStore();
        AtomicBoolean failUpdateAfterCommit = new AtomicBoolean();
        PlatformTransactionManager updTx = new PlatformTransactionManager() {
            private InMemoryTargetStore.Checkpoint cp;
            @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition def) {
                boolean readOnly = def != null && def.isReadOnly();
                if (!readOnly) {
                    cp = updStore.checkpoint();
                }
                return new TxStatus(readOnly);
            }
            @Override public void commit(@NonNull TransactionStatus status) {
                if (((TxStatus) status).readOnly) {
                    return;
                }
                cp = null;
                if (failUpdateAfterCommit.get()) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                        .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
                    throw new IllegalStateException("update afterCommit failure");
                }
            }
            @Override public void rollback(@NonNull TransactionStatus status) {
                if (!((TxStatus) status).readOnly && cp != null) {
                    updStore.restore(cp);
                    cp = null;
                }
            }
        };
        TargetManagementService updSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), updStore, trackingSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> { },
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L), _ -> { },
            updTx, new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        updSvc.run();
        updSvc.attach(directAttach(1L, "pcupd", "10.0.0.23", null, SecretValue.of("pw-v1")), "owner");
        failUpdateAfterCommit.set(true);
        int beforeUpd = deleteCalls.get();
        int storedBeforeUpd = trackingSecrets.stored.size();
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> updSvc.update(new TargetId("pcupd"), new TargetManagementPort.UpdateTargetCommand(
                2L, "PCUpd", TargetOs.LINUX, true, ProfileMode.DIRECT,
                "10.0.0.23", 22, "ops", PIN, null, AuthMethod.PASSWORD,
                null, "/srv", false, null, false,
                SecretUpdateAction.REPLACE, SecretValue.of("pw-v2"), SecretUpdateAction.KEEP, null, SecretUpdateAction.KEEP, null,
                null, null, "/srv", null, null, null, 10, 4
            ), "owner"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("update afterCommit failure");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
        assertThat(trackingSecrets.stored.size()).isEqualTo(storedBeforeUpd + 2);
        assertThat(deleteCalls.get()).isEqualTo(beforeUpd);

        // 5. Post-commit cleanup on detach propagates fatal Error rather than swallowing it
        AtomicBoolean throwErrorOnDelete = new AtomicBoolean();
        TargetSecretStore erroringDeleteSecrets = new TargetSecretStore() {
            @Override public String store(ProfileAlias alias, TargetSecretKind kind, SecretValue secret) { return trackingSecrets.store(alias, kind, secret); }
            @Override public SecretResolution resolve(String secretId, ProfileAlias alias, TargetSecretKind kind) { return trackingSecrets.resolve(secretId, alias, kind); }
            @Override public void deleteIfExists(String secretId) {
                if (throwErrorOnDelete.get()) {
                    throw new AssertionError("fatal post-commit secret delete error");
                }
                trackingSecrets.deleteIfExists(secretId);
            }
        };
        InMemoryTargetStore detStore = new InMemoryTargetStore();
        TargetManagementService detSvc = new TargetManagementService(
            new LiveTargetRegistry(seed, new Sha256Digester()), detStore, erroringDeleteSecrets,
            _ -> new ActiveTargetWorkCheck.TargetBusyStatus(0, 0), _ -> { },
            _ -> new SshConnectionTester.ConnectionTestResult.Reachable(1L), _ -> { },
            new InMemoryTxManager(detStore), new Sha256Digester(), Clock.fixed(NOW, ZoneOffset.UTC), seed
        );
        detSvc.run();
        detSvc.attach(directAttach(1L, "deterr", "10.0.0.24", null, SecretValue.of("pw-det")), "owner");
        throwErrorOnDelete.set(true);
        assertThatThrownBy(() -> detSvc.detach(new TargetId("deterr"), 2L, "owner"))
            .isInstanceOf(AssertionError.class)
            .hasMessageContaining("fatal post-commit secret delete error");
    }
}
