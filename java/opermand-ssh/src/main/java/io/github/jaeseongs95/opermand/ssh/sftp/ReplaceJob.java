package io.github.jaeseongs95.opermand.ssh.sftp;

import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import java.util.Objects;
import org.apache.sshd.sftp.client.SftpClient;

/**
 * Everything {@link AtomicReplacer} needs to put a verified temporary file in place of the target: the client, where the file is, the name of the temporary file (next
 * to the target, written and verified already), how the target looked when the transfer began, what to do when it exists, what the finished file must be, and optionally
 * the target and limits needed by a {@link MetadataPreservingReplacer}.
 *
 * @param client the SFTP client of the session
 * @param location the path of the target
 * @param tempName the file name of the temporary file in the target's directory
 * @param original how the target looked before the transfer: {@link PathInspection.Absent} or {@link PathInspection.Present}
 * @param overwrite whether an existing target may be replaced
 * @param expectedSize the size the finished file must have
 * @param expectedSha256 the digest of the content that was written and verified in the temporary file
 * @param target optional remote execution target for metadata-preserving replacement (may be {@code null} when SFTP rename is used)
 * @param limits optional transfer limits for metadata-preserving replacement (may be {@code null} when SFTP rename is used)
 * @param onTransportLost callback invoked when cleanup detects transport loss so the pooled session is discarded
 */
record ReplaceJob(SftpClient client, SftpLocation location, String tempName, PathInspection original, OverwriteMode overwrite, long expectedSize,
                  Digest expectedSha256, RemoteTarget target, TransferLimits limits, Runnable onTransportLost) {

    ReplaceJob {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(tempName, "tempName");
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(overwrite, "overwrite");
        Objects.requireNonNull(expectedSha256, "expectedSha256");
        onTransportLost = onTransportLost != null ? onTransportLost : () -> { };
        if (!(original instanceof PathInspection.Absent) && !(original instanceof PathInspection.Present)) {
            throw new IllegalArgumentException("The original is a file that exists or one that does not");
        }
        if (expectedSize < 0) {
            throw new IllegalArgumentException("expectedSize must not be negative");
        }
    }

    ReplaceJob(SftpClient client, SftpLocation location, String tempName, PathInspection original, OverwriteMode overwrite, long expectedSize,
               Digest expectedSha256) {
        this(client, location, tempName, original, overwrite, expectedSize, expectedSha256, null, null, () -> { });
    }

    ReplaceJob(SftpClient client, SftpLocation location, String tempName, PathInspection original, OverwriteMode overwrite, long expectedSize,
               Digest expectedSha256, RemoteTarget target, TransferLimits limits) {
        this(client, location, tempName, original, overwrite, expectedSize, expectedSha256, target, limits, () -> { });
    }

    /** The SFTP path of the temporary file. */
    String tempPath() {
        return location.sibling(tempName);
    }
}
