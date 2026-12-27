package io.github.jaeseongs95.opermand.migrate.target;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.store.journal.OperationMetadataLookup;

/** What the 3.0 store already holds, read only from database metadata (no attachment decryption or keyring access): an operation by request key or id, and how many operations are in the unknown state. */
public interface ExistingHistory {

    /** {@code Optional} has the one meaning "no such operation". */
    Optional<OperationMetadataLookup.Entry> byRequestKey(RequestKey key);

    Optional<OperationMetadataLookup.Entry> byId(OperationId id);

    /** Batch lookup by request key; implementations backed by SQL override this to execute chunked {@code IN} queries. */
    default Map<RequestKey, OperationMetadataLookup.Entry> byRequestKeys(Collection<RequestKey> keys) {
        Map<RequestKey, OperationMetadataLookup.Entry> found = new HashMap<>();
        for (RequestKey key : keys) {
            byRequestKey(key).ifPresent(entry -> found.put(key, entry));
        }
        return found;
    }

    /** Batch lookup by operation id; implementations backed by SQL override this to execute chunked {@code IN} queries. */
    default Map<OperationId, OperationMetadataLookup.Entry> byIds(Collection<OperationId> ids) {
        Map<OperationId, OperationMetadataLookup.Entry> found = new HashMap<>();
        for (OperationId id : ids) {
            byId(id).ifPresent(entry -> found.put(id, entry));
        }
        return found;
    }

    /** The operations in the unknown state: the count the 3.0 scheduler compares with its unknown budget before it starts a new operation. */
    int unknownOperations();
}
