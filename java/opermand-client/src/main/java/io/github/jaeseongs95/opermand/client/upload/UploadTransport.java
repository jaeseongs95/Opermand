package io.github.jaeseongs95.opermand.client.upload;

import java.net.URI;

import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;

/**
 * Transport port implementing the B-2a staged upload HTTP protocol ({@code /api/artifacts*}).
 */
public interface UploadTransport {

    ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256);

    ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid, int sequence, byte[] bytes, Digest chunkSha256);

    ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid);

    StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid);

    record ChunkAck(ArtifactUuid uuid, int chunkCount, long receivedBytes) {
    }

    record StagedStatus(ArtifactUuid uuid, String state, long declaredBytes, long receivedBytes, Digest sha256) {
    }
}
