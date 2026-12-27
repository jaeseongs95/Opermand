package io.github.jaeseongs95.opermand.app.target;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;

import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditActorKind;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.audit.AuditSubject;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SessionPoolControl;
import io.github.jaeseongs95.opermand.app.remote.SshConnectionTester;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTargets;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Coordinates persistent database storage, write-only encrypted secret files, audit logging,
 * SSH session eviction, and atomic hot-reload of {@link LiveTargetRegistry}.
 * All file writes and deletions happen strictly outside {@link TransactionTemplate} boundaries ({@code A-TX-NO-FILE-IO}).
 */
public class TargetManagementService implements TargetManagementPort, StartupStep {

    private static final Logger LOG = LoggerFactory.getLogger(TargetManagementService.class);

    private static final int DIRECT_ID_MAX_CHARS = 29;
    private static final int MAX_HOST_CHARS = 253;
    private static final int MAX_USER_CHARS = 256;
    private static final int MAX_KEY_REF_CHARS = 1024;
    private static final int MAX_WORKDIR_CHARS = 1024;
    private static final int MAX_KEYCHAIN_CHARS = 256;
    private static final int MAX_CAPACITY_OVERRIDE = 1000;
    private static final int MAX_PRIVATE_KEY_BYTES = 32 * 1024;
    private static final int MAX_SECRET_LINE_BYTES = 4 * 1024;
    private static final int MAX_JUMP_HOPS = 5;
    private static final Pattern SHA256_PIN = Pattern.compile("^SHA256:[A-Za-z0-9+/]{43}$");

    private final LiveTargetRegistry registry;
    private final ManagedTargetStore store;
    private final TargetSecretStore secretStore;
    private final ActiveTargetWorkCheck activeWorkCheck;
    private final SessionPoolControl sessionPoolControl;
    private final SshConnectionTester connectionTester;
    private final AuditLog auditLog;
    private final TransactionTemplate transactions;
    private final TransactionTemplate readTx;
    private final Digester digester;
    private final Clock clock;
    private final ManagedTargetSnapshot bootstrapSnapshot;
    private final ReentrantLock mutationLock = new ReentrantLock();
    private volatile boolean initialized;

    public TargetManagementService(
        LiveTargetRegistry registry,
        ManagedTargetStore store,
        TargetSecretStore secretStore,
        ActiveTargetWorkCheck activeWorkCheck,
        SessionPoolControl sessionPoolControl,
        SshConnectionTester connectionTester,
        AuditLog auditLog,
        PlatformTransactionManager transactionManager,
        Digester digester,
        Clock clock,
        ManagedTargetSnapshot bootstrapSnapshot
    ) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.store = Objects.requireNonNull(store, "store");
        this.secretStore = secretStore;
        this.activeWorkCheck = Objects.requireNonNull(activeWorkCheck, "activeWorkCheck");
        this.sessionPoolControl = Objects.requireNonNull(sessionPoolControl, "sessionPoolControl");
        this.connectionTester = Objects.requireNonNull(connectionTester, "connectionTester");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.digester = Objects.requireNonNull(digester, "digester");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.bootstrapSnapshot = Objects.requireNonNull(bootstrapSnapshot, "bootstrapSnapshot");
    }

    @Override
    public void run() {
        ensureInitialized();
    }

    /** Seeds DB on first startup (preserving bootstrap config) and loads current DB snapshot into {@link LiveTargetRegistry}. */
    public ManagedTargetSnapshot ensureInitialized() {
        mutationLock.lock();
        try {
            ManagedTargetSnapshot snapshot = transactions.execute(_ -> {
                if (!store.isInitialized()) {
                    Instant now = clock.instant();
                    ManagedTargetSnapshot seeded = new ManagedTargetSnapshot(
                        1L,
                        now,
                        bootstrapSnapshot.profiles(),
                        bootstrapSnapshot.targets()
                    );
                    store.initializeSeed(seeded);
                }
                return store.loadAll();
            });
            Objects.requireNonNull(snapshot, "Managed target catalog snapshot missing");
            registry.publish(snapshot);
            initialized = true;
            return snapshot;
        } finally {
            mutationLock.unlock();
        }
    }

    @Override
    public ManagedInventoryView list() {
        ManagedTargetSnapshot snapshot = initialized ? loadCurrentLocked() : ensureInitialized();
        return toInventoryView(snapshot);
    }

    @Override
    public ManagedTargetMutationResult attach(AttachTargetCommand command, String actor) {
        Objects.requireNonNull(command, "command");
        TargetId id = parseTargetId(command.targetId());
        ProfileMode mode = command.profileMode() != null ? command.profileMode() : ProfileMode.DIRECT;
        if (command.os() == null) {
            throw invalidConfig("Target operating system is required");
        }
        mutationLock.lock();
        try {
            ManagedTargetSnapshot current = loadForMutation();
            checkVersion(current, command.expectedVersion());
            if (findTarget(current, id) != null) {
                throw new TargetManagementException(
                    TargetManagementError.ALREADY_EXISTS,
                    "Target '" + id.value() + "' already exists"
                );
            }
            Map<ProfileAlias, ManagedProfileRecord> profileMap = indexProfiles(current.profiles());
            Instant now = clock.instant();
            List<ManagedProfileRecord> ownedToUpsert = new ArrayList<>();
            List<String> createdSecrets = new ArrayList<>();
            ProfileAlias readAlias;
            ProfileAlias writeAlias;
            ManagedTargetSnapshot committed;
            AtomicBoolean txCommitted = new AtomicBoolean(false);
            try {
                if (mode == ProfileMode.DIRECT) {
                    if (id.value().length() > DIRECT_ID_MAX_CHARS) {
                        throw invalidConfig("Target id length must be at most " + DIRECT_ID_MAX_CHARS + " characters in direct SSH mode");
                    }
                    readAlias = new ProfileAlias(id.value() + "_ro");
                    writeAlias = new ProfileAlias(id.value() + "_rw");
                    if (profileMap.containsKey(readAlias) || profileMap.containsKey(writeAlias)) {
                        throw new TargetManagementException(
                            TargetManagementError.PROFILE_IN_USE,
                            "Managed profile aliases for target '" + id.value() + "' already exist"
                        );
                    }
                    ValidatedProfileInput profileInput = validateDirectInput(
                        command.os(),
                        command.host(),
                        command.port(),
                        command.user(),
                        command.trustedHostKey(),
                        command.via(),
                        command.auth(),
                        command.keyRef(),
                        command.workdir(),
                        command.cert(),
                        command.keychainEntry(),
                        command.tty(),
                        profileMap
                    );
                    validateJumpChain(writeAlias, profileInput.via(), profileMap);

                    SecretIds roSecrets = writeSecretsForAttach(readAlias, command.privateKey(), command.password(), command.passphrase(), createdSecrets);
                    SecretIds rwSecrets = writeSecretsForAttach(writeAlias, command.privateKey(), command.password(), command.passphrase(), createdSecrets);

                    ManagedProfileRecord ro = buildManagedProfile(readAlias, id, TargetOrigin.MANAGED, profileInput, AccessMode.READ_ONLY, TtyMode.NO_TTY, roSecrets, now);
                    ManagedProfileRecord rw = buildManagedProfile(writeAlias, id, TargetOrigin.MANAGED, profileInput, AccessMode.READ_WRITE, profileInput.tty(), rwSecrets, now);
                    ownedToUpsert.add(ro);
                    ownedToUpsert.add(rw);
                    profileMap.put(ro.alias(), ro);
                    profileMap.put(rw.alias(), rw);
                } else {
                    ProfilePair pair = resolveExistingProfilePair(command.readProfile(), command.writeProfile(), profileMap);
                    readAlias = pair.read();
                    writeAlias = pair.write();
                }

                Target target = buildValidatedTarget(
                    id,
                    command.displayName(),
                    readAlias,
                    writeAlias,
                    new ProfileAlias("v" + Math.max(1L, current.version() + 1L)),
                    command.enabled(),
                    command.os(),
                    command.allowedRoot(),
                    command.posixPython(),
                    command.windowsWorkdir(),
                    command.windowsPython(),
                    command.queueCapacity(),
                    command.maxConcurrency(),
                    command.desktop() != null ? command.desktop() : new DesktopSettings.NoDesktop()
                );
                validateResolvedTarget(target, profileMap);

                ManagedTargetRecord targetRecord = new ManagedTargetRecord(target, TargetOrigin.MANAGED, now);
                committed = persistMutation(
                    command.expectedVersion(),
                    now,
                    txCommitted,
                    () -> {
                        if (findTarget(store.loadAll(), id) != null) {
                            throw new TargetManagementException(
                                TargetManagementError.ALREADY_EXISTS,
                                "Target '" + id.value() + "' already exists"
                            );
                        }
                        for (ManagedProfileRecord p : ownedToUpsert) {
                            store.upsertProfile(p);
                        }
                        store.upsertTarget(targetRecord);
                        auditLog.append(new AuditEvent(
                            AuditAction.TARGET_ATTACHED,
                            new AuditSubject.TargetSubject(id),
                            AuditActorKind.OWNER,
                            sanitizeCorrelationKey(actor),
                            "Attached target " + id.value() + " (" + mode.name() + ", enabled=" + command.enabled() + ")"
                        ));
                    }
                );
            } catch (RuntimeException | Error ex) {
                if (!txCommitted.get()) {
                    deleteSecretsBestEffort(createdSecrets, ex);
                }
                throw ex;
            }
            registry.publish(committed);
            return new ManagedTargetMutationResult(committed.version(), presentTargetView(committed, findTargetRequired(committed, id)));
        } finally {
            mutationLock.unlock();
        }
    }

    @Override
    public ManagedTargetMutationResult update(TargetId id, UpdateTargetCommand command, String actor) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(command, "command");
        if (command.os() == null) {
            throw invalidConfig("Target operating system is required");
        }
        mutationLock.lock();
        try {
            ManagedTargetSnapshot current = loadForMutation();
            checkVersion(current, command.expectedVersion());
            ManagedTargetRecord existingRecord = findTarget(current, id);
            if (existingRecord == null) {
                throw new TargetManagementException(TargetManagementError.NOT_FOUND, "Target '" + id.value() + "' not found");
            }
            Target existingTarget = existingRecord.target();
            Map<ProfileAlias, ManagedProfileRecord> profileMap = indexProfiles(current.profiles());
            ProfileMode mode = command.profileMode() != null ? command.profileMode() : inferProfileMode(existingTarget, profileMap);
            Instant now = clock.instant();

            List<ManagedProfileRecord> profilesToUpsert = new ArrayList<>();
            List<ManagedProfileRecord> ownedToDeleteAfterCommit = new ArrayList<>();
            List<String> createdSecrets = new ArrayList<>();
            List<String> obsoleteSecrets = new ArrayList<>();
            Set<ProfileAlias> aliasesToEvict = new LinkedHashSet<>();

            ManagedTargetSnapshot committed;
            AtomicBoolean txCommitted = new AtomicBoolean(false);
            try {
                ProfileAlias nextReadAlias;
                ProfileAlias nextWriteAlias;
                boolean connectionOrSecretChanged;

                if (mode == ProfileMode.DIRECT) {
                    if (id.value().length() > DIRECT_ID_MAX_CHARS) {
                        throw invalidConfig("Target id length must be at most " + DIRECT_ID_MAX_CHARS + " characters in direct SSH mode");
                    }
                    nextReadAlias = new ProfileAlias(id.value() + "_ro");
                    nextWriteAlias = new ProfileAlias(id.value() + "_rw");
                    ManagedProfileRecord existingRo = profileMap.get(nextReadAlias);
                    ManagedProfileRecord existingRw = profileMap.get(nextWriteAlias);
                    ensureAliasAvailableForTarget(id, nextReadAlias, existingRo);
                    ensureAliasAvailableForTarget(id, nextWriteAlias, existingRw);

                    ValidatedProfileInput input = validateDirectInput(
                        command.os(),
                        command.host(),
                        command.port(),
                        command.user(),
                        command.trustedHostKey(),
                        command.via(),
                        command.auth(),
                        command.keyRef(),
                        command.workdir(),
                        command.cert(),
                        command.keychainEntry(),
                        command.tty(),
                        profileMap
                    );
                    if (Setting.given(nextReadAlias).equals(input.via()) || Setting.given(nextWriteAlias).equals(input.via())) {
                        throw invalidConfig("Jump host profile cannot reference this target itself");
                    }
                    SecretIds roSecrets = updateSecretsForProfile(
                        nextReadAlias, existingRo, command, createdSecrets, obsoleteSecrets
                    );
                    SecretIds rwSecrets = updateSecretsForProfile(
                        nextWriteAlias, existingRw, command, createdSecrets, obsoleteSecrets
                    );

                    ManagedProfileRecord nextRo = buildManagedProfile(
                        nextReadAlias,
                        id,
                        existingRo != null ? existingRo.origin() : TargetOrigin.MANAGED,
                        input,
                        AccessMode.READ_ONLY,
                        TtyMode.NO_TTY,
                        roSecrets,
                        now
                    );
                    ManagedProfileRecord nextRw = buildManagedProfile(
                        nextWriteAlias,
                        id,
                        existingRw != null ? existingRw.origin() : TargetOrigin.MANAGED,
                        input,
                        AccessMode.READ_WRITE,
                        input.tty(),
                        rwSecrets,
                        now
                    );
                    profilesToUpsert.add(nextRo);
                    profilesToUpsert.add(nextRw);
                    profileMap.put(nextRo.alias(), nextRo);
                    profileMap.put(nextRw.alias(), nextRw);

                    connectionOrSecretChanged = hasSecretUpdates(command)
                        || existingRo == null
                        || existingRw == null
                        || !existingRo.connection().equals(nextRo.connection())
                        || !existingRw.connection().equals(nextRw.connection())
                        || existingRo.cert() != nextRo.cert()
                        || !existingRo.keychainEntry().equals(nextRo.keychainEntry())
                        || existingRw.cert() != nextRw.cert()
                        || !existingRw.keychainEntry().equals(nextRw.keychainEntry())
                        || !nextReadAlias.equals(existingTarget.readProfile())
                        || !nextWriteAlias.equals(existingTarget.writeProfile());
                } else {
                    ProfilePair pair = resolveExistingProfilePair(command.readProfile(), command.writeProfile(), profileMap);
                    nextReadAlias = pair.read();
                    nextWriteAlias = pair.write();
                    connectionOrSecretChanged = !nextReadAlias.equals(existingTarget.readProfile())
                        || !nextWriteAlias.equals(existingTarget.writeProfile());
                    // Clean up previously owned direct profiles if switching away from direct mode
                    for (ManagedProfileRecord p : current.profiles()) {
                        if (id.equals(p.ownerTargetId()) && !p.alias().equals(nextReadAlias) && !p.alias().equals(nextWriteAlias)) {
                            ensureProfileUnusedElsewhere(current, id, p.alias());
                            ownedToDeleteAfterCommit.add(p);
                            collectSecretIds(p, obsoleteSecrets);
                            profileMap.remove(p.alias());
                        }
                    }
                }
                collectReverseJumpDependents(
                    current.profiles(),
                    List.of(
                        existingTarget.readProfile(),
                        existingTarget.writeProfile(),
                        nextReadAlias,
                        nextWriteAlias
                    ),
                    aliasesToEvict
                );

                // Re-validate jump chains & resolved targets across ALL targets referencing any modified profiles
                ProfileAlias nextCredRev = connectionOrSecretChanged
                    ? nextCredentialRevision(existingTarget.credentialRevision(), current.version() + 1L)
                    : existingTarget.credentialRevision();
                DesktopSettings preservedDesktop = adjustDesktopForOs(existingTarget.desktop(), command.os());
                Target updatedTarget = buildValidatedTarget(
                    id,
                    command.displayName(),
                    nextReadAlias,
                    nextWriteAlias,
                    nextCredRev,
                    command.enabled(),
                    command.os(),
                    command.allowedRoot(),
                    command.posixPython(),
                    command.windowsWorkdir(),
                    command.windowsPython(),
                    command.queueCapacity(),
                    command.maxConcurrency(),
                    preservedDesktop
                );
                validateAllTargetsAfterUpdate(current, updatedTarget, profileMap);

                ManagedTargetRecord updatedRecord = new ManagedTargetRecord(updatedTarget, existingRecord.origin(), now);
                committed = persistMutation(
                    command.expectedVersion(),
                    now,
                    txCommitted,
                    () -> {
                        for (ManagedProfileRecord p : profilesToUpsert) {
                            store.upsertProfile(p);
                        }
                        store.upsertTarget(updatedRecord);
                        for (ManagedProfileRecord orphan : ownedToDeleteAfterCommit) {
                            store.deleteProfile(orphan.alias());
                        }
                        auditLog.append(new AuditEvent(
                            AuditAction.TARGET_UPDATED,
                            new AuditSubject.TargetSubject(id),
                            AuditActorKind.OWNER,
                            sanitizeCorrelationKey(actor),
                            "Updated target " + id.value() + " (enabled=" + command.enabled() + ", mode=" + mode.name() + ")"
                        ));
                    }
                );
            } catch (RuntimeException | Error ex) {
                if (!txCommitted.get()) {
                    deleteSecretsBestEffort(createdSecrets, ex);
                }
                throw ex;
            }
            registry.publish(committed);
            evictAll(aliasesToEvict);
            deleteSecretsBestEffort(obsoleteSecrets);
            return new ManagedTargetMutationResult(committed.version(), presentTargetView(committed, findTargetRequired(committed, id)));
        } finally {
            mutationLock.unlock();
        }
    }

    @Override
    public ManagedTargetDeleteResult detach(TargetId id, long expectedVersion, String actor) {
        Objects.requireNonNull(id, "id");
        mutationLock.lock();
        try {
            ManagedTargetSnapshot current = loadForMutation();
            checkVersion(current, expectedVersion);
            ManagedTargetRecord existingRecord = findTarget(current, id);
            if (existingRecord == null) {
                throw new TargetManagementException(TargetManagementError.NOT_FOUND, "Target '" + id.value() + "' not found");
            }
            List<ManagedProfileRecord> ownedProfiles = current.profiles().stream()
                .filter(p -> id.equals(p.ownerTargetId()))
                .toList();
            for (ManagedProfileRecord owned : ownedProfiles) {
                ensureProfileUnusedElsewhere(current, id, owned.alias());
            }
            List<String> secretsToDelete = new ArrayList<>();
            for (ManagedProfileRecord owned : ownedProfiles) {
                collectSecretIds(owned, secretsToDelete);
            }
            Set<ProfileAlias> aliasesToEvict = new LinkedHashSet<>();
            aliasesToEvict.add(existingRecord.target().readProfile());
            aliasesToEvict.add(existingRecord.target().writeProfile());
            for (ManagedProfileRecord owned : ownedProfiles) {
                aliasesToEvict.add(owned.alias());
            }

            Instant now = clock.instant();
            ManagedTargetSnapshot committed = persistMutation(
                expectedVersion,
                now,
                () -> {
                    ActiveTargetWorkCheck.TargetBusyStatus busyStatus = activeWorkCheck.check(id);
                    if (busyStatus.busy()) {
                        throw new TargetManagementException(
                            TargetManagementError.BUSY,
                            "Target '" + id.value() + "' has active work (" + busyStatus.activeOperations()
                                + " operations, " + busyStatus.openDesktopLeases() + " desktop leases)",
                            busyStatus.activeOperations(),
                            busyStatus.openDesktopLeases()
                        );
                    }
                    store.deleteTarget(id);
                    for (ManagedProfileRecord owned : ownedProfiles) {
                        store.deleteProfile(owned.alias());
                    }
                    auditLog.append(new AuditEvent(
                        AuditAction.TARGET_DETACHED,
                        new AuditSubject.TargetSubject(id),
                        AuditActorKind.OWNER,
                        sanitizeCorrelationKey(actor),
                        "Detached target " + id.value()
                    ));
                }
            );
            registry.publish(committed);
            evictAll(aliasesToEvict);
            deleteSecretsBestEffort(secretsToDelete);
            return new ManagedTargetDeleteResult(committed.version(), id.value());
        } finally {
            mutationLock.unlock();
        }
    }

    @Override
    public TargetConnectionTestView testConnection(TargetId id, String actor) {
        Objects.requireNonNull(id, "id");
        String sanitizedActor = sanitizeCorrelationKey(actor);
        ManagedTargetSnapshot snapshot = initialized ? loadCurrentLocked() : ensureInitialized();
        ManagedTargetRecord existing = findTarget(snapshot, id);
        if (existing == null) {
            throw new TargetManagementException(TargetManagementError.NOT_FOUND, "Target '" + id.value() + "' not found");
        }
        Target target = existing.target();
        SshConnectionTester.ConnectionTestResult writeResult = connectionTester.test(target.writeProfile());
        if (writeResult instanceof SshConnectionTester.ConnectionTestResult.Unreachable(String causeCode, String summary)) {
            LOG.debug("Connection test for target {} by {} failed on write profile ({})", id.value(), sanitizedActor, causeCode);
            return new TargetConnectionTestView(id.value(), false, causeCode, summary, 0L);
        }
        long writeLatency = ((SshConnectionTester.ConnectionTestResult.Reachable) writeResult).latencyMs();
        SshConnectionTester.ConnectionTestResult readResult = connectionTester.test(target.readProfile());
        if (readResult instanceof SshConnectionTester.ConnectionTestResult.Unreachable(String causeCode, String summary)) {
            LOG.debug("Connection test for target {} by {} failed on read profile ({})", id.value(), sanitizedActor, causeCode);
            return new TargetConnectionTestView(id.value(), false, causeCode, summary, 0L);
        }
        long readLatency = ((SshConnectionTester.ConnectionTestResult.Reachable) readResult).latencyMs();
        long latencyMs = Math.max(writeLatency, readLatency);
        LOG.debug("Connection test for target {} by {} succeeded ({} ms)", id.value(), sanitizedActor, latencyMs);
        return new TargetConnectionTestView(
            id.value(),
            true,
            "REACHABLE",
            "SSH authentication succeeded",
            latencyMs
        );
    }

    private ManagedTargetSnapshot loadCurrentLocked() {
        mutationLock.lock();
        try {
            return Objects.requireNonNull(readTx.execute(_ -> store.loadAll()), "Managed target catalog snapshot missing");
        } finally {
            mutationLock.unlock();
        }
    }

    private ManagedTargetSnapshot loadForMutation() {
        if (!initialized) {
            return ensureInitialized();
        }
        return store.loadAll();
    }

    private ManagedTargetSnapshot persistMutation(long expectedVersion, Instant now, Runnable insideTx) {
        return persistMutation(expectedVersion, now, new AtomicBoolean(false), insideTx);
    }

    private ManagedTargetSnapshot persistMutation(long expectedVersion, Instant now, AtomicBoolean committed, Runnable insideTx) {
        ManagedTargetSnapshot result = transactions.execute(_ -> {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        committed.set(true);
                    }
                });
            }
            if (!store.advanceVersion(expectedVersion, now)) {
                throw new TargetManagementException(
                    TargetManagementError.REVISION_CONFLICT,
                    "Target catalog was modified concurrently; refresh and retry"
                );
            }
            insideTx.run();
            return store.loadAll();
        });
        committed.set(true);
        return Objects.requireNonNull(result, "Managed target catalog mutation returned null snapshot");
    }

    private static void checkVersion(ManagedTargetSnapshot current, long expectedVersion) {
        if (expectedVersion < 1L || current.version() != expectedVersion) {
            throw new TargetManagementException(
                TargetManagementError.REVISION_CONFLICT,
                "Expected target catalog version " + expectedVersion + " but current is " + current.version()
            );
        }
    }

    private record ValidatedProfileInput(
        String host,
        int port,
        String user,
        Setting<String> pinnedHostKey,
        Setting<ProfileAlias> via,
        AuthMethod auth,
        Setting<String> keyRef,
        Setting<String> workdir,
        boolean cert,
        Setting<String> keychainEntry,
        TtyMode tty
    ) {
    }

    private ValidatedProfileInput validateDirectInput(
        TargetOs os,
        String rawHost,
        int port,
        String rawUser,
        String rawPinnedHostKey,
        String rawVia,
        AuthMethod rawAuth,
        String rawKeyRef,
        String rawWorkdir,
        boolean cert,
        String rawKeychainEntry,
        boolean ttyRequested,
        Map<ProfileAlias, ManagedProfileRecord> profileMap
    ) {
        String host = requireBoundedText(rawHost, MAX_HOST_CHARS, "host");
        if (port < 1 || port > 65535) {
            throw invalidConfig("port must be between 1 and 65535");
        }
        String user = requireBoundedText(rawUser, MAX_USER_CHARS, "user");
        String pinned = requireBoundedText(rawPinnedHostKey, 256, "trustedHostKey");
        validateHostKeyPin(pinned);

        Setting<ProfileAlias> via = Setting.unset();
        String cleanedVia = nonBlankCleanOrNull(rawVia, "via");
        if (cleanedVia != null) {
            ProfileAlias viaAlias = parseProfileAlias(cleanedVia, "via");
            if (!profileMap.containsKey(viaAlias)) {
                throw invalidConfig("Jump host profile '" + viaAlias.value() + "' does not exist");
            }
            via = Setting.given(viaAlias);
        }
        AuthMethod auth = rawAuth != null ? rawAuth : AuthMethod.KEY;
        Setting<String> keyRef = optionalBoundedText(rawKeyRef, MAX_KEY_REF_CHARS, "keyRef");
        Setting<String> workdir = optionalBoundedText(rawWorkdir, MAX_WORKDIR_CHARS, "workdir");
        if (os == TargetOs.WINDOWS && workdir.isGiven()) {
            throw invalidConfig("Windows targets cannot set a POSIX profile workdir");
        }
        if (os == TargetOs.WINDOWS && ttyRequested) {
            throw invalidConfig("Windows targets require tty=false");
        }
        Setting<String> keychainEntry = optionalBoundedText(rawKeychainEntry, MAX_KEYCHAIN_CHARS, "keychainEntry");
        TtyMode tty = ttyRequested ? TtyMode.TTY : TtyMode.NO_TTY;
        return new ValidatedProfileInput(
            host,
            port,
            user,
            Setting.given(pinned),
            via,
            auth,
            keyRef,
            workdir,
            cert,
            keychainEntry,
            tty
        );
    }

    private record SecretIds(String keySecretId, String passwordSecretId, String passphraseSecretId) {
    }

    private record ProfilePair(ProfileAlias read, ProfileAlias write) {
    }

    private static ProfilePair resolveExistingProfilePair(
        String rawRead,
        String rawWrite,
        Map<ProfileAlias, ManagedProfileRecord> profileMap
    ) {
        ProfileAlias read = parseProfileAlias(rawRead, "readProfile");
        ProfileAlias write = parseProfileAlias(rawWrite, "writeProfile");
        if (read.equals(write)) {
            throw invalidConfig("readProfile and writeProfile must be distinct profiles");
        }
        if (!profileMap.containsKey(read) || !profileMap.containsKey(write)) {
            throw invalidConfig("Referenced readProfile and writeProfile must exist");
        }
        return new ProfilePair(read, write);
    }

    private SecretIds writeSecretsForAttach(
        ProfileAlias alias,
        SecretValue privateKey,
        SecretValue password,
        SecretValue passphrase,
        List<String> createdSecrets
    ) {
        String keyId = writeOptionalSecret(alias, TargetSecretKind.PRIVATE_KEY, privateKey, MAX_PRIVATE_KEY_BYTES, "privateKey", createdSecrets);
        String pwId = writeOptionalSecret(alias, TargetSecretKind.PASSWORD, password, MAX_SECRET_LINE_BYTES, "password", createdSecrets);
        String phraseId = writeOptionalSecret(alias, TargetSecretKind.PASSPHRASE, passphrase, MAX_SECRET_LINE_BYTES, "passphrase", createdSecrets);
        return new SecretIds(keyId, pwId, phraseId);
    }

    private SecretIds updateSecretsForProfile(
        ProfileAlias alias,
        ManagedProfileRecord existing,
        UpdateTargetCommand cmd,
        List<String> createdSecrets,
        List<String> obsoleteSecrets
    ) {
        String oldKey = existing != null ? existing.keySecretId() : null;
        String oldPw = existing != null ? existing.passwordSecretId() : null;
        String oldPhrase = existing != null ? existing.passphraseSecretId() : null;

        String newKey = applySecretUpdate(
            alias, TargetSecretKind.PRIVATE_KEY, oldKey, cmd.privateKeyAction(), cmd.privateKey(),
            MAX_PRIVATE_KEY_BYTES, "privateKey", createdSecrets, obsoleteSecrets
        );
        String newPw = applySecretUpdate(
            alias, TargetSecretKind.PASSWORD, oldPw, cmd.passwordAction(), cmd.password(),
            MAX_SECRET_LINE_BYTES, "password", createdSecrets, obsoleteSecrets
        );
        String newPhrase = applySecretUpdate(
            alias, TargetSecretKind.PASSPHRASE, oldPhrase, cmd.passphraseAction(), cmd.passphrase(),
            MAX_SECRET_LINE_BYTES, "passphrase", createdSecrets, obsoleteSecrets
        );
        return new SecretIds(newKey, newPw, newPhrase);
    }

    private String applySecretUpdate(
        ProfileAlias alias,
        TargetSecretKind kind,
        String oldId,
        SecretUpdateAction action,
        SecretValue incoming,
        int maxBytes,
        String fieldName,
        List<String> createdSecrets,
        List<String> obsoleteSecrets
    ) {
        SecretUpdateAction effective = action != null ? action : SecretUpdateAction.KEEP;
        return switch (effective) {
            case KEEP -> oldId;
            case CLEAR -> {
                if (oldId != null) {
                    obsoleteSecrets.add(oldId);
                }
                yield null;
            }
            case REPLACE -> {
                if (incoming == null || incoming.length() == 0) {
                    throw invalidConfig(fieldName + " value is required when replacing stored secret");
                }
                String stored = writeOptionalSecret(alias, kind, incoming, maxBytes, fieldName, createdSecrets);
                if (oldId != null) {
                    obsoleteSecrets.add(oldId);
                }
                yield stored;
            }
        };
    }

    private String writeOptionalSecret(
        ProfileAlias alias,
        TargetSecretKind kind,
        SecretValue secret,
        int maxBytes,
        String fieldName,
        List<String> createdSecrets
    ) {
        if (secret == null || secret.length() == 0) {
            return null;
        }
        char[] chars = secret.reveal();
        long utf8Len;
        try {
            utf8Len = boundedUtf8ByteLength(chars, maxBytes);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
        if (utf8Len > maxBytes) {
            throw invalidConfig(fieldName + " exceeds maximum allowed length (" + maxBytes + " bytes)");
        }
        if (secretStore == null) {
            throw new TargetManagementException(
                TargetManagementError.SECRET_ERROR,
                "Encrypted target secret store is unavailable"
            );
        }
        String id = secretStore.store(alias, kind, secret);
        createdSecrets.add(id);
        return id;
    }

    private static long boundedUtf8ByteLength(char[] chars, int maxBytes) {
        long total = 0L;
        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];
            if (c < 0x80) {
                total += 1L;
            } else if (c < 0x800) {
                total += 2L;
            } else if (Character.isHighSurrogate(c) && i + 1 < chars.length && Character.isLowSurrogate(chars[i + 1])) {
                total += 4L;
                i++;
            } else if (Character.isSurrogate(c)) {
                // StandardCharsets.UTF_8 replaces an unpaired surrogate with a single-byte '?'.
                total += 1L;
            } else {
                total += 3L;
            }
            if (total > maxBytes) {
                return total;
            }
        }
        return total;
    }

    private void deleteSecretsBestEffort(List<String> secretIds) {
        if (secretStore == null || secretIds.isEmpty()) {
            return;
        }
        for (String secretId : secretIds) {
            if (secretId != null && !secretId.isEmpty()) {
                try {
                    secretStore.deleteIfExists(secretId);
                } catch (RuntimeException ex) {
                    LOG.warn("Best-effort secret cleanup failed after commit; continuing", ex);
                }
            }
        }
    }

    private void deleteSecretsBestEffort(List<String> secretIds, Throwable primary) {
        Objects.requireNonNull(primary, "primary");
        if (secretStore == null || secretIds.isEmpty()) {
            return;
        }
        for (String secretId : secretIds) {
            if (secretId != null && !secretId.isEmpty()) {
                try {
                    secretStore.deleteIfExists(secretId);
                } catch (RuntimeException | Error ex) {
                    primary.addSuppressed(ex);
                    LOG.warn("Best-effort secret cleanup failed; continuing without masking prior outcome", ex);
                }
            }
        }
    }

    private void evictAll(Set<ProfileAlias> aliases) {
        for (ProfileAlias alias : aliases) {
            try {
                sessionPoolControl.evict(alias);
            } catch (RuntimeException ex) {
                LOG.warn("Best-effort SSH session eviction failed for profile {}; continuing", alias.value(), ex);
            }
        }
    }

    private ManagedProfileRecord buildManagedProfile(
        ProfileAlias alias,
        TargetId ownerTargetId,
        TargetOrigin origin,
        ValidatedProfileInput input,
        AccessMode access,
        TtyMode tty,
        SecretIds secrets,
        Instant now
    ) {
        ConnectionProfile connection = new ConnectionProfile(
            input.host(),
            input.port(),
            input.user(),
            input.pinnedHostKey(),
            input.via(),
            input.auth(),
            input.keyRef(),
            input.workdir(),
            access,
            tty
        );
        return new ManagedProfileRecord(
            alias,
            ownerTargetId,
            origin,
            connection,
            input.cert(),
            input.keychainEntry(),
            secrets.keySecretId(),
            secrets.passwordSecretId(),
            secrets.passphraseSecretId(),
            now
        );
    }

    private Target buildValidatedTarget(
        TargetId id,
        String rawDisplayName,
        ProfileAlias readProfile,
        ProfileAlias writeProfile,
        ProfileAlias credentialRevision,
        boolean enabled,
        TargetOs os,
        String rawAllowedRoot,
        String rawPosixPython,
        String rawWindowsWorkdir,
        String rawWindowsPython,
        Integer queueCapacity,
        Integer maxConcurrency,
        DesktopSettings desktop
    ) {
        try {
            if (rawDisplayName != null && Utf8Text.hasInvalidOrHiddenCharacters(rawDisplayName)) {
                throw new IllegalArgumentException("displayName has invalid characters");
            }
            TargetDisplayName displayName = rawDisplayName != null && !rawDisplayName.isBlank()
                ? TargetDisplayName.of(rawDisplayName)
                : TargetDisplayName.of(id.value());

            String cleanedAllowedRoot = nonBlankCleanOrNull(rawAllowedRoot, "allowedRoot");
            Setting<PosixRemotePath> allowedRoot = cleanedAllowedRoot != null
                ? Setting.given(new PosixRemotePath(cleanedAllowedRoot))
                : Setting.unset();
            String cleanedPosixPython = nonBlankCleanOrNull(rawPosixPython, "posixPython");
            Setting<PosixPythonExecutable> posixPython = cleanedPosixPython != null
                ? Setting.given(new PosixPythonExecutable(cleanedPosixPython))
                : Setting.unset();
            String cleanedWindowsWorkdir = nonBlankCleanOrNull(rawWindowsWorkdir, "windowsWorkdir");
            Setting<WindowsDirectory> windowsWorkdir = cleanedWindowsWorkdir != null
                ? Setting.given(new WindowsDirectory(cleanedWindowsWorkdir))
                : Setting.unset();
            String cleanedWindowsPython = nonBlankCleanOrNull(rawWindowsPython, "windowsPython");
            Setting<WindowsPythonExecutable> windowsPython = cleanedWindowsPython != null
                ? Setting.given(new WindowsPythonExecutable(cleanedWindowsPython))
                : Setting.unset();

            WindowsRuntime windows = os == TargetOs.WINDOWS
                ? new WindowsRuntime(windowsWorkdir, windowsPython)
                : WindowsRuntime.none();
            if (os != TargetOs.WINDOWS && (windowsWorkdir.isGiven() || windowsPython.isGiven())) {
                throw new IllegalArgumentException("Windows runtime settings require a Windows target");
            }
            CapacityOverride queueOverride = parseCapacityOverride(queueCapacity, "queueCapacity");
            CapacityOverride concOverride = parseCapacityOverride(maxConcurrency, "maxConcurrency");

            return new Target(
                id,
                displayName,
                readProfile,
                writeProfile,
                credentialRevision,
                enabled ? Toggle.ON : Toggle.OFF,
                os,
                windows,
                posixPython,
                queueOverride,
                concOverride,
                desktop,
                allowedRoot
            );
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private ResolvedTarget validateResolvedTarget(Target target, Map<ProfileAlias, ManagedProfileRecord> profileMap) {
        ManagedProfileRecord reader = Objects.requireNonNull(profileMap.get(target.readProfile()), "Referenced read profile is missing");
        ManagedProfileRecord writer = Objects.requireNonNull(profileMap.get(target.writeProfile()), "Referenced write profile is missing");
        List<ConnectionProfile> readJumps = validateJumpChain(target.readProfile(), reader.connection().via(), profileMap);
        List<ConnectionProfile> writeJumps = validateJumpChain(target.writeProfile(), writer.connection().via(), profileMap);
        try {
            return ResolvedTarget.of(target, reader.connection(), writer.connection(), writeJumps, readJumps, digester);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private void validateAllTargetsAfterUpdate(
        ManagedTargetSnapshot current,
        Target updatedTarget,
        Map<ProfileAlias, ManagedProfileRecord> profileMap
    ) {
        List<ResolvedTarget> allResolved = new ArrayList<>(current.targets().size());
        for (ManagedTargetRecord rec : current.targets()) {
            Target candidate = rec.target().id().equals(updatedTarget.id()) ? updatedTarget : rec.target();
            allResolved.add(validateResolvedTarget(candidate, profileMap));
        }
        try {
            new ResolvedTargets(allResolved);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private List<ConnectionProfile> validateJumpChain(
        ProfileAlias startAlias,
        Setting<ProfileAlias> firstVia,
        Map<ProfileAlias, ManagedProfileRecord> profileMap
    ) {
        List<ConnectionProfile> jumps = new ArrayList<>();
        Set<ProfileAlias> visited = new HashSet<>();
        visited.add(startAlias);
        Setting<ProfileAlias> next = firstVia;
        while (next instanceof Setting.Given<ProfileAlias>(ProfileAlias alias)) {
            if (!visited.add(alias)) {
                throw invalidConfig("Cyclic SSH jump chain detected at profile '" + alias.value() + "'");
            }
            if (jumps.size() >= MAX_JUMP_HOPS) {
                throw invalidConfig("SSH jump chain exceeds maximum depth of " + MAX_JUMP_HOPS + " hops");
            }
            ManagedProfileRecord jump = profileMap.get(alias);
            if (jump == null) {
                throw invalidConfig("Unknown jump SSH profile '" + alias.value() + "'");
            }
            jumps.add(jump.connection());
            next = jump.connection().via();
        }
        return List.copyOf(jumps);
    }

    private static void ensureAliasAvailableForTarget(TargetId id, ProfileAlias alias, ManagedProfileRecord existing) {
        if (existing != null && !id.equals(existing.ownerTargetId())) {
            throw new TargetManagementException(
                TargetManagementError.PROFILE_IN_USE,
                "Profile '" + alias.value() + "' belongs to configuration or another target"
            );
        }
    }

    private static void ensureProfileUnusedElsewhere(ManagedTargetSnapshot current, TargetId detachingId, ProfileAlias alias) {
        for (ManagedTargetRecord rec : current.targets()) {
            Target t = rec.target();
            if (!t.id().equals(detachingId) && (t.readProfile().equals(alias) || t.writeProfile().equals(alias))) {
                throw new TargetManagementException(
                    TargetManagementError.PROFILE_IN_USE,
                    "Profile '" + alias.value() + "' is still referenced by target '" + t.id().value() + "'"
                );
            }
        }
        for (ManagedProfileRecord p : current.profiles()) {
            if (!detachingId.equals(p.ownerTargetId())
                && p.connection().via() instanceof Setting.Given<ProfileAlias>(ProfileAlias viaAlias)
                && viaAlias.equals(alias)) {
                throw new TargetManagementException(
                    TargetManagementError.PROFILE_IN_USE,
                    "Profile '" + alias.value() + "' is still used as a jump host by profile '" + p.alias().value() + "'"
                );
            }
        }
    }

    private static void collectReverseJumpDependents(
        List<ManagedProfileRecord> allProfiles,
        List<ProfileAlias> changedAliases,
        Set<ProfileAlias> toEvict
    ) {
        Deque<ProfileAlias> queue = new ArrayDeque<>();
        Set<ProfileAlias> visited = new HashSet<>();
        for (ProfileAlias alias : changedAliases) {
            toEvict.add(alias);
            if (visited.add(alias)) {
                queue.add(alias);
            }
        }
        while (!queue.isEmpty()) {
            ProfileAlias current = queue.poll();
            for (ManagedProfileRecord p : allProfiles) {
                if (p.connection().via() instanceof Setting.Given<ProfileAlias>(ProfileAlias viaAlias) && viaAlias.equals(current)) {
                    toEvict.add(p.alias());
                    if (visited.add(p.alias())) {
                        queue.add(p.alias());
                    }
                }
            }
        }
    }

    private static boolean hasSecretUpdates(UpdateTargetCommand cmd) {
        return cmd.privateKeyAction() == SecretUpdateAction.REPLACE || cmd.privateKeyAction() == SecretUpdateAction.CLEAR
            || cmd.passwordAction() == SecretUpdateAction.REPLACE || cmd.passwordAction() == SecretUpdateAction.CLEAR
            || cmd.passphraseAction() == SecretUpdateAction.REPLACE || cmd.passphraseAction() == SecretUpdateAction.CLEAR;
    }

    private static ProfileAlias nextCredentialRevision(ProfileAlias existing, long nextCatalogVersion) {
        long floor = Math.max(2L, nextCatalogVersion);
        long existingVersion = parseRevisionNumber(existing.value());
        long nextVersion = existingVersion >= floor && existingVersion < Long.MAX_VALUE
            ? existingVersion + 1L
            : floor;
        if (existingVersion == Long.MAX_VALUE) {
            String fallback = "v" + floor + "-r";
            return new ProfileAlias(fallback.equals(existing.value()) ? fallback + "2" : fallback);
        }
        return new ProfileAlias("v" + nextVersion);
    }

    private static long parseRevisionNumber(String value) {
        if (value == null || value.length() < 2 || value.charAt(0) != 'v') {
            return 0L;
        }
        long parsed = 0L;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return 0L;
            }
            int digit = c - '0';
            if (parsed > (Long.MAX_VALUE - digit) / 10L) {
                return Long.MAX_VALUE;
            }
            parsed = parsed * 10L + digit;
        }
        return parsed;
    }

    private static DesktopSettings adjustDesktopForOs(DesktopSettings existing, TargetOs nextOs) {
        return existing.fits(nextOs) ? existing : new DesktopSettings.NoDesktop();
    }

    private static void collectSecretIds(ManagedProfileRecord p, List<String> dest) {
        if (p.hasStoredKey()) {
            dest.add(p.keySecretId());
        }
        if (p.hasStoredPassword()) {
            dest.add(p.passwordSecretId());
        }
        if (p.hasStoredPassphrase()) {
            dest.add(p.passphraseSecretId());
        }
    }

    private ManagedInventoryView toInventoryView(ManagedTargetSnapshot snapshot) {
        Map<ProfileAlias, ManagedProfileRecord> profileMap = indexProfiles(snapshot.profiles());
        List<ManagedTargetView> targetViews = new ArrayList<>(snapshot.targets().size());
        for (ManagedTargetRecord rec : snapshot.targets()) {
            targetViews.add(presentTargetView(rec, profileMap));
        }
        List<ProfileChoice> profileChoices = buildProfileChoices(snapshot.profiles());
        return new ManagedInventoryView(snapshot.version(), snapshot.updatedAt().toString(), targetViews, profileChoices);
    }

    private static List<ProfileChoice> buildProfileChoices(List<ManagedProfileRecord> profiles) {
        List<ProfileChoice> profileChoices = new ArrayList<>(profiles.size());
        for (ManagedProfileRecord p : profiles) {
            profileChoices.add(new ProfileChoice(
                p.alias().value(),
                p.connection().host(),
                p.connection().port(),
                p.connection().user(),
                p.connection().auth().wire(),
                accessModeWire(p.connection().access()),
                p.origin().wire(),
                p.ownerTargetId() != null ? p.ownerTargetId().value() : null
            ));
        }
        return profileChoices;
    }

    private ManagedTargetView presentTargetView(ManagedTargetSnapshot snapshot, ManagedTargetRecord rec) {
        return presentTargetView(rec, indexProfiles(snapshot.profiles()));
    }

    private ManagedTargetView presentTargetView(
        ManagedTargetRecord rec,
        Map<ProfileAlias, ManagedProfileRecord> profileMap
    ) {
        Target t = rec.target();
        ManagedProfileRecord rw = Objects.requireNonNull(profileMap.get(t.writeProfile()), "writeProfile");
        ManagedProfileRecord ro = Objects.requireNonNull(profileMap.get(t.readProfile()), "readProfile");
        ProfileMode mode = (t.id().equals(ro.ownerTargetId()) && t.id().equals(rw.ownerTargetId()))
            ? ProfileMode.DIRECT
            : ProfileMode.EXISTING_PROFILES;
        ConnectionProfile conn = rw.connection();
        boolean hasKey = rw.hasStoredKey() || ro.hasStoredKey();
        boolean hasPw = rw.hasStoredPassword() || ro.hasStoredPassword();
        boolean hasPhrase = rw.hasStoredPassphrase() || ro.hasStoredPassphrase();

        String via = givenOrNull(conn.via(), ProfileAlias::value);
        String pinned = givenStringOrNull(conn.pinnedHostKey());
        String keyRef = givenStringOrNull(conn.keyRef());
        String workdir = givenStringOrNull(conn.workdir());
        String keychain = givenStringOrNull(rw.keychainEntry());

        String allowedRoot = givenOrNull(t.allowedRoot(), PosixRemotePath::value);
        String posixPython = givenOrNull(t.posixPython(), PosixPythonExecutable::value);
        String windowsWorkdir = givenOrNull(t.windows().workdir(), WindowsDirectory::value);
        String windowsPython = givenOrNull(t.windows().python(), WindowsPythonExecutable::value);
        Integer queueCap = t.queueCapacity() instanceof CapacityOverride.Explicit(var cap) ? cap.value() : null;
        Integer maxConc = t.maxConcurrency() instanceof CapacityOverride.Explicit(var cap) ? cap.value() : null;

        return new ManagedTargetView(
            t.id().value(),
            t.displayName().value(),
            rec.origin().wire(),
            mode.wire(),
            t.isEnabled(),
            t.os().wire(),
            t.readProfile().value(),
            t.writeProfile().value(),
            t.credentialRevision().value(),
            conn.host(),
            conn.port(),
            conn.user(),
            pinned,
            via,
            conn.auth().wire(),
            keyRef,
            workdir,
            rw.cert(),
            keychain,
            conn.tty() == TtyMode.TTY,
            hasKey,
            hasPw,
            hasPhrase,
            allowedRoot,
            posixPython,
            windowsWorkdir,
            windowsPython,
            queueCap,
            maxConc,
            rec.updatedAt().toString()
        );
    }

    private static String givenStringOrNull(Setting<String> setting) {
        return setting instanceof Setting.Given<String>(String value) ? value : null;
    }

    private static <T> String givenOrNull(Setting<T> setting, java.util.function.Function<T, String> extractor) {
        return setting instanceof Setting.Given<T>(T value) ? extractor.apply(value) : null;
    }

    private static ProfileMode inferProfileMode(Target t, Map<ProfileAlias, ManagedProfileRecord> profileMap) {
        ManagedProfileRecord ro = profileMap.get(t.readProfile());
        ManagedProfileRecord rw = profileMap.get(t.writeProfile());
        if (ro != null && rw != null && t.id().equals(ro.ownerTargetId()) && t.id().equals(rw.ownerTargetId())) {
            return ProfileMode.DIRECT;
        }
        return ProfileMode.EXISTING_PROFILES;
    }

    private static Map<ProfileAlias, ManagedProfileRecord> indexProfiles(List<ManagedProfileRecord> profiles) {
        Map<ProfileAlias, ManagedProfileRecord> map = new LinkedHashMap<>();
        for (ManagedProfileRecord p : profiles) {
            map.put(p.alias(), p);
        }
        return map;
    }

    private static ManagedTargetRecord findTarget(ManagedTargetSnapshot snapshot, TargetId id) {
        for (ManagedTargetRecord rec : snapshot.targets()) {
            if (rec.target().id().equals(id)) {
                return rec;
            }
        }
        return null;
    }

    private static ManagedTargetRecord findTargetRequired(ManagedTargetSnapshot snapshot, TargetId id) {
        ManagedTargetRecord rec = findTarget(snapshot, id);
        if (rec == null) {
            throw new IllegalStateException("Expected target '" + id.value() + "' missing after commit");
        }
        return rec;
    }

    private static TargetId parseTargetId(String raw) {
        if (raw == null) {
            throw invalidConfig("targetId is required");
        }
        String cleaned = stripClean(raw, "targetId");
        if (cleaned.isEmpty()) {
            throw invalidConfig("targetId is required");
        }
        try {
            return new TargetId(cleaned);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(ex.getMessage(), ex);
        }
    }

    private static ProfileAlias parseProfileAlias(String raw, String field) {
        if (raw == null) {
            throw invalidConfig(field + " is required");
        }
        String cleaned = stripClean(raw, field);
        if (cleaned.isEmpty()) {
            throw invalidConfig(field + " is required");
        }
        try {
            return new ProfileAlias(cleaned);
        } catch (IllegalArgumentException ex) {
            throw invalidConfig(field + ": " + ex.getMessage(), ex);
        }
    }

    private static CapacityOverride parseCapacityOverride(Integer value, String field) {
        if (value == null) {
            return new CapacityOverride.Inherited();
        }
        if (value < 1 || value > MAX_CAPACITY_OVERRIDE) {
            throw invalidConfig(field + " must be between 1 and " + MAX_CAPACITY_OVERRIDE);
        }
        return new CapacityOverride.Explicit(new io.github.jaeseongs95.opermand.domain.capacity.Capacity(value));
    }

    private static String requireBoundedText(String raw, int maxChars, String field) {
        if (raw == null) {
            throw invalidConfig(field + " is required");
        }
        String trimmed = stripClean(raw, field);
        if (trimmed.isEmpty()) {
            throw invalidConfig(field + " is required");
        }
        if (trimmed.length() > maxChars) {
            throw invalidConfig(field + " has invalid characters or exceeds " + maxChars + " characters");
        }
        if (trimmed.chars().anyMatch(Character::isWhitespace)) {
            throw invalidConfig(field + " must not contain whitespace");
        }
        return trimmed;
    }

    private static Setting<String> optionalBoundedText(String raw, int maxChars, String field) {
        if (raw == null) {
            return Setting.unset();
        }
        String trimmed = stripClean(raw, field);
        if (trimmed.isEmpty()) {
            return Setting.unset();
        }
        if (trimmed.length() > maxChars) {
            throw invalidConfig(field + " has invalid characters or exceeds " + maxChars + " characters");
        }
        return Setting.given(trimmed);
    }

    private static String nonBlankCleanOrNull(String raw, String field) {
        if (raw == null) {
            return null;
        }
        String trimmed = stripClean(raw, field);
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String stripClean(String raw, String field) {
        if (Utf8Text.hasInvalidOrHiddenCharacters(raw)) {
            throw invalidConfig(field + " has invalid characters");
        }
        return raw.strip();
    }

    private static void validateHostKeyPin(String pin) {
        if (!SHA256_PIN.matcher(pin).matches()) {
            throw invalidConfig("trustedHostKey must be formatted as SHA256:<43-char base64 digest without padding>");
        }
        try {
            String b64 = pin.substring("SHA256:".length());
            byte[] digest = Base64.getDecoder().decode(b64);
            if (digest.length != 32) {
                throw invalidConfig("trustedHostKey must decode to a 32-byte SHA-256 fingerprint");
            }
            if (!Base64.getEncoder().withoutPadding().encodeToString(digest).equals(b64)) {
                throw invalidConfig("trustedHostKey must use canonical unpadded Base64 encoding");
            }
        } catch (IllegalArgumentException ex) {
            throw invalidConfig("trustedHostKey contains invalid Base64", ex);
        }
    }

    private static String accessModeWire(AccessMode access) {
        return switch (access) {
            case READ_ONLY -> "read_only";
            case READ_WRITE -> "read_write";
        };
    }

    private static String sanitizeCorrelationKey(String actor) {
        if (actor == null || actor.isBlank() || Utf8Text.hasInvalidOrHiddenCharacters(actor)) {
            return null;
        }
        String truncated = AuditEvent.truncateNote(actor.strip(), AuditEvent.MAX_CORRELATION_KEY_CHARS);
        return truncated.isEmpty() ? null : truncated;
    }

    private static TargetManagementException invalidConfig(String message) {
        return new TargetManagementException(TargetManagementError.INVALID_CONFIG, message);
    }

    private static TargetManagementException invalidConfig(String message, Throwable cause) {
        return new TargetManagementException(TargetManagementError.INVALID_CONFIG, message, cause);
    }
}
