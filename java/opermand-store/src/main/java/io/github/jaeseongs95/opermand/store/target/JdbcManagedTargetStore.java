package io.github.jaeseongs95.opermand.store.target;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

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
import io.github.jaeseongs95.opermand.store.UtcTimestamps;

/**
 * JDBC persistence adapter for {@link ManagedTargetStore} over {@code managed_target_state}, {@code managed_profile},
 * and {@code managed_target}. Declares no transactions (Principles 4.4).
 */
@Repository
public class JdbcManagedTargetStore implements ManagedTargetStore {

    private record StateRow(long version, Instant updatedAt) {
    }

    private final JdbcClient jdbc;
    private final UtcTimestamps timestamps;

    public JdbcManagedTargetStore(JdbcClient jdbc, UtcTimestamps timestamps) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.timestamps = Objects.requireNonNull(timestamps, "timestamps");
    }

    @Override
    public boolean isInitialized() {
        Integer count = jdbc.sql("SELECT COUNT(*) FROM managed_target_state WHERE id = 1")
            .query(Integer.class)
            .single();
        return count != null && count > 0;
    }

    @Override
    public ManagedTargetSnapshot loadAll() {
        StateRow state = jdbc.sql("SELECT version, updated_at FROM managed_target_state WHERE id = 1")
            .query((rs, rowNum) -> new StateRow(
                rs.getLong("version"),
                timestamps.read(rs.getObject("updated_at", LocalDateTime.class))
            ))
            .single();

        List<ManagedProfileRecord> profiles = jdbc.sql("""
            SELECT alias, owner_target_id, origin, host, port, username, trusted_host_key, via_alias,
                   auth_method, key_ref, keychain_entry, workdir, access_mode, tty_mode, cert_flag,
                   key_secret_id, password_secret_id, passphrase_secret_id, updated_at
            FROM managed_profile
            ORDER BY alias ASC
            """)
            .query((rs, rowNum) -> {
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
            ORDER BY id ASC
            """)
            .query((rs, rowNum) -> {
                TargetOs os = TargetOs.valueOf(rs.getString("os"));
                String posixPython = rs.getString("posix_python");
                String allowedRoot = rs.getString("allowed_root");
                String windowsWorkdir = rs.getString("windows_workdir");
                String windowsPython = rs.getString("windows_python");
                Integer qCap = (Integer) rs.getObject("queue_capacity");
                Integer maxConc = (Integer) rs.getObject("max_concurrency");

                WindowsRuntime windows = os == TargetOs.WINDOWS
                    ? new WindowsRuntime(
                        windowsWorkdir != null ? Setting.given(new WindowsDirectory(windowsWorkdir)) : Setting.unset(),
                        windowsPython != null ? Setting.given(new WindowsPythonExecutable(windowsPython)) : Setting.unset()
                    )
                    : WindowsRuntime.none();

                DesktopSettings desktop = readDesktopSettings(
                    rs.getString("desktop_backend"),
                    rs.getInt("desktop_enabled") == 1,
                    (Integer) rs.getObject("desktop_port"),
                    (Integer) rs.getObject("desktop_width"),
                    (Integer) rs.getObject("desktop_height"),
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
        Integer existing = jdbc.sql("SELECT COUNT(*) FROM managed_profile WHERE alias = :alias")
            .param("alias", profile.alias().value(), Types.VARCHAR)
            .query(Integer.class)
            .single();
        ConnectionProfile conn = profile.connection();
        String ownerTargetId = profile.ownerTargetId() != null ? profile.ownerTargetId().value() : null;
        String pinned = conn.pinnedHostKey() instanceof Setting.Given<String> g ? g.value() : null;
        String via = conn.via() instanceof Setting.Given<ProfileAlias> g ? g.value().value() : null;
        String keyRef = conn.keyRef() instanceof Setting.Given<String> g ? g.value() : null;
        String workdir = conn.workdir() instanceof Setting.Given<String> g ? g.value() : null;
        String keychain = profile.keychainEntry() instanceof Setting.Given<String> g ? g.value() : null;

        if (existing != null && existing > 0) {
            jdbc.sql("""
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
                """)
                .param("alias", profile.alias().value(), Types.VARCHAR)
                .param("ownerTargetId", ownerTargetId, Types.VARCHAR)
                .param("origin", profile.origin().name(), Types.VARCHAR)
                .param("host", conn.host(), Types.VARCHAR)
                .param("port", conn.port(), Types.INTEGER)
                .param("username", conn.user(), Types.VARCHAR)
                .param("trustedHostKey", pinned, Types.VARCHAR)
                .param("viaAlias", via, Types.VARCHAR)
                .param("authMethod", conn.auth().name(), Types.VARCHAR)
                .param("keyRef", keyRef, Types.VARCHAR)
                .param("keychainEntry", keychain, Types.VARCHAR)
                .param("workdir", workdir, Types.VARCHAR)
                .param("accessMode", conn.access().name(), Types.VARCHAR)
                .param("ttyMode", conn.tty().name(), Types.VARCHAR)
                .param("certFlag", profile.cert() ? 1 : 0, Types.SMALLINT)
                .param("keySecretId", profile.keySecretId(), Types.CHAR)
                .param("passwordSecretId", profile.passwordSecretId(), Types.CHAR)
                .param("passphraseSecretId", profile.passphraseSecretId(), Types.CHAR)
                .param("updatedAt", timestamps.write(profile.updatedAt()), Types.TIMESTAMP)
                .update();
        } else {
            jdbc.sql("""
                INSERT INTO managed_profile (
                    alias, owner_target_id, origin, host, port, username, trusted_host_key, via_alias,
                    auth_method, key_ref, keychain_entry, workdir, access_mode, tty_mode, cert_flag,
                    key_secret_id, password_secret_id, passphrase_secret_id, updated_at
                ) VALUES (
                    :alias, :ownerTargetId, :origin, :host, :port, :username, :trustedHostKey, :viaAlias,
                    :authMethod, :keyRef, :keychainEntry, :workdir, :accessMode, :ttyMode, :certFlag,
                    :keySecretId, :passwordSecretId, :passphraseSecretId, :updatedAt
                )
                """)
                .param("alias", profile.alias().value(), Types.VARCHAR)
                .param("ownerTargetId", ownerTargetId, Types.VARCHAR)
                .param("origin", profile.origin().name(), Types.VARCHAR)
                .param("host", conn.host(), Types.VARCHAR)
                .param("port", conn.port(), Types.INTEGER)
                .param("username", conn.user(), Types.VARCHAR)
                .param("trustedHostKey", pinned, Types.VARCHAR)
                .param("viaAlias", via, Types.VARCHAR)
                .param("authMethod", conn.auth().name(), Types.VARCHAR)
                .param("keyRef", keyRef, Types.VARCHAR)
                .param("keychainEntry", keychain, Types.VARCHAR)
                .param("workdir", workdir, Types.VARCHAR)
                .param("accessMode", conn.access().name(), Types.VARCHAR)
                .param("ttyMode", conn.tty().name(), Types.VARCHAR)
                .param("certFlag", profile.cert() ? 1 : 0, Types.SMALLINT)
                .param("keySecretId", profile.keySecretId(), Types.CHAR)
                .param("passwordSecretId", profile.passwordSecretId(), Types.CHAR)
                .param("passphraseSecretId", profile.passphraseSecretId(), Types.CHAR)
                .param("updatedAt", timestamps.write(profile.updatedAt()), Types.TIMESTAMP)
                .update();
        }
    }

    @Override
    public void upsertTarget(ManagedTargetRecord targetRecord) {
        Objects.requireNonNull(targetRecord, "targetRecord");
        Target t = targetRecord.target();
        Integer existing = jdbc.sql("SELECT COUNT(*) FROM managed_target WHERE id = :id")
            .param("id", t.id().value(), Types.VARCHAR)
            .query(Integer.class)
            .single();

        String posixPython = t.posixPython() instanceof Setting.Given<PosixPythonExecutable> g ? g.value().value() : null;
        String allowedRoot = t.allowedRoot() instanceof Setting.Given<PosixRemotePath> g ? g.value().value() : null;
        String windowsWorkdir = t.windows().workdir() instanceof Setting.Given<WindowsDirectory> g ? g.value().value() : null;
        String windowsPython = t.windows().python() instanceof Setting.Given<WindowsPythonExecutable> g ? g.value().value() : null;
        Integer queueCap = t.queueCapacity() instanceof CapacityOverride.Explicit ex ? ex.capacity().value() : null;
        Integer maxConc = t.maxConcurrency() instanceof CapacityOverride.Explicit ex ? ex.capacity().value() : null;

        DesktopColumns desktop = toDesktopColumns(t.desktop());

        if (existing != null && existing > 0) {
            jdbc.sql("""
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
                """)
                .param("id", t.id().value(), Types.VARCHAR)
                .param("displayName", t.displayName().value(), Types.VARCHAR)
                .param("origin", targetRecord.origin().name(), Types.VARCHAR)
                .param("readProfile", t.readProfile().value(), Types.VARCHAR)
                .param("writeProfile", t.writeProfile().value(), Types.VARCHAR)
                .param("credentialRevision", t.credentialRevision().value(), Types.VARCHAR)
                .param("enabledFlag", t.isEnabled() ? 1 : 0, Types.SMALLINT)
                .param("os", t.os().name(), Types.VARCHAR)
                .param("posixPython", posixPython, Types.VARCHAR)
                .param("allowedRoot", allowedRoot, Types.VARCHAR)
                .param("windowsWorkdir", windowsWorkdir, Types.VARCHAR)
                .param("windowsPython", windowsPython, Types.VARCHAR)
                .param("queueCapacity", queueCap, Types.INTEGER)
                .param("maxConcurrency", maxConc, Types.INTEGER)
                .param("desktopBackend", desktop.backend(), Types.VARCHAR)
                .param("desktopEnabled", desktop.enabled() ? 1 : 0, Types.SMALLINT)
                .param("desktopPort", desktop.port(), Types.INTEGER)
                .param("desktopWidth", desktop.width(), Types.INTEGER)
                .param("desktopHeight", desktop.height(), Types.INTEGER)
                .param("desktopCredRef", desktop.credentialRef(), Types.VARCHAR)
                .param("updatedAt", timestamps.write(targetRecord.updatedAt()), Types.TIMESTAMP)
                .update();
        } else {
            jdbc.sql("""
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
                """)
                .param("id", t.id().value(), Types.VARCHAR)
                .param("displayName", t.displayName().value(), Types.VARCHAR)
                .param("origin", targetRecord.origin().name(), Types.VARCHAR)
                .param("readProfile", t.readProfile().value(), Types.VARCHAR)
                .param("writeProfile", t.writeProfile().value(), Types.VARCHAR)
                .param("credentialRevision", t.credentialRevision().value(), Types.VARCHAR)
                .param("enabledFlag", t.isEnabled() ? 1 : 0, Types.SMALLINT)
                .param("os", t.os().name(), Types.VARCHAR)
                .param("posixPython", posixPython, Types.VARCHAR)
                .param("allowedRoot", allowedRoot, Types.VARCHAR)
                .param("windowsWorkdir", windowsWorkdir, Types.VARCHAR)
                .param("windowsPython", windowsPython, Types.VARCHAR)
                .param("queueCapacity", queueCap, Types.INTEGER)
                .param("maxConcurrency", maxConc, Types.INTEGER)
                .param("desktopBackend", desktop.backend(), Types.VARCHAR)
                .param("desktopEnabled", desktop.enabled() ? 1 : 0, Types.SMALLINT)
                .param("desktopPort", desktop.port(), Types.INTEGER)
                .param("desktopWidth", desktop.width(), Types.INTEGER)
                .param("desktopHeight", desktop.height(), Types.INTEGER)
                .param("desktopCredRef", desktop.credentialRef(), Types.VARCHAR)
                .param("updatedAt", timestamps.write(targetRecord.updatedAt()), Types.TIMESTAMP)
                .update();
        }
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
        return switch (settings) {
            case DesktopSettings.NoDesktop ignored -> new DesktopColumns("NONE", false, null, null, null, null);
            case DesktopSettings.AttachedRfb rfb -> new DesktopColumns(
                "RFB", rfb.enabled().isOn(), rfb.port(), rfb.geometry().width(), rfb.geometry().height(), null
            );
            case DesktopSettings.ManagedXvnc xvnc -> new DesktopColumns(
                "XVNC", xvnc.enabled().isOn(), null, xvnc.geometry().width(), xvnc.geometry().height(), null
            );
            case DesktopSettings.Rdp rdp -> new DesktopColumns(
                "RDP", rdp.enabled().isOn(), null, rdp.geometry().width(), rdp.geometry().height(), rdp.credentialRef().text()
            );
        };
    }

    private static DesktopSettings readDesktopSettings(
        String backend,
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
        return switch (backend) {
            case "NONE" -> new DesktopSettings.NoDesktop();
            case "RFB" -> new DesktopSettings.AttachedRfb(toggle, port != null ? port : 5900, geometry);
            case "XVNC" -> new DesktopSettings.ManagedXvnc(toggle, geometry);
            case "RDP" -> new DesktopSettings.Rdp(toggle, SecretReference.parse(credentialRef), geometry);
            default -> throw new IllegalStateException("Unsupported stored desktop backend: " + backend);
        };
    }

    private static String trimSecretId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
