package io.github.jaeseongs95.opermand.app.target;

import java.time.Instant;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;

/**
 * Storage port for persisted SSH profiles and target servers. Implementations declare no transactions (Principles 4.4);
 * {@link TargetManagementService} owns the transaction boundaries.
 */
public interface ManagedTargetStore {

    /** True once {@code managed_target_state} row {@code id = 1} exists. */
    boolean isInitialized();

    /** Loads the full profile and target catalog ordered deterministically, along with the current revision version. */
    ManagedTargetSnapshot loadAll();

    /** Inserts the initial state row ({@code version = 1}), bootstrap profiles, and bootstrap targets on first startup. */
    void initializeSeed(ManagedTargetSnapshot initial);

    /** Optimistically increments the global catalog version from {@code expectedVersion}; returns {@code false} on conflict. */
    boolean advanceVersion(long expectedVersion, Instant updatedAt);

    /** Inserts or updates a managed SSH profile row. */
    void upsertProfile(ManagedProfileRecord profile);

    /** Inserts or updates a managed target row. */
    void upsertTarget(ManagedTargetRecord target);

    /** Deletes a target row by id. */
    void deleteTarget(TargetId id);

    /** Deletes a profile row by alias. */
    void deleteProfile(ProfileAlias alias);
}
