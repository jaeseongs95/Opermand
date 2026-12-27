package io.github.jaeseongs95.opermand.client.upload;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.StreamDigest;

/**
 * Stages a local PC file to the Opermand B-2a endpoint over owner-authenticated HTTP without placing file bytes in MCP context.
 */
public final class ClientUploadService {

    public static final int DEFAULT_CHUNK_BYTES = 262_144;

    private final UploadTransport transport;
    private final Digester digester;
    private final int chunkSize;
    private final SafeFilesystem fs = SafeFilesystem.INSTANCE;

    public ClientUploadService(UploadTransport transport, Digester digester) {
        this(transport, digester, DEFAULT_CHUNK_BYTES);
    }

    public ClientUploadService(UploadTransport transport, Digester digester, int chunkSize) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.digester = Objects.requireNonNull(digester, "digester");
        if (chunkSize < 1 || chunkSize > DEFAULT_CHUNK_BYTES) {
            throw new IllegalArgumentException("chunkSize must be between 1 and " + DEFAULT_CHUNK_BYTES);
        }
        this.chunkSize = chunkSize;
    }

    /**
     * Reads {@code file}, computes its SHA-256 and size, reserves staging storage, uploads sequential chunks,
     * completes staging, and verifies {@code stat} matches {@code READY} (case-insensitive), size, and SHA-256.
     */
    public StagedUploadResult upload(URI adminOrigin, String authorizationHeader, RequestKey operationKey, Path file) {
        Objects.requireNonNull(adminOrigin, "adminOrigin");
        Objects.requireNonNull(authorizationHeader, "authorizationHeader");
        Objects.requireNonNull(operationKey, "operationKey");
        Path safeFile = fs.validateSafePath(Objects.requireNonNull(file, "file"));
        fs.rejectReparsePoint(safeFile, false);
        if (!Files.isRegularFile(safeFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Upload source must be an existing regular file: " + safeFile);
        }

        Path fileNamePath = safeFile.getFileName();
        FileName fileName = new FileName(fileNamePath == null ? "upload.bin" : fileNamePath.toString());
        FileSummary summary = summarizeFile(safeFile);

        ArtifactUuid uuid = transport.begin(adminOrigin, authorizationHeader, operationKey, fileName, summary.size(), summary.sha256());
        uploadChunks(adminOrigin, authorizationHeader, uuid, safeFile);
        ArtifactUuid completedUuid = transport.complete(adminOrigin, authorizationHeader, uuid);
        if (!uuid.equals(completedUuid)) {
            throw new IllegalStateException("Upload completion returned mismatched UUID");
        }
        UploadTransport.StagedStatus status = transport.stat(adminOrigin, authorizationHeader, uuid);
        verifyStatus(uuid, summary, status);
        return new StagedUploadResult(uuid, summary.size(), summary.sha256());
    }

    private void uploadChunks(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid, Path file) {
        byte[] buffer = new byte[chunkSize];
        int sequence = 0;
        long totalReceived = 0L;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                int read = readFully(in, buffer);
                if (read == 0) {
                    break;
                }
                byte[] payload = read == buffer.length ? buffer : Arrays.copyOf(buffer, read);
                Digest chunkDigest = digester.digest(payload);
                totalReceived += payload.length;
                UploadTransport.ChunkAck ack = transport.putChunk(adminOrigin, authorizationHeader, uuid, sequence, payload, chunkDigest);
                verifyChunkAck(uuid, sequence + 1, totalReceived, ack);
                sequence++;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading file during chunk upload: " + file, ex);
        }
    }

    private static FileSummary summarizeFile(Path file) {
        StreamDigest digest = StreamDigest.sha256();
        byte[] buffer = new byte[DEFAULT_CHUNK_BYTES];
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed hashing upload file: " + file, ex);
        }
        return new FileSummary(digest.count(), digest.finishSha256());
    }

    private static int readFully(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read == -1) {
                break;
            }
            offset += read;
        }
        return offset;
    }

    private static void verifyChunkAck(ArtifactUuid expectedUuid, int expectedChunkCount, long expectedReceivedBytes, UploadTransport.ChunkAck ack) {
        if (ack == null || !expectedUuid.equals(ack.uuid())) {
            throw new IllegalStateException("Upload chunk acknowledgment UUID mismatch");
        }
        if (ack.chunkCount() != expectedChunkCount || ack.receivedBytes() != expectedReceivedBytes) {
            throw new IllegalStateException("Upload chunk acknowledgment count or byte total mismatch");
        }
    }

    private static void verifyStatus(ArtifactUuid expectedUuid, FileSummary summary, UploadTransport.StagedStatus status) {
        if (!expectedUuid.equals(status.uuid())) {
            throw new IllegalStateException("Upload status UUID mismatch");
        }
        if (!"ready".equalsIgnoreCase(status.state())) {
            throw new IllegalStateException("Uploaded artifact did not reach READY state: " + status.state());
        }
        if (status.receivedBytes() != summary.size() || !summary.sha256().equals(status.sha256())) {
            throw new IllegalStateException("Uploaded artifact digest or byte count verification failed");
        }
    }

    private record FileSummary(long size, Digest sha256) {
    }

    public record StagedUploadResult(ArtifactUuid uuid, long size, Digest sha256) {
    }
}
