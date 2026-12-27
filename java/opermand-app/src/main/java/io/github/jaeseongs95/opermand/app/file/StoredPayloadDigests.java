package io.github.jaeseongs95.opermand.app.file;

import java.io.IOException;
import java.nio.ByteBuffer;

import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRecord;
import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;

/** Shared chunk validation and whole-file SHA-256 verification for transfer and staged artifacts. */
final class StoredPayloadDigests {

    private final Digester digester;

    StoredPayloadDigests(Digester digester) {
        this.digester = digester;
    }

    Digest validateChunkAndDigest(int sequence, byte[] bytes, Digest claimedSha256) {
        if (sequence < 0) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_SEQUENCE_OR_SIZE);
        }
        if (bytes.length < 1 || bytes.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.INVALID_ARTIFACT_CHUNK);
        }
        Digest actual = digester.digest(bytes);
        if (claimedSha256 != null && !actual.equals(claimedSha256)) {
            throw new RequestRefusedException(ArtifactErrorCode.CHUNK_HASH_MISMATCH);
        }
        return actual;
    }

    Digest hashStoredBytes(ArtifactPayloadStore payloads, ArtifactRecord record) {
        StreamDigest whole = StreamDigest.sha256();
        if (record.spec().sizeBytes() == 0) {
            try {
                long storedLength = payloads.length(record.id());
                if (storedLength != 0L) {
                    throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR);
                }
            } catch (RequestRefusedException e) {
                if (e.code() != ArtifactErrorCode.ARTIFACT_NOT_FOUND) {
                    throw e;
                }
            }
            return whole.finishSha256();
        }
        try (PayloadRead read = payloads.open(record.id())) {
            ByteBuffer buffer = ByteBuffer.allocate(ChunkDigest.MAX_CHUNK_BYTES);
            long remaining = record.spec().sizeBytes();
            while (remaining > 0) {
                int n = read.channel().read(buffer);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    throw new IOException("Payload channel returned 0 bytes before reaching end-of-stream");
                }
                buffer.flip();
                if (buffer.remaining() > remaining) {
                    throw new IOException("Stored payload exceeds declared size (" + record.spec().sizeBytes() + " bytes)");
                }
                int take = buffer.remaining();
                whole.update(buffer.array(), 0, take);
                remaining -= take;
                buffer.clear();
            }
            if (remaining != 0) {
                throw new IOException("Unexpected EOF reading stored payload bytes (" + remaining + " bytes remaining)");
            }
            buffer.clear();
            buffer.limit(1);
            int extra = read.channel().read(buffer);
            if (extra > 0) {
                throw new IOException("Stored payload exceeds declared size (" + record.spec().sizeBytes() + " bytes)");
            }
            if (extra == 0) {
                throw new IOException("Payload channel returned 0 bytes while verifying end-of-stream");
            }
        } catch (IOException e) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_STORAGE_IO_ERROR, e);
        }
        return whole.finishSha256();
    }
}
