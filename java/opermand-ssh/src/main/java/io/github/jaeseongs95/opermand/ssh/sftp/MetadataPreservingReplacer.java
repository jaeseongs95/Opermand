package io.github.jaeseongs95.opermand.ssh.sftp;

import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.RemoteTarget;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import java.util.Objects;

/**
 * Replaces an existing regular file with a verified sibling temporary file while preserving target-native security metadata
 * that SFTP rename extensions do not retain.
 *
 * <p>Implementations are registered as Spring beans; {@link AtomicReplacer} selects the first replacer whose {@link #applies} method
 * returns {@code true} for the target path syntax. Targets for which no metadata-preserving replacer applies continue to use
 * SFTP rename semantics.
 */
public interface MetadataPreservingReplacer {

    /** Result of a metadata-preserving replacement attempt. */
    sealed interface Outcome permits Replaced, Refused, Unconfirmed {
    }

    /**
     * The target file was replaced atomically while keeping the original file under {@code backupName} until read-back confirmation.
     *
     * @param method the replacement mechanism that succeeded
     */
    record Replaced(ReplaceMethod method) implements Outcome {
        public Replaced {
            Objects.requireNonNull(method, "method");
        }
    }

    /**
     * Replacement was refused before modifying the target file; no backup was created and the caller may clean up the temporary file.
     *
     * @param code why replacement was refused
     * @param diagnostic supporting transfer diagnostic
     */
    record Refused(TransferErrorCode code, FileDiagnostic diagnostic) implements Outcome {
        public Refused {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(diagnostic, "diagnostic");
        }
    }

    /**
     * Replacement could not be confirmed as either cleanly completed or cleanly refused; the caller must treat the target as unconfirmed.
     *
     * @param cause why the outcome is unconfirmed
     */
    record Unconfirmed(UnconfirmedCause cause) implements Outcome {
        public Unconfirmed {
            Objects.requireNonNull(cause, "cause");
        }
    }

    /** Whether this replacer handles paths of the given syntax. */
    boolean applies(RemotePath path);

    /**
     * Atomically replaces {@code targetPath} with the sibling file {@code tempName}, storing the displaced original under
     * the sibling file {@code backupName}.
     *
     * @param target the remote execution target
     * @param targetPath the existing file to replace
     * @param tempName the sibling temporary file name containing the verified payload
     * @param backupName the sibling backup file name for the displaced original
     * @param limits the transfer deadline and size limits
     * @return whether the replacement succeeded, was cleanly refused, or ended unconfirmed
     */
    Outcome replace(RemoteTarget target, RemotePath targetPath, String tempName, String backupName, TransferLimits limits);
}
