package io.github.jaeseongs95.opermand.migrate.target;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;

/** The history metadata of an existing 3.0 store, read directly from the {@code operation} table without reading or creating a keyring. */
final class StoredHistory implements ExistingHistory {

    private final OperationMetadataLookup lookup;

    StoredHistory(OperationMetadataLookup lookup) {
        this.lookup = lookup;
    }

    @Override
    public Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key) {
        return lookup.findByRequestKey(key);
    }

    @Override
    public Optional<OperationMetadataLookup.Entry> byId(OperationId id) {
        return lookup.findById(id);
    }

    @Override
    public Map<RequestKey, OperationMetadataLookup.Entry> byRequestKeys(Collection<RequestKey> keys) {
        return lookup.findByRequestKeys(keys);
    }

    @Override
    public Map<OperationId, OperationMetadataLookup.Entry> byIds(Collection<OperationId> ids) {
        return lookup.findByIds(ids);
    }

    @Override
    public int unknownOperations() {
        return lookup.unknownOperations();
    }
}
