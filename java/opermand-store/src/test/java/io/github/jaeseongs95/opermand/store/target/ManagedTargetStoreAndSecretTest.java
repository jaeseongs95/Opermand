package io.github.jaeseongs95.opermand.store.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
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
import java.util.UUID;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseBackend;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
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
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;
import io.github.jaeseongs95.opermand.store.attachment.AttachmentKeyring;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0609")
    @Test
    @DisplayName("persists Linux + Windows targets with desktop settings, advances version with CAS, and checks active operations + open leases")
    void persistsTargetsAndChecksBusyWorkload() {
        JdbcManagedTargetStore store = new JdbcManagedTargetStore(jdbcClient, jdbc, timestamps);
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
        DesktopLeaseStore leaseStore = recordingLeaseStore(openLeases);
        assertThatThrownBy(() -> new JdbcActiveTargetWorkCheck(jdbcClient, null))
            .isInstanceOf(NullPointerException.class);
        JdbcActiveTargetWorkCheck busyCheck = new JdbcActiveTargetWorkCheck(jdbcClient, leaseStore);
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0610")
    @Test
    @DisplayName("initializeSeed with batch JdbcOperations persists all optional profile/target fields and defaults null RFB desktop port to 5900")
    void initializeSeedBatchUpdateCoversAllOptionalColumnsAndRfbDefaultPort() {
        JdbcManagedTargetStore store = new JdbcManagedTargetStore(jdbcClient, jdbc, timestamps);

        ManagedProfileRecord sharedJump = new ManagedProfileRecord(
            new ProfileAlias("jump_shared"), null, TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("10.0.0.254", 22, "bastion", Setting.unset(), Setting.unset(),
                AuthMethod.AGENT, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord linRo = new ManagedProfileRecord(
            new ProfileAlias("def_ro"), new TargetId("default"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.1.1", 22, "ops", Setting.given(PIN), Setting.given(new ProfileAlias("jump_shared")),
                AuthMethod.KEY, Setting.given("~/.ssh/id_ed25519"), Setting.given("/srv/app"), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            true, Setting.unset(), "a".repeat(48), null, null, NOW
        );
        ManagedProfileRecord linRw = new ManagedProfileRecord(
            new ProfileAlias("def_rw"), new TargetId("default"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.1.1", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id_ed25519"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.TTY),
            false, Setting.unset(), "b".repeat(48), null, null, NOW
        );
        ManagedProfileRecord winRo = new ManagedProfileRecord(
            new ProfileAlias("win_b_ro"), new TargetId("win_box"), TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("10.0.1.2", 22, "admin", Setting.unset(), Setting.unset(),
                AuthMethod.KEYCHAIN, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.given("ssh-mcp/win-box"), null, null, null, NOW
        );
        ManagedProfileRecord winRw = new ManagedProfileRecord(
            new ProfileAlias("win_b_rw"), new TargetId("win_box"), TargetOrigin.BOOTSTRAP,
            new ConnectionProfile("10.0.1.2", 22, "admin", Setting.unset(), Setting.unset(),
                AuthMethod.KEYCHAIN, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.given("ssh-mcp/win-box"), null, null, null, NOW
        );

        Target defaultLinux = new Target(
            new TargetId("default"), TargetDisplayName.of("Default Linux"),
            new ProfileAlias("def_ro"), new ProfileAlias("def_rw"), new ProfileAlias("rev1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            Setting.given(new PosixPythonExecutable("/usr/bin/python3")),
            new CapacityOverride.Explicit(new Capacity(8)),
            new CapacityOverride.Explicit(new Capacity(2)),
            new DesktopSettings.NoDesktop(),
            Setting.given(new PosixRemotePath("/srv/app"))
        );
        Target winBox = new Target(
            new TargetId("win_box"), TargetDisplayName.of("Windows Box"),
            new ProfileAlias("win_b_ro"), new ProfileAlias("win_b_rw"), new ProfileAlias("rev1"),
            Toggle.OFF, TargetOs.WINDOWS,
            new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\Ops")), Setting.given(new WindowsPythonExecutable("C:\\Py\\python.exe"))),
            Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
            new DesktopSettings.Rdp(Toggle.OFF, SecretReference.parse("secret://file/rdp_box"), DesktopGeometry.standard()),
            Setting.unset()
        );

        store.initializeSeed(new ManagedTargetSnapshot(
            1L, NOW, List.of(sharedJump, linRo, linRw, winRo, winRw),
            List.of(new ManagedTargetRecord(winBox, TargetOrigin.BOOTSTRAP, NOW), new ManagedTargetRecord(defaultLinux, TargetOrigin.MANAGED, NOW))
        ));

        ManagedTargetSnapshot loaded = store.loadAll();
        assertThat(loaded.profiles()).hasSize(5);
        assertThat(loaded.targets()).hasSize(2);
        // "default" target is always sorted ahead of other targets
        assertThat(loaded.targets().get(0).target()).isEqualTo(defaultLinux);
        assertThat(loaded.targets().get(1).target()).isEqualTo(winBox);

        // RFB row with null port/width/height defaults port to 5900 and geometry to standard
        jdbc.update(
            "UPDATE managed_target SET desktop_backend = 'RFB', desktop_enabled = 1, desktop_port = NULL, desktop_width = NULL, desktop_height = NULL WHERE id = 'default'"
        );
        ManagedTargetSnapshot reloaded = store.loadAll();
        assertThat(reloaded.targets().getFirst().target().desktop())
            .isEqualTo(new DesktopSettings.AttachedRfb(Toggle.ON, 5900, DesktopGeometry.standard()));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0611")
    @Test
    @DisplayName("loadAll fails closed with IllegalStateException when stored desktop_backend is unrecognized")
    void loadAllFailsClosedOnUnsupportedStoredDesktopBackend() {
        DriverManagerDataSource isolated = new DriverManagerDataSource(
            "jdbc:h2:mem:bad_desk_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1",
            "sa",
            ""
        );
        JdbcTemplate raw = new JdbcTemplate(isolated);
        raw.execute("CREATE TABLE managed_target_state (id SMALLINT PRIMARY KEY, version BIGINT NOT NULL, updated_at TIMESTAMP(6) NOT NULL)");
        raw.execute("""
            CREATE TABLE managed_profile (
                alias VARCHAR(80) PRIMARY KEY, owner_target_id VARCHAR(32), origin VARCHAR(10) NOT NULL,
                host VARCHAR(253) NOT NULL, port INTEGER NOT NULL, username VARCHAR(256) NOT NULL,
                trusted_host_key VARCHAR(256), via_alias VARCHAR(80), auth_method VARCHAR(10) NOT NULL,
                key_ref VARCHAR(1024), keychain_entry VARCHAR(256), workdir VARCHAR(1024),
                access_mode VARCHAR(10) NOT NULL, tty_mode VARCHAR(6) NOT NULL, cert_flag SMALLINT NOT NULL,
                key_secret_id CHAR(48), password_secret_id CHAR(48), passphrase_secret_id CHAR(48), updated_at TIMESTAMP(6) NOT NULL
            )
            """);
        raw.execute("""
            CREATE TABLE managed_target (
                id VARCHAR(32) PRIMARY KEY, display_name VARCHAR(80) NOT NULL, origin VARCHAR(10) NOT NULL,
                read_profile VARCHAR(80) NOT NULL, write_profile VARCHAR(80) NOT NULL, credential_revision VARCHAR(32) NOT NULL,
                enabled_flag SMALLINT NOT NULL, os VARCHAR(8) NOT NULL, posix_python VARCHAR(1024), allowed_root VARCHAR(1024),
                windows_workdir VARCHAR(1024), windows_python VARCHAR(1024), queue_capacity INTEGER, max_concurrency INTEGER,
                desktop_backend VARCHAR(16) NOT NULL, desktop_enabled SMALLINT NOT NULL, desktop_port INTEGER,
                desktop_width INTEGER, desktop_height INTEGER, desktop_credential_ref VARCHAR(256), updated_at TIMESTAMP(6) NOT NULL
            )
            """);
        raw.update("INSERT INTO managed_target_state (id, version, updated_at) VALUES (1, 1, ?)", timestamps.write(NOW));
        raw.update(
            "INSERT INTO managed_target (id, display_name, origin, read_profile, write_profile, credential_revision, enabled_flag, os, desktop_backend, desktop_enabled, updated_at) "
                + "VALUES ('bad', 'Bad Target', 'MANAGED', 'bad_ro', 'bad_rw', 'v1', 1, 'LINUX', 'SPICE', 1, ?)",
            timestamps.write(NOW)
        );

        JdbcManagedTargetStore isolatedStore = new JdbcManagedTargetStore(JdbcClient.create(isolated), raw, timestamps);
        assertThatThrownBy(isolatedStore::loadAll)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Unsupported stored desktop backend: SPICE")
            .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0612")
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
                java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(new byte[FileTargetSecretStore.MAX_ENVELOPE_BYTES + 1]);
                while (buffer.hasRemaining()) {
                    assertThat(ch.write(buffer)).isPositive();
                }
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0613")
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
        FileTargetSecretStore failingStore = new FileTargetSecretStore(roots, keyring, storages, random, (_, _, _) -> {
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
        assertThatThrownBy(() -> fileRootStore.deleteIfExists("b".repeat(48)))
            .isInstanceOf(UnsafeStorageException.class);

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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0614")
    @Test
    @DisplayName("FileTargetSecretStore.resolve propagates unexpected RuntimeExceptions while failing closed on expected storage and keyring errors")
    void resolvePropagatesUnexpectedRuntimeExceptionsWhileFailingClosedOnStorageFailures(@TempDir Path dir) {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        Clock fixedClock = Clock.fixed(NOW, ZoneOffset.UTC);
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, fixedClock, null);
        FileTargetSecretStore normalStore = new FileTargetSecretStore(roots, keyring, storages, random);
        ProfileAlias alias = new ProfileAlias("prod_rw");

        String secretId = normalStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("top-secret"));

        // Unexpected programming bugs must propagate instead of being masked as Missing
        AttachmentKeyring npeKeyring = new AttachmentKeyring(roots, storages, random, fixedClock, null) {
            @Override
            public synchronized Optional<SecretKey> findKey(String keyId) {
                throw new NullPointerException("unexpected keyring bug");
            }
        };
        FileTargetSecretStore npeStore = new FileTargetSecretStore(roots, npeKeyring, storages, random);
        assertThatThrownBy(() -> npeStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("unexpected keyring bug");

        AttachmentKeyring iaeKeyring = new AttachmentKeyring(roots, storages, random, fixedClock, null) {
            @Override
            public synchronized Optional<SecretKey> findKey(String keyId) {
                throw new IllegalArgumentException("unexpected argument bug");
            }
        };
        FileTargetSecretStore iaeStore = new FileTargetSecretStore(roots, iaeKeyring, storages, random);
        assertThatThrownBy(() -> iaeStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("unexpected argument bug");

        // Expected storage and keyring failures continue to fail closed as Missing
        for (RuntimeException expectedStorageFailure : List.of(
            new UncheckedIOException(new IOException("simulated disk read error")),
            new UnsafeStorageException(roots.keyring().toString(), UnsafeStorageException.Reason.ACCESS_CONTROL, "permissions widened"),
            new IllegalStateException("Malformed attachment keyring entry")
        )) {
            AttachmentKeyring failingKeyring = new AttachmentKeyring(roots, storages, random, fixedClock, null) {
                @Override
                public synchronized Optional<SecretKey> findKey(String keyId) {
                    throw expectedStorageFailure;
                }
            };
            FileTargetSecretStore failingStore = new FileTargetSecretStore(roots, failingKeyring, storages, random);
            assertThat(failingStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0615")
    @Test
    @DisplayName("FileTargetSecretStore constructor proactively rejects UNC, device, and reserved Windows device paths")
    void constructorRejectsUncAndDeviceSecretRootsProactively(@TempDir Path dir) throws IOException {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        StorageRoots validRoots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        AttachmentKeyring keyring = new AttachmentKeyring(validRoots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);

        for (Path unsafeArtifacts : List.of(
            Path.of("\\\\127.0.0.1\\share\\opermand"),
            Path.of("\\\\.\\pipe\\opermand"),
            Path.of("\\\\?\\UNC\\127.0.0.1\\share\\opermand"),
            dir.resolve("CON"),
            dir.resolve("CON").resolve("..").resolve("secrets"),
            dir.resolve("nul.txt")
        )) {
            StorageRoots unsafeRoots = new StorageRoots(unsafeArtifacts, dir.resolve("outputs"));
            assertThatThrownBy(() -> new FileTargetSecretStore(unsafeRoots, keyring, storages, random))
                .as("root=%s", unsafeArtifacts)
                .isInstanceOfSatisfying(UnsafeStorageException.class,
                    ex -> assertThat(ex.reasonKind()).isEqualTo(UnsafeStorageException.Reason.UNSAFE_PATH));
        }

        // Verify TestStorage.readStreamUtf8 propagates stream I/O failures with cause instead of returning empty text
        try (java.io.InputStream brokenStream = new java.io.InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("simulated stream failure");
            }
        }) {
            assertThatThrownBy(() -> TestStorage.readStreamUtf8(brokenStream))
                .isInstanceOf(java.io.UncheckedIOException.class)
                .hasCauseInstanceOf(IOException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0616")
    @Test
    @DisplayName("FileTargetSecretStore attaches temp cleanup IOException as suppressed when writeEnvelope fails")
    void writeEnvelopeAttachesSuppressedExceptionWhenTempCleanupFails(@TempDir Path dir) throws IOException {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        ProfileAlias alias = new ProfileAlias("prod_rw");
        List<Path> blockedDirs = new ArrayList<>();

        FileTargetSecretStore failingCleanupStore = new FileTargetSecretStore(roots, keyring, storages, random, (src, _, _) -> {
            Files.delete(src);
            Files.createDirectory(src);
            Files.writeString(src.resolve("blocker"), "keep");
            blockedDirs.add(src);
            throw new IOException("simulated move failure");
        });

        try {
            assertThatThrownBy(() -> failingCleanupStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("secret-val")))
                .isInstanceOf(UncheckedIOException.class)
                .hasCauseInstanceOf(IOException.class)
                .satisfies(thrown -> {
                    assertThat(thrown.getCause().getMessage()).isEqualTo("simulated move failure");
                    assertThat(thrown.getSuppressed()).hasSize(1);
                    assertThat(thrown.getSuppressed()[0]).isInstanceOf(DirectoryNotEmptyException.class);
                });

            FileTargetSecretStore runtimeFailingCleanupStore = new FileTargetSecretStore(roots, keyring, storages, random, (src, _, _) -> {
                Files.delete(src);
                Files.createDirectory(src);
                Files.writeString(src.resolve("blocker"), "keep");
                blockedDirs.add(src);
                throw new IllegalStateException("simulated runtime move failure");
            });
            assertThatThrownBy(() -> runtimeFailingCleanupStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("secret-val")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated runtime move failure")
                .satisfies(thrown -> {
                    assertThat(thrown.getSuppressed()).hasSize(1);
                    assertThat(thrown.getSuppressed()[0]).isInstanceOf(DirectoryNotEmptyException.class);
                });
        } finally {
            for (Path blocked : blockedDirs) {
                Files.deleteIfExists(blocked.resolve("blocker"));
                Files.deleteIfExists(blocked);
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0617")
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
        assertThatThrownBy(() -> ancestorStore.deleteIfExists(realId))
            .isInstanceOf(UnsafeStorageException.class);
        assertThat(Files.isRegularFile(realInside)).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0618")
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
        Path directJunction = TestStorage.createNtfsJunction(directData.resolve("target-secrets"), realRoots.targetSecrets());
        Path ancestorJunction = null;
        try {
            StorageRoots directRoots = new StorageRoots(directData.resolve("artifacts"), directData.resolve("outputs"));
            FileTargetSecretStore directStore = new FileTargetSecretStore(directRoots, keyring, storages, random);
            assertThat(directStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
            assertThatThrownBy(() -> directStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
                .isInstanceOf(UncheckedIOException.class);
            assertThatThrownBy(() -> directStore.deleteIfExists(secretId))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.isRegularFile(realSecretFile)).isTrue();

            // 2. Ancestor NTFS junction above target-secrets folder
            ancestorJunction = TestStorage.createNtfsJunction(dir.resolve("ancestor-junction-data"), dir.resolve("real-data"));
            StorageRoots ancestorRoots = new StorageRoots(ancestorJunction.resolve("artifacts"), ancestorJunction.resolve("outputs"));
            FileTargetSecretStore ancestorStore = new FileTargetSecretStore(ancestorRoots, keyring, storages, random);
            assertThat(ancestorStore.resolve(secretId, alias, TargetSecretKind.PASSWORD))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
            assertThatThrownBy(() -> ancestorStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked-ancestor")))
                .isInstanceOf(UncheckedIOException.class);
            assertThatThrownBy(() -> ancestorStore.deleteIfExists(secretId))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.isRegularFile(realSecretFile)).isTrue();
        } finally {
            if (ancestorJunction != null) {
                Files.deleteIfExists(ancestorJunction);
            }
            Files.deleteIfExists(directJunction);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0619")
    @Test
    @DisplayName("FileTargetSecretStore rejects unnormalized traversal through directory links, retries transient move AccessDeniedException, and handles tampered AEAD payloads")
    void rejectsTraversalThroughDirectoryLinksAndRetriesTransientMoveErrors(@TempDir Path dir) throws Exception {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        SecureRandom random = new SecureRandom();
        ProfileAlias alias = new ProfileAlias("retry_rw");

        // 1. Transient AccessDeniedException during move is retried via shared PrivateFileVault move policy
        StorageRoots retryRoots = new StorageRoots(dir.resolve("retry-data").resolve("artifacts"), dir.resolve("retry-data").resolve("outputs"));
        AttachmentKeyring keyring = new AttachmentKeyring(retryRoots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        java.util.concurrent.atomic.AtomicInteger moveAttempts = new java.util.concurrent.atomic.AtomicInteger();
        FileTargetSecretStore retryingStore = new FileTargetSecretStore(retryRoots, keyring, storages, random, (src, dst, opts) -> {
            if (moveAttempts.incrementAndGet() <= 2) {
                throw new java.nio.file.AccessDeniedException(src.toString(), dst.toString(), "transient antivirus lock");
            }
            Files.move(src, dst, opts);
        });
        String storedId = retryingStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("retried-secret"));
        assertThat(moveAttempts.get()).isEqualTo(3);
        assertThat(retryingStore.resolve(storedId, alias, TargetSecretKind.PASSWORD))
            .isEqualTo(new TargetSecretStore.SecretResolution.Found(SecretValue.of("retried-secret")));

        // 2. Tampering ciphertext triggers AEADBadTagException handling and returns Missing
        Path encFile = retryRoots.targetSecrets().resolve(storedId + ".enc");
        byte[] tampered = Files.readAllBytes(encFile);
        tampered[tampered.length - 1] ^= 0x01;
        Files.write(encFile, tampered);
        assertThat(retryingStore.resolve(storedId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        // 3. Unnormalized root path traversing through a directory link (base/linked/../retry-data/...) is rejected
        Path externalDir = Files.createDirectories(dir.resolve("external-link-target"));
        Path linked = TestStorage.createDirectoryLink(dir.resolve("linked-hop"), externalDir);
        try {
            Path traversalBase = dir.resolve("linked-hop").resolve("..").resolve("retry-data");
            StorageRoots traversalRoots = new StorageRoots(traversalBase.resolve("artifacts"), traversalBase.resolve("outputs"));
            FileTargetSecretStore traversalStore = new FileTargetSecretStore(traversalRoots, keyring, storages, random);
            assertThatThrownBy(() -> traversalStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked")))
                .isInstanceOf(UncheckedIOException.class);
            assertThat(traversalStore.resolve(storedId, alias, TargetSecretKind.PASSWORD))
                .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);
            assertThatThrownBy(() -> traversalStore.deleteIfExists(storedId))
                .isInstanceOf(UnsafeStorageException.class);
            assertThat(Files.isRegularFile(encFile)).isTrue();
        } finally {
            Files.deleteIfExists(linked);
        }

        // 4. Cryptographic failure (invalid AES key length -> GeneralSecurityException) fails closed as Missing
        String validId = retryingStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("valid-for-crypto-check"));
        AttachmentKeyring badKeyLengthRing = new AttachmentKeyring(retryRoots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null) {
            @Override
            public synchronized Optional<SecretKey> findKey(String keyId) {
                return Optional.of(new javax.crypto.spec.SecretKeySpec(new byte[5], "AES"));
            }
        };
        FileTargetSecretStore badCryptoStore = new FileTargetSecretStore(retryRoots, badKeyLengthRing, storages, random);
        assertThat(badCryptoStore.resolve(validId, alias, TargetSecretKind.PASSWORD))
            .isInstanceOf(TargetSecretStore.SecretResolution.Missing.class);

        // 5. UnsafeStorageException during moveReplacingWithSync is translated to UncheckedIOException and temp file is cleaned up
        FileTargetSecretStore unsafeMoveStore = new FileTargetSecretStore(retryRoots, keyring, storages, random, (_, dst, _) -> {
            throw new UnsafeStorageException(dst.toString(), UnsafeStorageException.Reason.LINK_OR_REPARSE, "simulated link race during move");
        });
        assertThatThrownBy(() -> unsafeMoveStore.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("blocked-by-move-safety")))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class)
            .satisfies(ex -> assertThat(ex.getCause().getCause()).isInstanceOf(UnsafeStorageException.class));
        try (var files = Files.list(retryRoots.targetSecrets())) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).noneMatch(name -> name.startsWith(".tmp-"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0620")
    @Test
    @DisplayName("FileTargetSecretStore.deleteIfExists propagates IOException wrapped in UncheckedIOException with cause preserved")
    void deleteIfExistsPropagatesIoFailure(@TempDir Path dir) {
        StorageRoots roots = new StorageRoots(dir.resolve("artifacts"), dir.resolve("outputs"));
        PrivateStorages storages = TestStorage.rules();
        SecureRandom random = new SecureRandom();
        AttachmentKeyring keyring = new AttachmentKeyring(roots, storages, random, Clock.fixed(NOW, ZoneOffset.UTC), null);
        FileTargetSecretStore store = new FileTargetSecretStore(
            roots,
            keyring,
            storages,
            random,
            Files::move,
            _ -> {
                throw new IOException("simulated delete failure");
            }
        );
        ProfileAlias alias = new ProfileAlias("del_rw");
        String secretId = store.store(alias, TargetSecretKind.PASSWORD, SecretValue.of("keep-on-delete-fail"));
        assertThatThrownBy(() -> store.deleteIfExists(secretId))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(IOException.class)
            .satisfies(ex -> assertThat(ex.getCause().getMessage()).isEqualTo("simulated delete failure"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0621")
    @Test
    @DisplayName("JdbcManagedTargetStore atomic upserts insert and update via Savepoint without SELECT COUNT(*) TOCTOU")
    void atomicUpsertsWorkWithJdbcOperations() {
        JdbcManagedTargetStore store = new JdbcManagedTargetStore(jdbcClient, jdbc, timestamps);
        store.initializeSeed(new ManagedTargetSnapshot(1L, NOW, List.of(), List.of()));

        ManagedProfileRecord profile = new ManagedProfileRecord(
            new ProfileAlias("atomic_ro"), new TargetId("atomic_node"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.9", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        ManagedProfileRecord writeProfile = new ManagedProfileRecord(
            new ProfileAlias("atomic_rw"), new TargetId("atomic_node"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.9", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        store.upsertProfile(profile);
        store.upsertProfile(writeProfile);
        store.upsertProfile(new ManagedProfileRecord(
            profile.alias(), profile.ownerTargetId(), TargetOrigin.MANAGED, profile.connection(), true, Setting.unset(), null, null, null, NOW.plusSeconds(5)
        ));
        Target target = new Target(
            new TargetId("atomic_node"), TargetDisplayName.of("Atomic Node"),
            new ProfileAlias("atomic_ro"), new ProfileAlias("atomic_rw"), new ProfileAlias("v1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
            new DesktopSettings.NoDesktop(), Setting.unset()
        );
        store.upsertTarget(new ManagedTargetRecord(target, TargetOrigin.MANAGED, NOW));
        store.upsertTarget(new ManagedTargetRecord(
            new Target(
                target.id(), TargetDisplayName.of("Atomic Node Updated"),
                target.readProfile(), target.writeProfile(), new ProfileAlias("v2"),
                Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
                Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
                new DesktopSettings.NoDesktop(), Setting.unset()
            ),
            TargetOrigin.MANAGED, NOW.plusSeconds(5)
        ));

        ManagedTargetSnapshot loaded = store.loadAll();
        assertThat(loaded.profiles()).hasSize(2);
        assertThat(loaded.profiles().stream().filter(p -> p.alias().value().equals("atomic_ro")).findFirst().orElseThrow().cert()).isTrue();
        assertThat(loaded.targets()).hasSize(1);
        assertThat(loaded.targets().getFirst().target().displayName().value()).isEqualTo("Atomic Node Updated");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1010")
    @Test
    @DisplayName("JdbcManagedTargetStore retries upsert when a concurrent DELETE removes the row between UPDATE and INSERT")
    void upsertRetriesAfterConcurrentDeleteRace() {
        java.util.concurrent.atomic.AtomicBoolean deletedOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean targetDeletedOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
        org.springframework.jdbc.core.simple.JdbcClient racingClient = (org.springframework.jdbc.core.simple.JdbcClient) java.lang.reflect.Proxy.newProxyInstance(
            org.springframework.jdbc.core.simple.JdbcClient.class.getClassLoader(),
            new Class<?>[] {org.springframework.jdbc.core.simple.JdbcClient.class},
            (_, method, args) -> {
                Object result;
                try {
                    result = method.invoke(jdbcClient, args);
                } catch (java.lang.reflect.InvocationTargetException ex) {
                    throw ex.getTargetException();
                }
                if ("sql".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof String sql
                    && (sql.trim().startsWith("UPDATE managed_profile") || sql.trim().startsWith("UPDATE managed_target"))
                    && result instanceof org.springframework.jdbc.core.simple.JdbcClient.StatementSpec realSpec) {
                    boolean isTarget = sql.trim().startsWith("UPDATE managed_target");
                    return java.lang.reflect.Proxy.newProxyInstance(
                        org.springframework.jdbc.core.simple.JdbcClient.StatementSpec.class.getClassLoader(),
                        new Class<?>[] {org.springframework.jdbc.core.simple.JdbcClient.StatementSpec.class},
                        (specProxy, sm, sargs) -> {
                            if ("update".equals(sm.getName())) {
                                if (!isTarget && deletedOnce.compareAndSet(false, true)) {
                                    jdbc.update("DELETE FROM managed_profile WHERE alias = ?", "race_del_ro");
                                } else if (isTarget && targetDeletedOnce.compareAndSet(false, true)) {
                                    jdbc.update("DELETE FROM managed_target WHERE id = ?", "race_del_node");
                                }
                            }
                            Object sr;
                            try {
                                sr = sm.invoke(realSpec, sargs);
                            } catch (java.lang.reflect.InvocationTargetException ex) {
                                throw ex.getTargetException();
                            }
                            return sr == realSpec ? specProxy : sr;
                        }
                    );
                }
                return result;
            }
        );
        JdbcManagedTargetStore seedStore = new JdbcManagedTargetStore(jdbcClient, jdbc, timestamps);
        seedStore.initializeSeed(new ManagedTargetSnapshot(1L, NOW, List.of(), List.of()));
        ManagedProfileRecord profile = new ManagedProfileRecord(
            new ProfileAlias("race_del_ro"), new TargetId("race_del_node"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.10", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_ONLY, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        seedStore.upsertProfile(profile);
        ManagedProfileRecord rwProfile = new ManagedProfileRecord(
            new ProfileAlias("race_del_rw"), new TargetId("race_del_node"), TargetOrigin.MANAGED,
            new ConnectionProfile("10.0.0.10", 22, "ops", Setting.given(PIN), Setting.unset(),
                AuthMethod.KEY, Setting.given("~/.ssh/id"), Setting.given("/srv"), AccessMode.READ_WRITE, TtyMode.NO_TTY),
            false, Setting.unset(), null, null, null, NOW
        );
        seedStore.upsertProfile(rwProfile);
        JdbcManagedTargetStore racingStore = new JdbcManagedTargetStore(racingClient, jdbc, timestamps);
        racingStore.upsertProfile(new ManagedProfileRecord(
            profile.alias(), profile.ownerTargetId(), TargetOrigin.MANAGED, profile.connection(), true, Setting.unset(), null, null, null, NOW.plusSeconds(2)
        ));
        ManagedTargetRecord target = new ManagedTargetRecord(
            new Target(
                new TargetId("race_del_node"), TargetDisplayName.of("Race Node"),
                profile.alias(), rwProfile.alias(), new ProfileAlias("v1"),
                Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
                Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
                new DesktopSettings.NoDesktop(), Setting.unset()
            ),
            TargetOrigin.MANAGED, NOW
        );
        seedStore.upsertTarget(target);
        racingStore.upsertTarget(new ManagedTargetRecord(
            new Target(
                new TargetId("race_del_node"), TargetDisplayName.of("Race Node Updated"),
                profile.alias(), rwProfile.alias(), new ProfileAlias("v2"),
                Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
                Setting.unset(), new CapacityOverride.Inherited(), new CapacityOverride.Inherited(),
                new DesktopSettings.NoDesktop(), Setting.unset()
            ),
            TargetOrigin.MANAGED, NOW.plusSeconds(2)
        ));
        assertThat(deletedOnce.get()).isTrue();
        assertThat(targetDeletedOnce.get()).isTrue();
        assertThat(seedStore.loadAll().profiles())
            .anyMatch(p -> p.alias().value().equals("race_del_ro") && p.cert());
        assertThat(seedStore.loadAll().targets())
            .anyMatch(t -> t.target().id().value().equals("race_del_node")
                && t.target().displayName().value().equals("Race Node Updated"));
    }

    private static DesktopLeaseStore recordingLeaseStore(List<DesktopLeaseRecord> openLeases) {
        return new DesktopLeaseStore() {
            @Override public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey k) { return Optional.empty(); }
            @Override public Optional<DesktopLeaseRecord> findBySessionId(String s) { return Optional.empty(); }
            @Override public void insert(DesktopLeaseRecord r) { openLeases.add(r); }
            @Override public boolean closeIfOpen(String s, long v, Instant t) { return false; }
            @Override public boolean expireIfOpen(String s, long v, Instant t) { return false; }
            @Override public int expireAllOpen(Instant t) { return 0; }
            @Override public List<DesktopLeaseRecord> listOpen() { return openLeases; }
            @Override public long countOpen() { return openLeases.size(); }
        };
    }
}
