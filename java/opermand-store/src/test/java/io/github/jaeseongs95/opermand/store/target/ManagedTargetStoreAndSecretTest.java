package io.github.jaeseongs95.opermand.store.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.target.ManagedProfileRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetSnapshot;
import io.github.jaeseongs95.opermand.app.target.TargetOrigin;
import io.github.jaeseongs95.opermand.app.target.TargetSecretKind;
import io.github.jaeseongs95.opermand.app.target.TargetSecretStore;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.store.StorageRoots;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;

@StoreTest
class ManagedTargetStoreAndSecretTest {

    private static final Instant NOW = Instant.parse("2026-12-03T11:00:00Z");
    private static final String PIN = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU";
    private static final String HEX = "0".repeat(64);
    private static final String STAMP = "TIMESTAMP '2026-12-03 11:00:00'";

    private final JdbcClient jdbcClient;
    private final JdbcTemplate jdbc;
    private final UtcTimestamps timestamps;

    ManagedTargetStoreAndSecretTest(
        JdbcClient jdbcClient,
        JdbcTemplate jdbc,
        UtcTimestamps timestamps
    ) {
        this.jdbcClient = jdbcClient;
        this.jdbc = jdbc;
        this.timestamps = timestamps;
    }

    @Test
    @DisplayName("persists Linux + Windows targets with desktop settings, advances version with CAS, and checks active operations + open leases")
    void persistsTargetsAndChecksBusyWorkload() {
        JdbcManagedTargetStore store = new JdbcManagedTargetStore(jdbcClient, timestamps);
        assertThat(store.isInitialized()).isFalse();

        ManagedProfileRecord ro = new ManagedProfileRecord(
            new ProfileAlias("lin_ro"), new TargetId("lin"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.1", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            true, Setting.unset(), "a".repeat(48), null, null, NOW
        );
        ManagedProfileRecord rw = new ManagedProfileRecord(
            new ProfileAlias("lin_rw"), new TargetId("lin"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.1", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_WRITE, TtyMode.TTY),
            true, Setting.unset(), "b".repeat(48), null, null, NOW
        );
        ManagedProfileRecord winRo = new ManagedProfileRecord(
            new ProfileAlias("win_ro"), new TargetId("win"), TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("10.0.0.2", 22, "admin", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEYCHAIN, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.given("ssh-mcp/win"), null, null, null, NOW
        );
        ManagedProfileRecord winRw = new ManagedProfileRecord(
            new ProfileAlias("win_rw"), new TargetId("win"), TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("10.0.0.2", 22, "admin", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEYCHAIN, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.given("ssh-mcp/win"), null, null, null, NOW
        );

        Target lin = new Target(
            new TargetId("lin"), TargetDisplayName.of("Linux Node"),
            new ProfileAlias("lin_ro"), new ProfileAlias("lin_rw"), new ProfileAlias("v1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            Setting.given(new PosixPythonExecutable("/usr/bin/python3.12")),
            new CapacityOverride.Explicit(new Capacity(16)),
            new CapacityOverride.Explicit(new Capacity(4)),
            new DesktopSettings.ManagedXvnc(Toggle.ON, new DesktopGeometry(1280, 720)),
            Setting.given(new PosixRemotePath("/srv"))
        );
        Target win = new Target(
            new TargetId("win"), TargetDisplayName.of("Windows Node"),
            new ProfileAlias("win_ro"), new ProfileAlias("win_rw"), new ProfileAlias("v1"),
            Toggle.OFF, TargetOs.WINDOWS,
            new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\Work")), Setting.given(new WindowsPythonExecutable("C:\\Python\\python.exe"))),
            Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
            new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://file/rdp_pass"), DesktopGeometry.standard()),
            Setting.unset()
        );

        store.initializeSeed(new ManagedTargetSnapshot(
            1L, NOW, List.of(ro, rw, winRo, winRw),
            List.of(new ManagedTargetRecord(lin, TargetOrigin.MANAGED, NOW), new ManagedTargetRecord(win, TargetOrigin.BOOTSTRAP, NOW))
        ));
        assertThat(store.isInitialized()).isTrue();

        ManagedTargetSnapshot loaded = store.loadAll();
        assertThat(loaded.version()).isEqualTo(1L);
        assertThat(loaded.profiles()).hasSize(4);
        assertThat(loaded.targets()).hasSize(2);
        assertThat(loaded.targets().get(0).target()).isEqualTo(lin);
        assertThat(loaded.targets().get(1).target()).isEqualTo(win);

        assertThat(store.advanceVersion(99L, NOW.plusSeconds(5))).isFalse();
        assertThat(store.advanceVersion(1L, NOW.plusSeconds(5))).isTrue();

        // Update existing target (including AttachedRfb desktop round-trip) & profile + delete
        Target linUpdated = new Target(
            lin.id(), lin.displayName(), lin.readProfile(), lin.writeProfile(), new ProfileAlias("v2"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            lin.posixPython(), lin.queueCapacity(), lin.maxConcurrency(),
            new DesktopSettings.AttachedRfb(Toggle.ON, 5901, new DesktopGeometry(1440, 900)),
            lin.allowedRoot()
        );
        store.upsertTarget(new ManagedTargetRecord(linUpdated, TargetOrigin.MANAGED, NOW.plusSeconds(10)));
        store.upsertProfile(new ManagedProfileRecord(
            rw.alias(), rw.ownerTargetId(), TargetOrigin.MANAGED, rw.connection(), false, Setting.unset(), null, null, null, NOW.plusSeconds(10)
        ));
        store.deleteTarget(new TargetId("win"));
        store.deleteProfile(new ProfileAlias("win_ro"));
        store.deleteProfile(new ProfileAlias("win_rw"));
        ManagedTargetSnapshot afterUpdate = store.loadAll();
        assertThat(afterUpdate.targets()).hasSize(1);
        assertThat(afterUpdate.targets().getFirst().target()).isEqualTo(linUpdated);

        // Busy check: open op & open desktop lease
        List<DesktopLeaseRecord> openLeases = new ArrayList<>();
        DesktopLeaseStore leaseStore = new DesktopLeaseStore() {
            @Override public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey k) { return Optional.empty(); }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String s) { return Optional.empty(); }
            @Override public void insert(DesktopLeaseRecord r) { openLeases.add(r); }
            @Override public boolean closeIfOpen(String s, long v, Instant t) { return false; }
            @Override public boolean expireIfOpen(String s, long v, Instant t) { return false; }
            @Override public int expireAllOpen(Instant t) { return 0; }
            @Override public List<DesktopLeaseRecord> listOpen() { return openLeases; }
            @Override public long countOpen() { return openLeases.size(); }
        };
        JdbcActiveTargetWorkCheck busyCheck = new JdbcActiveTargetWorkCheck(jdbcClient, new SimpleProvider<>(leaseStore));
        assertThat(busyCheck.check(new TargetId("lin")).busy()).isFalse();

        String opId = "1".repeat(48);
        jdbc.update("INSERT INTO operation (id, request_key, owner_id, target_id, target_revision, kind, state, version, approval_mode, profile, contract_digest, created_at, updated_at, recovery_reason, audit_failure) "
            + "VALUES ('" + opId + "', 'req-key-busy-0001', 'o', 'lin', '" + HEX + "', 'COMMAND', 'RUNNING', 1, 'OWNER', 'lin_rw', '" + HEX + "', " + STAMP + ", " + STAMP + ", 'NONE', 'NONE')");
        leaseStore.insert(new DesktopLeaseRecord(
            "sess-1", new RequestKey("op-key-busy-00001"), new Digest(HEX), new TargetId("lin"), TargetRevision.of(HEX),
            DesktopLeaseBackend.XVNC, 1L, DesktopLeaseState.OPEN, NOW, NOW.plusSeconds(600), null, 1L, new OwnerId("owner")
        ));

        var status = busyCheck.check(new TargetId("lin"));
        assertThat(status.busy()).isTrue();
        assertThat(status.activeOperations()).isEqualTo(1L);
        assertThat(status.openDesktopLeases()).isEqualTo(1L);
    }

    @Test
    @DisplayName("FileTargetSecretStore encrypts with AES-256-GCM, binds AAD to alias/kind/id, survives keyring rotation, and rejects bad ids")
    void encryptsBindsAadAndRotatesKeysCleanly(@TempDir Path dir) {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        FileTargetSecretStore secrets = new FileTargetSecretStore(roots, keyring, storages, random);

        ProfileAlias alias = new ProfileAlias("prod_rw");
        String secretId = secrets.store(alias, TargetSecretKind.PRIVATE_KEY, SecretValue.of("-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n"));
        assertThat(secretId).matches("[0-9a-f]{48}");
        assertThat(Files.exists(roots.targetSecrets().resolve(secretId + ".enc"))).isTrue();

        assertThat(secrets.resolve(secretId, alias, TargetSecretKind.PRIVATE_KEY))
            .isEqualTo(new TargetSecretStore.SecretResolution.Found(SecretValue.of("-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n")));

        // Wrong alias or kind violates AAD
        assertThat(secrets.resolve(secretId, new ProfileAlias("other_rw"), TargetSecretKind.PRIVATE_KEY))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThat(secrets.resolve(secretId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        // Path traversal rejected
        assertThat(secrets.resolve("../evil", alias, TargetSecretKind.PRIVATE_KEY))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        // Key rotation keeps old blob readable forever
        keyring.rotate();
        assertThat(secrets.resolve(secretId, alias, TargetSecretKind.PRIVATE_KEY))
            .isInstanceOf(TargetSecretStore.SecretResolution.Found.class);

        // Delete removes file cleanly
        secrets.deleteIfExists(secretId);
        assertThat(secrets.resolve(secretId, alias, TargetSecretKind.PRIVATE_KEY))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        secrets.deleteIfExists("../ignored");
        secrets.deleteIfExists(null);
        secrets.deleteIfExists("f".repeat(48));

        // Fail closed on null id, unknown 48-hex id, corrupted headers/payloads, unknown keyId, and non-regular directory entries
        assertThat(secrets.resolve(null, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThat(secrets.resolve("e".repeat(48), alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        try {
            String truncId = "1".repeat(48);
            Files.write(roots.targetSecrets().resolve(truncId + ".enc"), new byte[]{1, 2, 3});
            assertThat(secrets.resolve(truncId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            String badMagicId = "2".repeat(48);
            byte[] badMagic = new byte[48];
            Files.write(roots.targetSecrets().resolve(badMagicId + ".enc"), badMagic);
            assertThat(secrets.resolve(badMagicId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            String badVerId = "3".repeat(48);
            byte[] badVer = new byte[48];
            badVer[0] = 'T'; badVer[1] = 'S'; badVer[2] = '1'; badVer[3] = 0; badVer[4] = 9; badVer[5] = 4;
            Files.write(roots.targetSecrets().resolve(badVerId + ".enc"), badVer);
            assertThat(secrets.resolve(badVerId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            String zeroKeyLenId = "4".repeat(48);
            byte[] zeroKey = new byte[48];
            zeroKey[0] = 'T'; zeroKey[1] = 'S'; zeroKey[2] = '1'; zeroKey[3] = 0; zeroKey[4] = 1; zeroKey[5] = 0;
            Files.write(roots.targetSecrets().resolve(zeroKeyLenId + ".enc"), zeroKey);
            assertThat(secrets.resolve(zeroKeyLenId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            String unknownKeyId = "5".repeat(48);
            byte[] unknownKey = new byte[64];
            unknownKey[0] = 'T'; unknownKey[1] = 'S'; unknownKey[2] = '1'; unknownKey[3] = 0; unknownKey[4] = 1; unknownKey[5] = 4;
            unknownKey[6] = 'n'; unknownKey[7] = 'o'; unknownKey[8] = 'n'; unknownKey[9] = 'e';
            Files.write(roots.targetSecrets().resolve(unknownKeyId + ".enc"), unknownKey);
            assertThat(secrets.resolve(unknownKeyId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            String dirSecretId = "6".repeat(48);
            Files.createDirectories(roots.targetSecrets().resolve(dirSecretId + ".enc"));
            assertThat(secrets.resolve(dirSecretId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
            secrets.deleteIfExists(dirSecretId);
            assertThat(Files.isDirectory(roots.targetSecrets().resolve(dirSecretId + ".enc"))).isTrue();

            // Oversized envelope file (> MAX_ENVELOPE_BYTES) rejected fail-closed as Missing
            String hugeSecretId = "7".repeat(48);
            Path hugeFile = roots.targetSecrets().resolve(hugeSecretId + ".enc");
            try (var ch = storages.open(hugeFile, java.util.Set.of(
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))) {
                ch.write(java.nio.ByteBuffer.wrap(new byte[FileTargetSecretStore.MAX_ENVELOPE_BYTES + 1]));
            }
            assertThat(secrets.resolve(hugeSecretId, alias, TargetSecretKind.PRIVATE_KEY))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

            // Storing a secret whose envelope exceeds MAX_ENVELOPE_BYTES is rejected upfront
            assertThatThrownBy(() -> secrets.store(
                alias, TargetSecretKind.PRIVATE_KEY, SecretValue.of("K".repeat(FileTargetSecretStore.MAX_ENVELOPE_BYTES))))
                .isInstanceOf(IllegalArgumentException.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    @DisplayName("FileTargetSecretStore attempts ATOMIC_MOVE first, falls back on AtomicMoveNotSupportedException, and cleans temp files on move failure")
    void atomicMoveAttemptFallbackAndTempCleanup(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        ProfileAlias alias = new ProfileAlias("prod_rw");

        // 1. First attempt passes ATOMIC_MOVE + REPLACE_EXISTING
        List<List<CopyOption>> atomicCalls = new ArrayList<>();
        FileTargetSecretStore atomicStore = new FileTargetSecretStore(roots, keyring, storages, random, (src, dst, opts) -> {
            atomicCalls.add(List.of(opts));
            Files.move(src, dst, opts);
        });
        String id1 = atomicStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("atomic-pass"));
        assertThat(atomicCalls).hasSize(1);
        assertThat(atomicCalls.getFirst()).containsExactlyInAnyOrder(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        assertThat(atomicStore.resolve(id1, alias, TargetSecretKind.PASSWORD))
            .isEqualTo(new TargetSecretStore.SecretResolution.Found(SecretValue.of("atomic-pass")));

        // 2. AtomicMoveNotSupportedException falls back to REPLACE_EXISTING
        List<List<CopyOption>> fallbackCalls = new ArrayList<>();
        FileTargetSecretStore fallbackStore = new FileTargetSecretStore(roots, keyring, storages, random, (src, dst, opts) -> {
            List<CopyOption> optList = List.of(opts);
            fallbackCalls.add(optList);
            if (optList.contains(StandardCopyOption.ATOMIC_MOVE)) {
                throw new AtomicMoveNotSupportedException(src.toString(), dst.toString(), "simulated cross-fs");
            }
            Files.move(src, dst, opts);
        });
        String id2 = fallbackStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("fallback-pass"));
        assertThat(fallbackCalls).hasSize(2);
        assertThat(fallbackCalls.get(0)).containsExactlyInAnyOrder(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        assertThat(fallbackCalls.get(1)).containsExactly(StandardCopyOption.REPLACE_EXISTING);
        assertThat(fallbackStore.resolve(id2, alias, TargetSecretKind.PASSWORD))
            .isEqualTo(new TargetSecretStore.SecretResolution.Found(SecretValue.of("fallback-pass")));

        // 3. Move failure cleans up temp file
        FileTargetSecretStore failingStore = new FileTargetSecretStore(roots, keyring, storages, random, (src, dst, opts) -> {
            throw new IOException("simulated move failure");
        });
        assertThatThrownBy(() -> failingStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("fail-pass")))
            .isInstanceOf(UncheckedIOException.class);
        try (var files = Files.list(roots.targetSecrets())) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).noneMatch(name -> name.startsWith(".tmp-"));
        }

        // 4. Fresh store before target-secrets folder exists returns Missing on resolve and no-ops on deleteIfExists
        StorageRoots freshRoots = new StorageRoots(dir.resolve("fresh-art"), dir.resolve("fresh-out"));
        FileTargetSecretStore freshStore = new FileTargetSecretStore(freshRoots, keyring, storages, random);
        assertThat(freshStore.resolve("a".repeat(48), alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        freshStore.deleteIfExists("a".repeat(48));

        // 5. Regular file occupying target-secrets root is rejected fail-closed across resolve/store/deleteIfExists
        StorageRoots fileRootStorage = new StorageRoots(dir.resolve("file-root-art"), dir.resolve("file-root-out"));
        Files.createDirectories(fileRootStorage.targetSecrets().getParent());
        Files.writeString(fileRootStorage.targetSecrets(), "not-a-dir");
        FileTargetSecretStore fileRootStore = new FileTargetSecretStore(fileRootStorage, keyring, storages, random);
        assertThat(fileRootStore.resolve("b".repeat(48), alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThatThrownBy(() -> fileRootStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
            .isInstanceOf(UncheckedIOException.class);
        fileRootStore.deleteIfExists("b".repeat(48));

        // 6. Destination path already occupied by a directory is rejected before atomic move
        SecureRandom deterministicIdRandom = new SecureRandom() {
            private int calls;
            @Override
            public void nextBytes(byte[] bytes) {
                calls++;
                if (calls == 1) {
                    java.util.Arrays.fill(bytes, (byte) 0xab);
                } else {
                    random.nextBytes(bytes);
                }
            }
        };
        String occupiedId = "ab".repeat(24);
        Files.createDirectories(roots.targetSecrets().resolve(occupiedId + ".enc"));
        FileTargetSecretStore collidingStore = new FileTargetSecretStore(roots, keyring, storages, deterministicIdRandom);
        assertThatThrownBy(() -> collidingStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
            .isInstanceOf(UncheckedIOException.class);

        // 7. Existing regular file at destination is safely overwritten atomically
        Files.deleteIfExists(roots.targetSecrets().resolve(occupiedId + ".enc"));
        Files.writeString(roots.targetSecrets().resolve(occupiedId + ".enc"), "stale-regular");
        SecureRandom overwriteRandom = new SecureRandom() {
            private int calls;
            @Override
            public void nextBytes(byte[] bytes) {
                calls++;
                if (calls == 1) {
                    java.util.Arrays.fill(bytes, (byte) 0xab);
                } else {
                    random.nextBytes(bytes);
                }
            }
        };
        FileTargetSecretStore overwriteStore = new FileTargetSecretStore(roots, keyring, storages, overwriteRandom);
        String overwrittenId = overwriteStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("fresh-pass"));
        assertThat(overwrittenId).isEqualTo(occupiedId);
        assertThat(overwriteStore.resolve(overwrittenId, alias, TargetSecretKind.PASSWORD))
            .isEqualTo(new TargetSecretStore.SecretResolution.Found(SecretValue.of("fresh-pass")));
    }

    @Test
    @Tag("fs-links")
    @DisplayName("FileTargetSecretStore.resolve rejects symbolic-link secret files and symlinked secret vault roots")
    void resolveRejectsSymbolicLinks(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        FileTargetSecretStore secrets = new FileTargetSecretStore(roots, keyring, storages, random);
        ProfileAlias alias = new ProfileAlias("prod_rw");

        String realId = secrets.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("real-secret"));
        Path realFile = roots.targetSecrets().resolve(realId + ".enc");
        String linkId = "8".repeat(48);
        Path linkFile = roots.targetSecrets().resolve(linkId + ".enc");
        Files.createSymbolicLink(linkFile, realFile);
        assertThat(secrets.resolve(linkId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        // Symlinked target-secrets root directory is also rejected
        Path realVault = dir.resolve("real-vault");
        Files.createDirectories(realVault);
        StorageRoots symlinkRoots = new StorageRoots(dir.resolve("sym-artifacts"), dir.resolve("sym-outputs"));
        Files.createDirectories(symlinkRoots.targetSecrets().getParent());
        Files.createSymbolicLink(symlinkRoots.targetSecrets(), realVault);
        FileTargetSecretStore symlinkRootStore = new FileTargetSecretStore(symlinkRoots, keyring, storages, random);
        assertThat(symlinkRootStore.resolve(realId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThatThrownBy(() -> symlinkRootStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
            .isInstanceOf(UncheckedIOException.class);

        // Ancestor symlink above target-secrets is also rejected across resolve/store/deleteIfExists
        Path realParent = dir.resolve("real-parent");
        Files.createDirectories(realParent.resolve("target-secrets"));
        Path realInside = realParent.resolve("target-secrets").resolve(realId + ".enc");
        Files.copy(realFile, realInside);
        Path ancestorLink = dir.resolve("ancestor-link");
        Files.createSymbolicLink(ancestorLink, realParent);
        StorageRoots ancestorRoots = new StorageRoots(ancestorLink.resolve("artifacts"), ancestorLink.resolve("outputs"));
        FileTargetSecretStore ancestorStore = new FileTargetSecretStore(ancestorRoots, keyring, storages, random);
        assertThat(ancestorStore.resolve(realId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThatThrownBy(() -> ancestorStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked-ancestor")))
            .isInstanceOf(UncheckedIOException.class);
        ancestorStore.deleteIfExists(realId);
        assertThat(Files.isRegularFile(realInside)).isTrue();
    }

    @Test
    @Tag("windows-only")
    @DisplayName("FileTargetSecretStore rejects non-privileged Windows NTFS junctions (mklink /J) on both root and ancestor directories")
    void rejectsWindowsNtfsJunctionsWithoutElevation(@TempDir Path dir) throws Exception {
        StorageRoots realRoots = new StorageRoots(dir.resolve("real-data").resolve("artifacts"), dir.resolve("real-data").resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(realRoots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        FileTargetSecretStore realStore = new FileTargetSecretStore(realRoots, keyring, storages, random);
        ProfileAlias alias = new ProfileAlias("win_rw");

        String secretId = realStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("win-secret-val"));
        Path realSecretFile = realRoots.targetSecrets().resolve(secretId + ".enc");
        assertThat(Files.isRegularFile(realSecretFile)).isTrue();

        // 1. Direct NTFS junction on target-secrets folder (non-privileged mklink /J)
        Path directData = dir.resolve("direct-junction-data");
        Files.createDirectories(directData);
        Path directJunction = directData.resolve("target-secrets");
        createWindowsJunction(directJunction, realRoots.targetSecrets());
        StorageRoots directRoots = new StorageRoots(directData.resolve("artifacts"), directData.resolve("outputs"));
        FileTargetSecretStore directStore = new FileTargetSecretStore(directRoots, keyring, storages, random);
        assertThat(directStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThatThrownBy(() -> directStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
            .isInstanceOf(UncheckedIOException.class);
        directStore.deleteIfExists(secretId);
        assertThat(Files.isRegularFile(realSecretFile)).isTrue();

        // 2. Ancestor NTFS junction above target-secrets folder
        Path ancestorJunction = dir.resolve("ancestor-junction-data");
        createWindowsJunction(ancestorJunction, dir.resolve("real-data"));
        StorageRoots ancestorRoots = new StorageRoots(ancestorJunction.resolve("artifacts"), ancestorJunction.resolve("outputs"));
        FileTargetSecretStore ancestorStore = new FileTargetSecretStore(ancestorRoots, keyring, storages, random);
        assertThat(ancestorStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        assertThatThrownBy(() -> ancestorStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked-ancestor")))
            .isInstanceOf(UncheckedIOException.class);
        ancestorStore.deleteIfExists(secretId);
        assertThat(Files.isRegularFile(realSecretFile)).isTrue();
    }

    private static void createWindowsJunction(Path link, Path target) throws Exception {
        Process p = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
            .redirectErrorStream(true)
            .start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int code = p.waitFor();
        assertThat(code).as("mklink /J output: %s", out).isZero();
    }

    private static final class SimpleProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;

        SimpleProvider(T instance) {
            this.instance = instance;
        }

        @Override
        public T getObject() {
            return instance;
        }

        @Override
        public T getObject(Object... args) {
            return instance;
        }

        @Override
        public T getIfAvailable() {
            return instance;
        }

        @Override
        public T getIfUnique() {
            return instance;
        }
    }
}
