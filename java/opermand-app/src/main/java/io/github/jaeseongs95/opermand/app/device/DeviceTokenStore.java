package io.github.jaeseongs95.opermand.app.device;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;

/**
 * Append-only storage port for scoped device tokens and their revocations (stage 4 design B-2, V10).
 * Implementations declare no transaction boundaries (Principles 4.4) and contain no update or delete SQL.
 */
public interface DeviceTokenStore {

    /** Inserts a newly issued device token row. */
    void insert(DeviceToken token);

    /** Finds a device token and its revocation timestamp (if revoked) by identifier. */
    Optional<DeviceToken> findById(DeviceTokenId id);

    /** Lists all device tokens ordered by creation time ascending, without secrets or digests. */
    List<DeviceTokenSummary> listAll();

    /**
     * Appends a revocation row if one does not already exist for {@code id}.
     *
     * @return {@code true} if this call inserted the revocation row, {@code false} if a revocation row already existed
     */
    boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy);
}
