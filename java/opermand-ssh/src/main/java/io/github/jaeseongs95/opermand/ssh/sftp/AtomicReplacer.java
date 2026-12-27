package io.github.jaeseongs95.opermand.ssh.sftp;

import io.github.jaeseongs95.opermand.app.remote.FileDiagnostic;
import io.github.jaeseongs95.opermand.app.remote.ReplaceMethod;
import io.github.jaeseongs95.opermand.app.remote.RestoreEvidence;
import io.github.jaeseongs95.opermand.app.remote.UnconfirmedCause;
import io.github.jaeseongs95.opermand.app.remote.UploadResult;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.operation.OverwriteMode;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHFsyncExtension;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.apache.sshd.sftp.common.extensions.openssh.FsyncExtensionParser;
import org.apache.sshd.sftp.common.extensions.openssh.PosixRenameExtensionParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puts a verified temporary file in place of the target, and says what became of the target (stage 3 design 4.2). The upload code writes and checks the
 * temporary file; this class does the replacement and what follows it, and an upload is {@link UploadResult.Published} only from here and only after the
 * replacement is read back.
 *
 * <p>How the file is put in place:
 * <ul>
 *   <li>the target does not exist, or must not be replaced: a plain {@code rename}. A server refuses it when the target exists, so the step is atomic and a second
 *       writer to the same name loses ({@link ReplaceMethod#NO_CLOBBER_RENAME});</li>
 *   <li>the target exists and may be replaced, and a {@link MetadataPreservingReplacer} applies to the target path syntax (such as Windows Win32 {@code ReplaceFile}):
 *       that replacer atomically swaps in the verified temporary file while preserving target-native metadata and keeping a backup until read-back confirmation
 *       ({@link ReplaceMethod#WINDOWS_REPLACE_FILE});</li>
 *   <li>otherwise, when the server offers {@code posix-rename@openssh.com}: that extension, which replaces in one atomic step
 *       ({@link ReplaceMethod#POSIX_RENAME});</li>
 *   <li>the extension is not offered: the target is renamed to a backup name, the new file renamed in, and the backup removed once the new file is confirmed. When the
 *       second rename or the confirmation fails, the backup is renamed back ({@link ReplaceMethod#BACKUP_SWAP}).</li>
 * </ul>
 * The overload {@code rename(old, new, CopyMode...)} of MINA is never used: with SFTP version 3 and 4, which is what OpenSSH's {@code sftp-server} speaks, an option
 * makes the call throw {@code UnsupportedOperationException} before anything is sent (rule A-LSP; the embedded server negotiates 6 and hides that).
 *
 * <p>What the result says, after the temporary file is complete:
 * <ul>
 *   <li>the file is read back after the replacement (type and size, and one read of it), and only then is the answer {@code Published};</li>
 *   <li>if the read-back fails, the original is put back where a backup exists (and where there was no original, the new file is removed): the result is
 *       {@code RolledBack} when the original is confirmed back, {@code Unconfirmed} when it is not. With the one-step replacement there is no backup, so a failure after
 *       it is {@code Unconfirmed} (the replacement stays, unconfirmed);</li>
 *   <li>the flush of the file ({@code fsync@openssh.com}) is tried only when the server offers it. A server that does not offer it leaves the result
 * {@code Published}; a flush that is tried and fails is {@code Unconfirmed(DurabilityUnconfirmed)};</li>
 *   <li>a temporary or backup file that cannot be removed is {@code Unconfirmed(CleanupUnconfirmed)}, because the target's directory holds something that nobody asked
 *       for.</li>
 * </ul>
 * Before the replacement the target is looked at again and compared with how it looked when the transfer began ({@code FILE_CHANGED} when it differs). The adapter does
 * not retry any step: a step that is not confirmed is reported as it is.
 */
public class AtomicReplacer {

    private static final Logger LOG = LoggerFactory.getLogger(AtomicReplacer.class);
    private static final String TEMP_PREFIX = ".opermand-";
    private static final String BACKUP_PREFIX = ".opermand-bak-";
    private static final String TEMP_SUFFIX = ".part";
    /** 24 random bytes, shown as 48 hexadecimal characters: the name of a file nobody can guess, made with an exclusive create. */
    private static final int NAME_BYTES = 24;

    private final RemotePathChecker checker;
    private final SftpFailureClassifier classifier;
    private final SecureRandom random;
    private final Clock clock;
    private final List<MetadataPreservingReplacer> metadataReplacers;

    /**
     * @param checker looks at the target again before the replacement
     * @param classifier the meaning of an SFTP failure
     * @param random the source of the unguessable names
     * @param clock the one source of time: when a replacement was confirmed
     */
    public AtomicReplacer(RemotePathChecker checker, SftpFailureClassifier classifier, SecureRandom random, Clock clock) {
        this(checker, classifier, random, clock, List.of());
    }

    /**
     * @param checker looks at the target again before the replacement
     * @param classifier the meaning of an SFTP failure
     * @param random the source of the unguessable names
     * @param clock the one source of time: when a replacement was confirmed
     * @param metadataReplacers platform-specific atomic replacers that preserve target-native security metadata
     */
    public AtomicReplacer(RemotePathChecker checker, SftpFailureClassifier classifier, SecureRandom random, Clock clock,
                          List<MetadataPreservingReplacer> metadataReplacers) {
        this.checker = Objects.requireNonNull(checker, "checker");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.random = Objects.requireNonNull(random, "random");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.metadataReplacers = List.copyOf(Objects.requireNonNull(metadataReplacers, "metadataReplacers"));
    }

    /** The name of a new temporary file: {@code .opermand-<48 hex characters>.part}. */
    public String newTempName() {
        return TEMP_PREFIX + randomHex() + TEMP_SUFFIX;
    }

    /** What the replacement did to the target, never an exception. */
    UploadResult replace(ReplaceJob job) {
        Objects.requireNonNull(job, "job");
        PathInspection now = checker.inspect(job.client(), job.location());
        if (now instanceof PathInspection.Lost) {
            return new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE);
        }
        if (now instanceof PathInspection.Refused(TransferErrorCode code, FileDiagnostic diagnostic)) {
            return refuse(job, code, diagnostic);
        }
        if (!unchanged(job.original(), now)) {
            // A file that appeared while the upload ran, where none may be replaced, is the same refusal as one that was there at the start (a second writer lost the race).
            boolean appeared = job.original() instanceof PathInspection.Absent && now instanceof PathInspection.Present && job.overwrite() == OverwriteMode.FAIL_IF_EXISTS;
            return refuse(job, appeared ? TransferErrorCode.DESTINATION_EXISTS : TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None());
        }
        boolean replacing = job.original() instanceof PathInspection.Present && job.overwrite() == OverwriteMode.REPLACE;
        if (!replacing) {
            return noClobberRename(job);
        }
        MetadataPreservingReplacer metadataReplacer = findMetadataReplacer(job);
        if (metadataReplacer != null) {
            return metadataPreservingReplace(job, metadataReplacer);
        }
        return offers(job.client(), PosixRenameExtensionParser.NAME) ? posixRename(job) : backupSwap(job);
    }

    private MetadataPreservingReplacer findMetadataReplacer(ReplaceJob job) {
        if (job.target() == null || job.limits() == null) {
            return null;
        }
        for (MetadataPreservingReplacer candidate : metadataReplacers) {
            if (candidate.applies(job.location().path())) {
                return candidate;
            }
        }
        return null;
    }

    /** Removes a file of the target's directory; a file that is not there counts as removed. */
    CleanupState remove(SftpClient client, String sftpPath) {
        return remove(client, sftpPath, () -> { });
    }

    /** Removes a file of the target's directory, invoking {@code onTransportLost} when transport loss is detected. */
    CleanupState remove(SftpClient client, String sftpPath, Runnable onTransportLost) {
        try {
            client.remove(sftpPath);
            return CleanupState.COMPLETE;
        } catch (IOException e) {
            boolean interrupted = TransferWatch.restoreIfInterrupted(e);
            SftpFailure.Kind kind = classifier.classify(e).kind();
            if (kind == SftpFailure.Kind.TRANSPORT_LOST && !interrupted) {
                onTransportLost.run();
            }
            return kind == SftpFailure.Kind.NOT_FOUND ? CleanupState.COMPLETE : CleanupState.INCOMPLETE;
        }
    }

    /** Whether the server advertised the extension. */
    boolean offers(SftpClient client, String extension) {
        return client.getServerExtensions().containsKey(extension);
    }

    // ---- the ways of putting the file in place ----

    private UploadResult metadataPreservingReplace(ReplaceJob job, MetadataPreservingReplacer metadataReplacer) {
        String backupName = BACKUP_PREFIX + randomHex();
        return switch (metadataReplacer.replace(job.target(), job.location().path(), job.tempName(), backupName, job.limits())) {
            case MetadataPreservingReplacer.Replaced replaced -> afterReplacement(job, replaced.method(), new Backup.Named(backupName));
            case MetadataPreservingReplacer.Refused refused -> refuse(job, refused.code(), refused.diagnostic());
            case MetadataPreservingReplacer.Unconfirmed unconfirmed -> new UploadResult.Unconfirmed(unconfirmed.cause(), CleanupState.INCOMPLETE);
        };
    }

    private UploadResult noClobberRename(ReplaceJob job) {
        try {
            job.client().rename(job.tempPath(), job.location().file());
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return renameFailed(job, e);
        }
        return afterReplacement(job, ReplaceMethod.NO_CLOBBER_RENAME, new Backup.None());
    }

    private UploadResult posixRename(ReplaceJob job) {
        OpenSSHPosixRenameExtension extension = job.client().getExtension(OpenSSHPosixRenameExtension.class);
        try {
            extension.posixRename(job.tempPath(), job.location().file());
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return renameFailed(job, e);
        }
        return afterReplacement(job, ReplaceMethod.POSIX_RENAME, new Backup.None());
    }

    private UploadResult backupSwap(ReplaceJob job) {
        SftpClient client = job.client();
        String backupName = BACKUP_PREFIX + randomHex();
        String backupPath = job.location().sibling(backupName);
        try {
            client.rename(job.location().file(), backupPath);
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return renameFailed(job, e); // the target was not moved: it is unchanged
        }
        try {
            client.rename(job.tempPath(), job.location().file());
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return switch (classifier.verdict(e, SftpFailureClassifier.Site.OWN_FILE)) {
                case SftpFailureClassifier.Verdict.Refusal refusal -> restoreFromBackup(job, backupName, refusal);
                case SftpFailureClassifier.Verdict.Lost _ -> new UploadResult.Unconfirmed(new UnconfirmedCause.RestoreUnconfirmed(backupName), CleanupState.INCOMPLETE);
            };
        }
        return afterReplacement(job, ReplaceMethod.BACKUP_SWAP, new Backup.Named(backupName));
    }

    // ---- what follows the replacement ----

    private UploadResult afterReplacement(ReplaceJob job, ReplaceMethod method, Backup backup) {
        Confirmation confirmation = confirm(job);
        return switch (confirmation) {
            case Confirmation.Lost _ -> new UploadResult.Unconfirmed(unconfirmedTransport(backup), CleanupState.INCOMPLETE);
            case Confirmation.Failed failed -> undo(job, backup, new SftpFailureClassifier.Verdict.Refusal(failed.code(), failed.diagnostic()));
            case Confirmation.Confirmed confirmed -> finish(job, method, backup, confirmed.durability());
        };
    }

    private UploadResult finish(ReplaceJob job, ReplaceMethod method, Backup backup, Durability durability) {
        return switch (backup) {
            case Backup.None _ -> durability == Durability.FAILED
                ? new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.COMPLETE)
                : new UploadResult.Published(job.expectedSha256(), clock.instant(), method);
            case Backup.Named(String name) -> {
                CleanupState cleanup = remove(job.client(), job.location().sibling(name), job.onTransportLost());
                if (durability == Durability.FAILED) {
                    yield new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), cleanup);
                }
                if (cleanup != CleanupState.COMPLETE) {
                    yield new UploadResult.Unconfirmed(new UnconfirmedCause.CleanupUnconfirmed(name), CleanupState.INCOMPLETE);
                }
                yield new UploadResult.Published(job.expectedSha256(), clock.instant(), method);
            }
        };
    }

    /** The replacement happened and could not be confirmed: put the original back where that is possible, and say whether it is confirmed. */
    private UploadResult undo(ReplaceJob job, Backup backup, SftpFailureClassifier.Verdict.Refusal reason) {
        return switch (backup) {
            case Backup.Named named -> restoreFromBackup(job, named.name(), reason);
            case Backup.None _ -> job.original() instanceof PathInspection.Absent
                ? removeNewFile(job, reason)
                : new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.COMPLETE);
        };
    }

    /** The target did not exist before: its original state comes back by removing the new file, and that is confirmed by looking for it. */
    private UploadResult removeNewFile(ReplaceJob job, SftpFailureClassifier.Verdict.Refusal reason) {
        String name = job.location().file();
        if (remove(job.client(), name, job.onTransportLost()) == CleanupState.COMPLETE && checker.inspect(job.client(), job.location()) instanceof PathInspection.Absent) {
            return new UploadResult.RolledBack(reason.code(), reason.diagnostic(), new RestoreEvidence(clock.instant()));
        }
        return new UploadResult.Unconfirmed(new UnconfirmedCause.DurabilityUnconfirmed(), CleanupState.INCOMPLETE);
    }

    /** Puts the original back from its backup name and reads it back; without that proof the result is unknown, and the backup name is the lead for the owner. */
    private UploadResult restoreFromBackup(ReplaceJob job, String backupName, SftpFailureClassifier.Verdict.Refusal reason) {
        SftpClient client = job.client();
        UnconfirmedCause unconfirmed = new UnconfirmedCause.RestoreUnconfirmed(backupName);
        try {
            try {
                client.remove(job.location().file()); // what the failed replacement left in the target's place, if anything
            } catch (IOException e) {
                TransferWatch.restoreIfInterrupted(e);
                if (classifier.classify(e).kind() != SftpFailure.Kind.NOT_FOUND) {
                    return new UploadResult.Unconfirmed(unconfirmed, CleanupState.INCOMPLETE);
                }
            }
            client.rename(job.location().sibling(backupName), job.location().file());
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return new UploadResult.Unconfirmed(unconfirmed, CleanupState.INCOMPLETE);
        }
        PathInspection back = checker.inspect(client, job.location());
        boolean original = back instanceof PathInspection.Present(LeafState current) && job.original() instanceof PathInspection.Present(LeafState before) && current.equals(before);
        if (!original) {
            return new UploadResult.Unconfirmed(unconfirmed, CleanupState.INCOMPLETE);
        }
        if (remove(client, job.tempPath(), job.onTransportLost()) != CleanupState.COMPLETE) {
            return new UploadResult.Unconfirmed(new UnconfirmedCause.CleanupUnconfirmed(job.tempName()), CleanupState.INCOMPLETE);
        }
        return new UploadResult.RolledBack(reason.code(), reason.diagnostic(), new RestoreEvidence(clock.instant()));
    }

    // ---- reading the replacement back ----

    private Confirmation confirm(ReplaceJob job) {
        SftpClient client = job.client();
        String file = job.location().file();
        try {
            SftpClient.Attributes attributes = client.lstat(file);
            if (FileKind.of(attributes) != FileKind.REGULAR) {
                return new Confirmation.Failed(TransferErrorCode.UNSAFE_PATH, new FileDiagnostic.None());
            }
            if (attributes.getSize() != job.expectedSize()) {
                return new Confirmation.Failed(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None());
            }
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return confirmationFailed(e);
        }
        SftpClient.CloseableHandle handle;
        try {
            handle = client.open(file, EnumSet.of(SftpClient.OpenMode.Read));
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return confirmationFailed(e);
        }
        try {
            if (client.stat(handle).getSize() != job.expectedSize()) {
                return new Confirmation.Failed(TransferErrorCode.FILE_CHANGED, new FileDiagnostic.None());
            }
            return new Confirmation.Confirmed(flush(client, handle));
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            return confirmationFailed(e);
        } finally {
            closeAfterConfirming(handle);
        }
    }

    /**
     * The close of the read handle comes after the answer: a replacement that was read back and confirmed stays confirmed when the handle cannot be closed (defect
     * the close failure used to make the confirmation fail and the undo then took a published file back). The failure is logged with its cause; a handle
     * that stays open goes with the channel.
     */
    private void closeAfterConfirming(SftpClient.CloseableHandle handle) {
        try {
            handle.close();
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            LOG.warn("The handle that read the replacement back could not be closed; the replacement stays confirmed", e);
        }
    }

    private Durability flush(SftpClient client, SftpClient.Handle handle) {
        if (!offers(client, FsyncExtensionParser.NAME)) {
            return Durability.NOT_OFFERED;
        }
        try {
            client.getExtension(OpenSSHFsyncExtension.class).fsync(handle);
            return Durability.FLUSHED;
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            LOG.debug("The flush of the replaced file failed", e);
            return Durability.FAILED;
        }
    }

    private Confirmation confirmationFailed(IOException cause) {
        return switch (classifier.verdict(cause, SftpFailureClassifier.Site.TARGET_FILE)) {
            case SftpFailureClassifier.Verdict.Refusal refusal -> new Confirmation.Failed(refusal.code(), refusal.diagnostic());
            case SftpFailureClassifier.Verdict.Lost _ -> new Confirmation.Lost();
        };
    }

    // ---- shared parts ----

    private UploadResult renameFailed(ReplaceJob job, IOException cause) {
        SftpFailure failure = classifier.classify(cause);
        if (failure.kind() == SftpFailure.Kind.TRANSPORT_LOST) {
            return new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE);
        }
        boolean refusedByExistingFile = failure.kind() == SftpFailure.Kind.ALREADY_EXISTS || failure.kind() == SftpFailure.Kind.PLAIN_FAILURE;
        if (refusedByExistingFile) {
            boolean exists;
            try {
                exists = targetExists(job);
            } catch (IOException probeFailure) {
                TransferWatch.restoreIfInterrupted(probeFailure);
                return switch (classifier.verdict(probeFailure, SftpFailureClassifier.Site.TARGET_FILE)) {
                    case SftpFailureClassifier.Verdict.Refusal refusal -> refuse(job, refusal.code(), refusal.diagnostic());
                    case SftpFailureClassifier.Verdict.Lost _ -> new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE);
                };
            }
            if (exists) {
                // Where the transfer wanted no replacement the server did what was asked; where it did, a file appeared that was not there a moment ago.
                return refuse(job, job.overwrite() == OverwriteMode.FAIL_IF_EXISTS ? TransferErrorCode.DESTINATION_EXISTS : TransferErrorCode.FILE_CHANGED,
                    new FileDiagnostic.SftpStatus(failure.status()));
            }
        }
        return switch (classifier.verdict(failure, SftpFailureClassifier.Site.OWN_FILE)) {
            case SftpFailureClassifier.Verdict.Refusal refusal -> refuse(job, refusal.code(), refusal.diagnostic());
            case SftpFailureClassifier.Verdict.Lost _ -> new UploadResult.Unconfirmed(new UnconfirmedCause.TransportLost(), CleanupState.INCOMPLETE);
        };
    }

    private boolean targetExists(ReplaceJob job) throws IOException {
        try {
            job.client().lstat(job.location().file());
            return true;
        } catch (IOException e) {
            TransferWatch.restoreIfInterrupted(e);
            if (e instanceof SftpException sftp
                && (sftp.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE || sftp.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH)) {
                LOG.debug("lstat probe while diagnosing rename failure confirmed target does not exist", e);
                return false;
            }
            throw e;
        }
    }

    /** The target is unchanged: remove the temporary file and report the refusal, or report that the file could not be removed. */
    private UploadResult refuse(ReplaceJob job, TransferErrorCode code, FileDiagnostic diagnostic) {
        if (remove(job.client(), job.tempPath(), job.onTransportLost()) == CleanupState.COMPLETE) {
            return new UploadResult.Refused(code, diagnostic, CleanupState.COMPLETE);
        }
        return new UploadResult.Unconfirmed(new UnconfirmedCause.CleanupUnconfirmed(job.tempName()), CleanupState.INCOMPLETE);
    }

    private boolean unchanged(PathInspection before, PathInspection now) {
        return switch (before) {
            case PathInspection.Absent _ -> now instanceof PathInspection.Absent;
            case PathInspection.Present(LeafState state) -> now instanceof PathInspection.Present(LeafState current) && state.equals(current);
            case PathInspection.Refused _, PathInspection.Lost _ -> false;
        };
    }

    private UnconfirmedCause unconfirmedTransport(Backup backup) {
        return switch (backup) {
            case Backup.None _ -> new UnconfirmedCause.TransportLost();
            case Backup.Named named -> new UnconfirmedCause.RestoreUnconfirmed(named.name());
        };
    }

    private String randomHex() {
        byte[] bytes = new byte[NAME_BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** Whether the original is kept under a backup name until the new file is confirmed. */
    private sealed interface Backup permits Backup.None, Backup.Named {
        record None() implements Backup {
        }

        record Named(String name) implements Backup {
        }
    }

    /** What reading the replacement back showed. */
    private sealed interface Confirmation permits Confirmation.Confirmed, Confirmation.Failed, Confirmation.Lost {
        record Confirmed(Durability durability) implements Confirmation {
        }

        record Failed(TransferErrorCode code, FileDiagnostic diagnostic) implements Confirmation {
        }

        record Lost() implements Confirmation {
        }
    }

    /** What became of the flush of the new file. */
    private enum Durability {
        /** The server does not offer {@code fsync@openssh.com}: nothing was tried. */
        NOT_OFFERED,
        FLUSHED,
        /** The flush was tried and failed. */
        FAILED
    }
}
