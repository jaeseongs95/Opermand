package io.github.jaeseongs95.opermand.store.target;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

import io.github.jaeseongs95.opermand.app.target.ManagedProfileRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetRecord;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetSnapshot;
import io.github.jaeseongs95.opermand.app.target.ManagedTargetStore;
import io.github.jaeseongs95.opermand.app.target.TargetOrigin;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopBackend;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.store.JdbcSavepoints;
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * JDBC persistence adapter for {@link ManagedTargetStore} over {@code managed_target_state}, {@code managed_profile},
 * and {@code managed_target}. Declares no transactions (Principles 4.4).
 */
public class JdbcManagedTargetStore implements ManagedTargetStore {

    private record StateRow(long version, Instant updatedAt) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(JdbcManagedTargetStore.class);
    private static final JdbcSavepoints SAVEPOINTS = new JdbcSavepoints(LOG);
    private static final int BATCH_SIZE = 200;
    private static final int MAX_UPSERT_ATTEMPTS = 8;

    private static final String INSERT_PROFILE_PS_SQL = """
        INSERT INTO managed_profile (
            alias, owner_target_id, origin, host, port, username, trusted_host_key, via_alias,
            auth_method, key_ref, keychain_entry, workdir, access_mode, tty_mode, cert_flag,
            key_secret_id, password_secret_id, passphrase_secret_id, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """;

    private static final String INSERT_TARGET_PS_SQL = """
        INSERT INTO managed_target (
            id, display_name, origin, read_profile, write_profile, credential_revision, enabled_flag,
            os, posix_python, allowed_root, windows_workdir, windows_python, queue_capacity, max_concurrency,
            desktop_backend, desktop_enabled, desktop_port, desktop_width, desktop_height, desktop_credential_ref,
            updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """;

    private final JdbcClient jdbc;
    private final JdbcOperations jdbcOperations;
    private final UtcTimestamps timestamps;

    public JdbcManagedTargetStore(JdbcClient jdbc, UtcTimestamps timestamps) {
        this(jdbc, null, timestamps);
    }

    public JdbcManagedTargetStore(JdbcClient jdbc, JdbcOperations jdbcOperations, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.jdbcOperations = jdbcOperations;
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public boolean isInitialized() {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM managed_target_state WHERE id = 1")
            .query(Integer.class)
            .single();
        return count > 0;
    }

    @Override
    public ManagedTargetSnapshot loadAll() {
        StateRow state = jdbc.sql("SELECT version, updated_at FROM managed_target_state WHERE id = 1")
            .query((rs, _) -> new StateRow(
                rs.getLong("version"),
                timestamps.read(rs.getObject("updated_at", LocalDateTime.class))
            ))
            .single();

        List<ManagedProfileRecord> profiles = jdbc.sql("""
            SELECT alias, owner_target_id, origin, host, port, username, trusted_host_key, via_alias,
                   auth_method, key_ref, keychain_entry, workdir, access_mode, tty_mode, cert_flag,
                   key_secret_id, password_secret_id, passphrase_secret_id, updated_at
            FROM managed_profile
            ORDER BY alias
            """)
            .query((rs, _) -> {
                String alias = rs.getString("alias");
                String ownerTargetId = rs.getString("owner_target_id");
                String trustedHostKey = rs.getString("trusted_host_key");
                String viaAlias = rs.getString("via_alias");
                String keyRef = rs.getString("key_ref");
                String keychainEntry = rs.getString("keychain_entry");
                String workdir = rs.getString("workdir");
                ConnectionProfile conn = new ConnectionProfile(
                    rs.getString("host"),
                    rs.getInt("port"),
                    rs.getString("username"),
                    trustedHostKey != null ? Setting.given(trustedHostKey) : Setting.unset(),
                    viaAlias != null ? Setting.given(new ProfileAlias(viaAlias)) : Setting.unset(),
                    AuthMethod.valueOf(rs.getString("auth_method")),
                    keyRef != null ? Setting.given(keyRef) : Setting.unset(),
                    workdir != null ? Setting.given(workdir) : Setting.unset(),
                    AccessMode.valueOf(rs.getString("access_mode")),
                    TtyMode.valueOf(rs.getString("tty_mode"))
                );
                return new ManagedProfileRecord(
                    new ProfileAlias(alias),
                    ownerTargetId != null ? new TargetId(ownerTargetId) : null,
                    TargetOrigin.valueOf(rs.getString("origin")),
                    conn,
                    rs.getInt("cert_flag") == 1,
                    keychainEntry != null ? Setting.given(keychainEntry) : Setting.unset(),
                    trimSecretId(rs.getString("key_secret_id")),
                    trimSecretId(rs.getString("password_secret_id")),
                    trimSecretId(rs.getString("passphrase_secret_id")),
                    timestamps.read(rs.getObject("updated_at", LocalDateTime.class))
                );
            })
            .list();

        List<ManagedTargetRecord> targets = jdbc.sql("""
            SELECT id, display_name, origin, read_profile, write_profile, credential_revision, enabled_flag,
                   os, posix_python, allowed_root, windows_workdir, windows_python, queue_capacity, max_concurrency,
                   desktop_backend, desktop_enabled, desktop_port, desktop_width, desktop_height, desktop_credential_ref,
                   updated_at
            FROM managed_target
            ORDER BY id
            """)
            .query((rs, _) -> {
                TargetOs os = TargetOs.valueOf(rs.getString("os"));
                String posixPython = rs.getString("posix_python");
                String allowedRoot = rs.getString("allowed_root");
                String windowsWorkdir = rs.getString("windows_workdir");
                String windowsPython = rs.getString("windows_python");
                Integer qCap = readNullableInt(rs, "queue_capacity");
                Integer maxConc = readNullableInt(rs, "max_concurrency");

                WindowsRuntime windows = os == TargetOs.WINDOWS
                    ? new WindowsRuntime(
                        windowsWorkdir != null ? Setting.given(new WindowsDirectory(windowsWorkdir)) : Setting.unset(),
                        windowsPython != null ? Setting.given(new WindowsPythonExecutable(windowsPython)) : Setting.unset()
                    )
                    : WindowsRuntime.none();

                DesktopSettings desktop = readDesktopSettings(
                    rs.getString("desktop_backend"),
                    rs.getInt("desktop_enabled") == 1,
                    readNullableInt(rs, "desktop_port"),
                    readNullableInt(rs, "desktop_width"),
                    readNullableInt(rs, "desktop_height"),
                    rs.getString("desktop_credential_ref")
                );

                Target target = new Target(
                    new TargetId(rs.getString("id")),
                    new TargetDisplayName(rs.getString("display_name")),
                    new ProfileAlias(rs.getString("read_profile")),
                    new ProfileAlias(rs.getString("write_profile")),
                    new ProfileAlias(rs.getString("credential_revision")),
                    rs.getInt("enabled_flag") == 1 ? Toggle.ON : Toggle.OFF,
                    os,
                    windows,
                    posixPython != null ? Setting.given(new PosixPythonExecutable(posixPython)) : Setting.unset(),
                    qCap != null ? new CapacityOverride.Explicit(new Capacity(qCap)) : new CapacityOverride.Inherited(),
                    maxConc != null ? new CapacityOverride.Explicit(new Capacity(maxConc)) : new CapacityOverride.Inherited(),
                    desktop,
                    allowedRoot != null ? Setting.given(new PosixRemotePath(allowedRoot)) : Setting.unset()
                );
                return new ManagedTargetRecord(
                    target,
                    TargetOrigin.valueOf(rs.getString("origin")),
                    timestamps.read(rs.getObject("updated_at", LocalDateTime.class))
                );
            })
            .list();
        targets.sort(Comparator.comparingInt((ManagedTargetRecord r) -> "default".equals(r.target().id().value()) ? 0 : 1)
            .thenComparing(r -> r.target().id().value()));

        return new ManagedTargetSnapshot(state.version(), state.updatedAt(), profiles, targets);
    }

    @Override
    public void initializeSeed(ManagedTargetSnapshot initial) {
        Objects.requireNonNull(initial, "initial");
        jdbc.sql("INSERT INTO managed_target_state (id, version, updated_at) VALUES (1, :version, :updatedAt)")
            .param("version", initial.version(), Types.BIGINT)
            .param("updatedAt", timestamps.write(initial.updatedAt()), Types.TIMESTAMP)
            .update();
        if (jdbcOperations != null) {
            jdbcOperations.batchUpdate(
                INSERT_PROFILE_PS_SQL,
                initial.profiles(),
                BATCH_SIZE,
                (ps, profile) -> bindProfileInsert(ps, profile, timestamps)
            );
            jdbcOperations.batchUpdate(
                INSERT_TARGET_PS_SQL,
                initial.targets(),
                BATCH_SIZE,
                (ps, targetRecord) -> bindTargetInsert(ps, targetRecord, timestamps)
            );
            return;
        }
        for (ManagedProfileRecord profile : initial.profiles()) {
            upsertProfile(profile);
        }
        for (ManagedTargetRecord target : initial.targets()) {
            upsertTarget(target);
        }
    }

    @Override
    public boolean advanceVersion(long expectedVersion, Instant updatedAt) {
        Objects.requireNonNull(updatedAt, "updatedAt");
        int updated = jdbc.sql("""
            UPDATE managed_target_state
            SET version = version + 1, updated_at = :updatedAt
            WHERE id = 1 AND version = :expectedVersion
            """)
            .param("updatedAt", timestamps.write(updatedAt), Types.TIMESTAMP)
            .param("expectedVersion", expectedVersion, Types.BIGINT)
            .update();
        return updated == 1;
    }

    @Override
    public void upsertProfile(ManagedProfileRecord profile) {
        Objects.requireNonNull(profile, "profile");
        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            if (updateProfile(profile) > 0 || tryInsertProfile(profile)) {
                return;
            }
        }
        throw new IllegalStateException("Concurrent modification prevented upserting profile " + profile.alias().value());
    }

    private record ProfileColumns(
        String alias,
        String ownerTargetId,
        String origin,
        String host,
        int port,
        String username,
        String pinnedHostKey,
        String viaAlias,
        String authMethod,
        String keyRef,
        String keychainEntry,
        String workdir,
        String accessMode,
        String ttyMode,
        int certFlag,
        String keySecretId,
        String passwordSecretId,
        String passphraseSecretId,
        LocalDateTime updatedAt
    ) {
    }

    private ProfileColumns toProfileColumns(ManagedProfileRecord profile) {
        ConnectionProfile conn = profile.connection();
        return new ProfileColumns(
            profile.alias().value(),
            profile.ownerTargetId() != null ? profile.ownerTargetId().value() : null,
            profile.origin().name(),
            conn.host(),
            conn.port(),
            conn.user(),
            conn.pinnedHostKey() instanceof Setting.Given<String>(String g) ? g : null,
            conn.via() instanceof Setting.Given<ProfileAlias>(ProfileAlias g) ? g.value() : null,
            conn.auth().name(),
            conn.keyRef() instanceof Setting.Given<String>(String g) ? g : null,
            profile.keychainEntry() instanceof Setting.Given<String>(String g) ? g : null,
            conn.workdir() instanceof Setting.Given<String>(String g) ? g : null,
            conn.access().name(),
            conn.tty().name(),
            profile.cert() ? 1 : 0,
            profile.keySecretId(),
            profile.passwordSecretId(),
            profile.passphraseSecretId(),
            timestamps.write(profile.updatedAt())
        );
    }

    private JdbcClient.StatementSpec bindProfileNamed(JdbcClient.StatementSpec spec, ProfileColumns cols) {
        return spec
            .param("alias", cols.alias(), Types.VARCHAR)
            .param("ownerTargetId", cols.ownerTargetId(), Types.VARCHAR)
            .param("origin", cols.origin(), Types.VARCHAR)
            .param("host", cols.host(), Types.VARCHAR)
            .param("port", cols.port(), Types.INTEGER)
            .param("username", cols.username(), Types.VARCHAR)
            .param("trustedHostKey", cols.pinnedHostKey(), Types.VARCHAR)
            .param("viaAlias", cols.viaAlias(), Types.VARCHAR)
            .param("authMethod", cols.authMethod(), Types.VARCHAR)
            .param("keyRef", cols.keyRef(), Types.VARCHAR)
            .param("keychainEntry", cols.keychainEntry(), Types.VARCHAR)
            .param("workdir", cols.workdir(), Types.VARCHAR)
            .param("accessMode", cols.accessMode(), Types.VARCHAR)
            .param("ttyMode", cols.ttyMode(), Types.VARCHAR)
            .param("certFlag", cols.certFlag(), Types.SMALLINT)
            .param("keySecretId", cols.keySecretId(), Types.CHAR)
            .param("passwordSecretId", cols.passwordSecretId(), Types.CHAR)
            .param("passphraseSecretId", cols.passphraseSecretId(), Types.CHAR)
            .param("updatedAt", cols.updatedAt(), Types.TIMESTAMP);
    }

    private int updateProfile(ManagedProfileRecord profile) {
        return bindProfileNamed(jdbc.sql("""
            UPDATE managed_profile
            SET owner_target_id = :ownerTargetId,
                origin = :origin,
                host = :host,
                port = :port,
                username = :username,
                trusted_host_key = :trustedHostKey,
                via_alias = :viaAlias,
                auth_method = :authMethod,
                key_ref = :keyRef,
                keychain_entry = :keychainEntry,
                workdir = :workdir,
                access_mode = :accessMode,
                tty_mode = :ttyMode,
                cert_flag = :certFlag,
                key_secret_id = :keySecretId,
                password_secret_id = :passwordSecretId,
                passphrase_secret_id = :passphraseSecretId,
                updated_at = :updatedAt
            WHERE alias = :alias
            """), toProfileColumns(profile)).update();
    }

    private boolean tryInsertProfile(ManagedProfileRecord profile) {
        if (jdbcOperations != null) {
            return tryInsertWithSavepoint(INSERT_PROFILE_PS_SQL, ps -> bindProfileInsert(ps, profile, timestamps));
        }
        try {
            bindProfileNamed(jdbc.sql("""
                INSERT INTO managed_profile (
                    alias, owner_target_id, origin, host, port, username, trusted_host_key, via_alias,
                    auth_method, key_ref, keychain_entry, workdir, access_mode, tty_mode, cert_flag,
                    key_secret_id, password_secret_id, passphrase_secret_id, updated_at
                ) VALUES (
                    :alias, :ownerTargetId, :origin, :host, :port, :username, :trustedHostKey, :viaAlias,
                    :authMethod, :keyRef, :keychainEntry, :workdir, :accessMode, :ttyMode, :certFlag,
                    :keySecretId, :passwordSecretId, :passphraseSecretId, :updatedAt
                )
                """), toProfileColumns(profile)).update();
            return true;
        } catch (DuplicateKeyException concurrent) {
            return false;
        } catch (DataIntegrityViolationException ex) {
            if (SAVEPOINTS.hasUniqueViolationSqlState(ex)) {
                return false;
            }
            throw ex;
        }
    }

    @Override
    public void upsertTarget(ManagedTargetRecord targetRecord) {
        Objects.requireNonNull(targetRecord, "targetRecord");
        for (int attempt = 0; attempt < MAX_UPSERT_ATTEMPTS; attempt++) {
            if (updateTarget(targetRecord) > 0 || tryInsertTarget(targetRecord)) {
                return;
            }
        }
        throw new IllegalStateException("Concurrent modification prevented upserting target " + targetRecord.target().id().value());
    }

    private record TargetColumns(
        String id,
        String displayName,
        String origin,
        String readProfile,
        String writeProfile,
        String credentialRevision,
        int enabledFlag,
        String os,
        String posixPython,
        String allowedRoot,
        String windowsWorkdir,
        String windowsPython,
        Integer queueCapacity,
        Integer maxConcurrency,
        DesktopColumns desktop,
        LocalDateTime updatedAt
    ) {
    }

    private TargetColumns toTargetColumns(ManagedTargetRecord targetRecord) {
        Target t = targetRecord.target();
        return new TargetColumns(
            t.id().value(),
            t.displayName().value(),
            targetRecord.origin().name(),
            t.readProfile().value(),
            t.writeProfile().value(),
            t.credentialRevision().value(),
            t.isEnabled() ? 1 : 0,
            t.os().name(),
            t.posixPython() instanceof Setting.Given<PosixPythonExecutable>(PosixPythonExecutable g) ? g.value() : null,
            t.allowedRoot() instanceof Setting.Given<PosixRemotePath>(PosixRemotePath g) ? g.value() : null,
            t.windows().workdir() instanceof Setting.Given<WindowsDirectory>(WindowsDirectory g) ? g.value() : null,
            t.windows().python() instanceof Setting.Given<WindowsPythonExecutable>(WindowsPythonExecutable g) ? g.value() : null,
            t.queueCapacity() instanceof CapacityOverride.Explicit(Capacity ex) ? ex.value() : null,
            t.maxConcurrency() instanceof CapacityOverride.Explicit(Capacity ex) ? ex.value() : null,
            toDesktopColumns(t.desktop()),
            timestamps.write(targetRecord.updatedAt())
        );
    }

    private JdbcClient.StatementSpec bindTargetNamed(JdbcClient.StatementSpec spec, TargetColumns cols) {
        return spec
            .param("id", cols.id(), Types.VARCHAR)
            .param("displayName", cols.displayName(), Types.VARCHAR)
            .param("origin", cols.origin(), Types.VARCHAR)
            .param("readProfile", cols.readProfile(), Types.VARCHAR)
            .param("writeProfile", cols.writeProfile(), Types.VARCHAR)
            .param("credentialRevision", cols.credentialRevision(), Types.VARCHAR)
            .param("enabledFlag", cols.enabledFlag(), Types.SMALLINT)
            .param("os", cols.os(), Types.VARCHAR)
            .param("posixPython", cols.posixPython(), Types.VARCHAR)
            .param("allowedRoot", cols.allowedRoot(), Types.VARCHAR)
            .param("windowsWorkdir", cols.windowsWorkdir(), Types.VARCHAR)
            .param("windowsPython", cols.windowsPython(), Types.VARCHAR)
            .param("queueCapacity", cols.queueCapacity(), Types.INTEGER)
            .param("maxConcurrency", cols.maxConcurrency(), Types.INTEGER)
            .param("desktopBackend", cols.desktop().backend(), Types.VARCHAR)
            .param("desktopEnabled", cols.desktop().enabled() ? 1 : 0, Types.SMALLINT)
            .param("desktopPort", cols.desktop().port(), Types.INTEGER)
            .param("desktopWidth", cols.desktop().width(), Types.INTEGER)
            .param("desktopHeight", cols.desktop().height(), Types.INTEGER)
            .param("desktopCredRef", cols.desktop().credentialRef(), Types.VARCHAR)
            .param("updatedAt", cols.updatedAt(), Types.TIMESTAMP);
    }

    private int updateTarget(ManagedTargetRecord targetRecord) {
        return bindTargetNamed(jdbc.sql("""
            UPDATE managed_target
            SET display_name = :displayName,
                origin = :origin,
                read_profile = :readProfile,
                write_profile = :writeProfile,
                credential_revision = :credentialRevision,
                enabled_flag = :enabledFlag,
                os = :os,
                posix_python = :posixPython,
                allowed_root = :allowedRoot,
                windows_workdir = :windowsWorkdir,
                windows_python = :windowsPython,
                queue_capacity = :queueCapacity,
                max_concurrency = :maxConcurrency,
                desktop_backend = :desktopBackend,
                desktop_enabled = :desktopEnabled,
                desktop_port = :desktopPort,
                desktop_width = :desktopWidth,
                desktop_height = :desktopHeight,
                desktop_credential_ref = :desktopCredRef,
                updated_at = :updatedAt
            WHERE id = :id
            """), toTargetColumns(targetRecord)).update();
    }

    private boolean tryInsertTarget(ManagedTargetRecord targetRecord) {
        if (jdbcOperations != null) {
            return tryInsertWithSavepoint(INSERT_TARGET_PS_SQL, ps -> bindTargetInsert(ps, targetRecord, timestamps));
        }
        try {
            bindTargetNamed(jdbc.sql("""
                INSERT INTO managed_target (
                    id, display_name, origin, read_profile, write_profile, credential_revision, enabled_flag,
                    os, posix_python, allowed_root, windows_workdir, windows_python, queue_capacity, max_concurrency,
                    desktop_backend, desktop_enabled, desktop_port, desktop_width, desktop_height, desktop_credential_ref,
                    updated_at
                ) VALUES (
                    :id, :displayName, :origin, :readProfile, :writeProfile, :credentialRevision, :enabledFlag,
                    :os, :posixPython, :allowedRoot, :windowsWorkdir, :windowsPython, :queueCapacity, :maxConcurrency,
                    :desktopBackend, :desktopEnabled, :desktopPort, :desktopWidth, :desktopHeight, :desktopCredRef,
                    :updatedAt
                )
                """), toTargetColumns(targetRecord)).update();
            return true;
        } catch (DuplicateKeyException concurrent) {
            return false;
        } catch (DataIntegrityViolationException ex) {
            if (SAVEPOINTS.hasUniqueViolationSqlState(ex)) {
                return false;
            }
            throw ex;
        }
    }

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement ps) throws SQLException;
    }

    private boolean tryInsertWithSavepoint(String sql, StatementBinder binder) {
        Boolean inserted = jdbcOperations.execute((ConnectionCallback<Boolean>) conn -> {
            Savepoint savepoint = conn.getAutoCommit() ? null : conn.setSavepoint();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                binder.bind(ps);
                ps.executeUpdate();
                SAVEPOINTS.releaseIfPresent(conn, savepoint);
                return Boolean.TRUE;
            } catch (SQLException ex) {
                if (JdbcSavepoints.UNIQUE_VIOLATION_SQL_STATE.equals(ex.getSQLState())) {
                    SAVEPOINTS.rollbackAndRelease(conn, savepoint);
                    return Boolean.FALSE;
                }
                SAVEPOINTS.rollbackAndReleaseOnError(conn, savepoint, ex);
                throw ex;
            }
        });
        return Boolean.TRUE.equals(inserted);
    }

    private static void bindProfileInsert(PreparedStatement ps, ManagedProfileRecord profile, UtcTimestamps timestamps) throws SQLException {
        ConnectionProfile conn = profile.connection();
        ps.setString(1, profile.alias().value());
        ps.setString(2, profile.ownerTargetId() != null ? profile.ownerTargetId().value() : null);
        ps.setString(3, profile.origin().name());
        ps.setString(4, conn.host());
        ps.setInt(5, conn.port());
        ps.setString(6, conn.user());
        ps.setString(7, conn.pinnedHostKey() instanceof Setting.Given<String>(String g) ? g : null);
        ps.setString(8, conn.via() instanceof Setting.Given<ProfileAlias>(ProfileAlias g) ? g.value() : null);
        ps.setString(9, conn.auth().name());
        ps.setString(10, conn.keyRef() instanceof Setting.Given<String>(String g) ? g : null);
        ps.setString(11, profile.keychainEntry() instanceof Setting.Given<String>(String g) ? g : null);
        ps.setString(12, conn.workdir() instanceof Setting.Given<String>(String g) ? g : null);
        ps.setString(13, conn.access().name());
        ps.setString(14, conn.tty().name());
        ps.setInt(15, profile.cert() ? 1 : 0);
        ps.setString(16, profile.keySecretId());
        ps.setString(17, profile.passwordSecretId());
        ps.setString(18, profile.passphraseSecretId());
        ps.setObject(19, timestamps.write(profile.updatedAt()), Types.TIMESTAMP);
    }

    private static void bindTargetInsert(PreparedStatement ps, ManagedTargetRecord targetRecord, UtcTimestamps timestamps) throws SQLException {
        Target t = targetRecord.target();
        DesktopColumns desktop = toDesktopColumns(t.desktop());
        ps.setString(1, t.id().value());
        ps.setString(2, t.displayName().value());
        ps.setString(3, targetRecord.origin().name());
        ps.setString(4, t.readProfile().value());
        ps.setString(5, t.writeProfile().value());
        ps.setString(6, t.credentialRevision().value());
        ps.setInt(7, t.isEnabled() ? 1 : 0);
        ps.setString(8, t.os().name());
        ps.setString(9, t.posixPython() instanceof Setting.Given<PosixPythonExecutable>(PosixPythonExecutable g) ? g.value() : null);
        ps.setString(10, t.allowedRoot() instanceof Setting.Given<PosixRemotePath>(PosixRemotePath g) ? g.value() : null);
        ps.setString(11, t.windows().workdir() instanceof Setting.Given<WindowsDirectory>(WindowsDirectory g) ? g.value() : null);
        ps.setString(12, t.windows().python() instanceof Setting.Given<WindowsPythonExecutable>(WindowsPythonExecutable g) ? g.value() : null);
        ps.setObject(13, t.queueCapacity() instanceof CapacityOverride.Explicit(Capacity ex) ? ex.value() : null, Types.INTEGER);
        ps.setObject(14, t.maxConcurrency() instanceof CapacityOverride.Explicit(Capacity ex) ? ex.value() : null, Types.INTEGER);
        ps.setString(15, desktop.backend());
        ps.setInt(16, desktop.enabled() ? 1 : 0);
        ps.setObject(17, desktop.port(), Types.INTEGER);
        ps.setObject(18, desktop.width(), Types.INTEGER);
        ps.setObject(19, desktop.height(), Types.INTEGER);
        ps.setString(20, desktop.credentialRef());
        ps.setObject(21, timestamps.write(targetRecord.updatedAt()), Types.TIMESTAMP);
    }

    @Override
    public void deleteTarget(TargetId id) {
        Objects.requireNonNull(id, "id");
        jdbc.sql("DELETE FROM managed_target WHERE id = :id")
            .param("id", id.value(), Types.VARCHAR)
            .update();
    }

    @Override
    public void deleteProfile(ProfileAlias alias) {
        Objects.requireNonNull(alias, "alias");
        jdbc.sql("DELETE FROM managed_profile WHERE alias = :alias")
            .param("alias", alias.value(), Types.VARCHAR)
            .update();
    }

    private record DesktopColumns(
        String backend,
        boolean enabled,
        Integer port,
        Integer width,
        Integer height,
        String credentialRef
    ) {
    }

    private static DesktopColumns toDesktopColumns(DesktopSettings settings) {
        DesktopBackend backend = DesktopBackend.of(settings);
        return switch (settings) {
            case DesktopSettings.NoDesktop ignored -> new DesktopColumns(backend.wire(), false, null, null, null, null);
            case DesktopSettings.AttachedRfb rfb -> new DesktopColumns(
                backend.wire(), rfb.enabled().isOn(), rfb.port(), rfb.geometry().width(), rfb.geometry().height(), null
            );
            case DesktopSettings.ManagedXvnc xvnc -> new DesktopColumns(
                backend.wire(), xvnc.enabled().isOn(), null, xvnc.geometry().width(), xvnc.geometry().height(), null
            );
            case DesktopSettings.Rdp rdp -> new DesktopColumns(
                backend.wire(), rdp.enabled().isOn(), null, rdp.geometry().width(), rdp.geometry().height(), rdp.credentialRef().text()
            );
        };
    }

    private static DesktopSettings readDesktopSettings(
        String backendRaw,
        boolean enabled,
        Integer port,
        Integer width,
        Integer height,
        String credentialRef
    ) {
        Toggle toggle = enabled ? Toggle.ON : Toggle.OFF;
        DesktopGeometry geometry = width != null && height != null
            ? new DesktopGeometry(width, height)
            : DesktopGeometry.standard();
        DesktopBackend backend;
        try {
            backend = DesktopBackend.fromWire(backendRaw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("Unsupported stored desktop backend: " + backendRaw, ex);
        }
        return switch (backend) {
            case NONE -> new DesktopSettings.NoDesktop();
            case RFB -> new DesktopSettings.AttachedRfb(toggle, port != null ? port : 5900, geometry);
            case XVNC -> new DesktopSettings.ManagedXvnc(toggle, geometry);
            case RDP -> new DesktopSettings.Rdp(toggle, SecretReference.parse(credentialRef), geometry);
        };
    }

    private static Integer readNullableInt(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Object raw = rs.getObject(column);
        return raw instanceof Number n ? n.intValue() : null;
    }

    private static String trimSecretId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
