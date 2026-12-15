package io.github.jaeseongs95.opermand.store.journal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;

/**
 * Read-only metadata lookup over the {@code operation} table. Reads only database columns ({@code id}, {@code contract_digest}, {@code state}) and never touches
 * encrypted body attachments or the attachment keyring.
 */
@Component
public class OperationMetadataLookup {

    public static final int BATCH_CHUNK_SIZE = 500;

    /** Identifying metadata of an existing operation row without decrypting any body attachments. */
    public record Entry(OperationId id, Digest contractDigest) {
        public Entry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(contractDigest, "contractDigest");
        }

        public boolean hasContract(Digest expected) {
            return contractDigest.equals(expected);
        }
    }

    private final OperationRowRepository operations;

    public OperationMetadataLookup(OperationRowRepository operations) {
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    public Optional<Entry> findByRequestKey(RequestKey key) {
        Objects.requireNonNull(key, "key");
        return operations.findByRequestKey(key.value()).map(OperationMetadataLookup::toEntry);
    }

    public Optional<Entry> findById(OperationId id) {
        Objects.requireNonNull(id, "id");
        return operations.findById(id.value()).map(OperationMetadataLookup::toEntry);
    }

    /** Batch-loads identifying metadata for all matching request keys in bounded {@code IN (...)} chunks. */
    public Map<RequestKey, Entry> findByRequestKeys(Collection<RequestKey> keys) {
        Objects.requireNonNull(keys, "keys");
        if (keys.isEmpty()) {
            return Map.of();
        }
        Set<String> uniqueValues = new LinkedHashSet<>(keys.size() * 2);
        for (RequestKey key : keys) {
            uniqueValues.add(Objects.requireNonNull(key, "key").value());
        }
        List<String> rawKeys = new ArrayList<>(uniqueValues);
        Map<RequestKey, Entry> found = new HashMap<>(rawKeys.size() * 2);
        for (int start = 0; start < rawKeys.size(); start += BATCH_CHUNK_SIZE) {
            List<String> slice = rawKeys.subList(start, Math.min(start + BATCH_CHUNK_SIZE, rawKeys.size()));
            for (OperationRow row : operations.findByRequestKeyIn(slice)) {
                found.put(new RequestKey(row.requestKey()), toEntry(row));
            }
        }
        return found;
    }

    /** Batch-loads identifying metadata for all matching operation ids in bounded {@code IN (...)} chunks. */
    public Map<OperationId, Entry> findByIds(Collection<OperationId> ids) {
        Objects.requireNonNull(ids, "ids");
        if (ids.isEmpty()) {
            return Map.of();
        }
        Set<String> uniqueValues = new LinkedHashSet<>(ids.size() * 2);
        for (OperationId id : ids) {
            uniqueValues.add(Objects.requireNonNull(id, "id").value());
        }
        List<String> rawIds = new ArrayList<>(uniqueValues);
        Map<OperationId, Entry> found = new HashMap<>(rawIds.size() * 2);
        for (int start = 0; start < rawIds.size(); start += BATCH_CHUNK_SIZE) {
            List<String> slice = rawIds.subList(start, Math.min(start + BATCH_CHUNK_SIZE, rawIds.size()));
            for (OperationRow row : operations.findAllById(slice)) {
                found.put(new OperationId(row.id()), toEntry(row));
            }
        }
        return found;
    }

    public int unknownOperations() {
        return Math.toIntExact(operations.countLiveUnknown());
    }

    private static Entry toEntry(OperationRow row) {
        return new Entry(new OperationId(row.id()), new Digest(row.contractDigest()));
    }
}
