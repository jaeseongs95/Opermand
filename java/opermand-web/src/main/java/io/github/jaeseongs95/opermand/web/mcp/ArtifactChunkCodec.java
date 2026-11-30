package io.github.jaeseongs95.opermand.web.mcp;

import java.util.Base64;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.artifact.ChunkDigest;
import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;

/**
 * Canonical Base64 encoder/decoder for MCP {@code artifact-chunk}, {@code artifact-read}, and {@code ui-upload-chunk}
 * enforcing 1..262144 decoded byte bounds and canonical re-encode equality ({@code ARTIFACT_INVALID_CHUNK}).
 */
@Component
public class ArtifactChunkCodec {

    private static final Base64.Decoder STRICT_DECODER = Base64.getDecoder();
    private static final Base64.Encoder CANONICAL_ENCODER = Base64.getEncoder();

    /** Decodes {@code base64Data}, rejecting non-canonical padding/characters and lengths outside 1..262144 bytes. */
    public byte[] decodeCanonicalChunk(String base64Data) {
        Objects.requireNonNull(base64Data, "data");
        if (base64Data.isEmpty()) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        }
        byte[] decoded;
        try {
            decoded = STRICT_DECODER.decode(base64Data);
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK, ex);
        }
        if (decoded.length < 1 || decoded.length > ChunkDigest.MAX_CHUNK_BYTES) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        }
        String reEncoded = CANONICAL_ENCODER.encodeToString(decoded);
        if (!reEncoded.equals(base64Data)) {
            throw new RequestRefusedException(ArtifactErrorCode.ARTIFACT_INVALID_CHUNK);
        }
        return decoded;
    }

    /** Encodes raw bytes cleanly as canonical Base64. */
    public String encode(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return CANONICAL_ENCODER.encodeToString(bytes);
    }
}
