package io.github.jaeseongs95.opermand.app.target;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.remote.ProfileLookup;
import io.github.jaeseongs95.opermand.app.remote.ProfileMetadataSource;
import io.github.jaeseongs95.opermand.app.remote.ProfileSource;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTargets;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;

/**
 * Lock-free live registry backing {@link TargetSource}, {@link ConfiguredTargets}, {@link ProfileSource},
 * and {@link ProfileMetadataSource}. Initialized eagerly from validated bootstrap settings before database
 * migrations run, then atomically swapped whenever {@link TargetManagementService} persists a snapshot.
 */
public final class LiveTargetRegistry implements TargetSource, ConfiguredTargets, ProfileSource, ProfileMetadataSource {

    private record LiveState(
        long version,
        Instant updatedAt,
        ResolvedTargets resolvedTargets,
        List<Target> configuredTargets,
        Map<ProfileAlias, ManagedProfileRecord> profilesByAlias
    ) {
    }

    private final Digester digester;
    private final AtomicReference<LiveState> state;

    public LiveTargetRegistry(ManagedTargetSnapshot initialSnapshot, Digester digester) {
        this.digester = Objects.requireNonNull(digester, "digester");
        this.state = new AtomicReference<>(compile(Objects.requireNonNull(initialSnapshot, "initialSnapshot")));
    }

    /** Atomically replaces the active runtime view after a durable commit. */
    public void publish(ManagedTargetSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        state.set(compile(snapshot));
    }

    public long currentVersion() {
        return state.get().version();
    }

    /** Returns the managed profile record for {@code alias}, or {@code null} if unknown. */
    public ManagedProfileRecord findManagedProfile(ProfileAlias alias) {
        Objects.requireNonNull(alias, "alias");
        return state.get().profilesByAlias().get(alias);
    }

    @Override
    public TargetLookup lookup(TargetId id) {
        Objects.requireNonNull(id, "id");
        return state.get().resolvedTargets().lookup(id);
    }

    @Override
    public List<Target> entries() {
        return state.get().configuredTargets();
    }

    @Override
    public ProfileLookup lookup(ProfileAlias alias) {
        Objects.requireNonNull(alias, "alias");
        ManagedProfileRecord record = state.get().profilesByAlias().get(alias);
        return record != null
            ? new ProfileLookup.Found(record.connection())
            : new ProfileLookup.NotConfigured(alias);
    }

    @Override
    public ProfileMetadataLookup lookupMetadata(ProfileAlias alias) {
        Objects.requireNonNull(alias, "alias");
        ManagedProfileRecord record = state.get().profilesByAlias().get(alias);
        return record != null
            ? new ProfileMetadataLookup.Found(record.cert(), record.keychainEntry())
            : new ProfileMetadataLookup.Absent();
    }

    /** Builds a validated {@link LiveState} and throws {@link IllegalStateException} for missing profiles or cycles. */
    private LiveState compile(ManagedTargetSnapshot snapshot) {
        Map<ProfileAlias, ManagedProfileRecord> byAlias = new LinkedHashMap<>();
        for (ManagedProfileRecord profile : snapshot.profiles()) {
            byAlias.putIfAbsent(profile.alias(), profile);
        }
        Map<ProfileAlias, ManagedProfileRecord> immutableProfiles = Map.copyOf(byAlias);
        List<ManagedTargetRecord> targetRecords = snapshot.targets();
        List<Target> configured = new ArrayList<>(targetRecords.size());
        List<ResolvedTarget> resolved = new ArrayList<>(targetRecords.size());
        for (ManagedTargetRecord record : targetRecords) {
            Target target = record.target();
            configured.add(target);
            ConnectionProfile reader = requireProfile(immutableProfiles, target.readProfile(), target);
            ConnectionProfile writer = requireProfile(immutableProfiles, target.writeProfile(), target);
            List<ConnectionProfile> readJumps = resolveJumpChain(immutableProfiles, reader);
            List<ConnectionProfile> writeJumps = resolveJumpChain(immutableProfiles, writer);
            resolved.add(ResolvedTarget.of(target, reader, writer, writeJumps, readJumps, digester));
        }
        return new LiveState(
            snapshot.version(),
            snapshot.updatedAt(),
            new ResolvedTargets(resolved),
            List.copyOf(configured),
            immutableProfiles
        );
    }

    private static ConnectionProfile requireProfile(
        Map<ProfileAlias, ManagedProfileRecord> profiles,
        ProfileAlias alias,
        Target target
    ) {
        ManagedProfileRecord found = profiles.get(alias);
        if (found == null) {
            throw new IllegalStateException(
                "Target '" + target.id().value() + "' references unknown SSH profile '" + alias.value() + "'"
            );
        }
        return found.connection();
    }

    private static List<ConnectionProfile> resolveJumpChain(
        Map<ProfileAlias, ManagedProfileRecord> profiles,
        ConnectionProfile leaf
    ) {
        List<ConnectionProfile> jumps = new ArrayList<>();
        Set<ProfileAlias> visited = new HashSet<>();
        Setting<ProfileAlias> next = leaf.via();
        while (next instanceof Setting.Given<ProfileAlias> given) {
            ProfileAlias alias = given.value();
            if (!visited.add(alias)) {
                throw new IllegalStateException("Cyclic SSH jump chain detected at profile '" + alias.value() + "'");
            }
            ManagedProfileRecord jumpRecord = profiles.get(alias);
            if (jumpRecord == null) {
                throw new IllegalStateException("Unknown jump SSH profile '" + alias.value() + "'");
            }
            ConnectionProfile jump = jumpRecord.connection();
            jumps.add(jump);
            next = jump.via();
        }
        return List.copyOf(jumps);
    }
}
