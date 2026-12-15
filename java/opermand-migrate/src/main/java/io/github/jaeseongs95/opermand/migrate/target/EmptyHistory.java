package io.github.jaeseongs95.opermand.migrate.target;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;

/** The history of a 3.0 store that does not exist yet: nothing. A dry run against a data folder without a store uses it, so that the dry run does not create the store. */
public final class EmptyHistory implements ExistingHistory {

    @Override
    public Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key) {
        return Optional.empty();
    }

    @Override
    public Optional<OperationMetadataLookup.Entry> byId(OperationId id) {
        return Optional.empty();
    }

    @Override
    public Map<RequestKey, OperationMetadataLookup.Entry> byRequestKeys(Collection<RequestKey> keys) {
        return Map.of();
    }

    @Override
    public Map<OperationId, OperationMetadataLookup.Entry> byIds(Collection<OperationId> ids) {
        return Map.of();
    }

    @Override
    public int unknownOperations() {
        return 0;
    }
}
