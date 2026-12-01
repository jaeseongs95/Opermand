package io.github.jaeseongs95.opermand.server.assembly;

import java.nio.file.Path;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;

/**
 * What the file stores need to know from the installation: the folders of the artifact bytes, command output bytes, encrypted operation-body attachments, attachment
 * keyring, optional explicit keyring file override, the limits of the artifact store and how long an artifact that nobody used stays.
 * Audit records are persisted in the append-only {@code audit_record} database table (V9), not a JSONL file.
 *
 * @param artifactsFolder the folder of the artifact payload files
 * @param outputsFolder the folder of the command output files
 * @param attachmentsFolder the folder of the encrypted operation-body attachments
 * @param keyringFolder the folder of the attachment encryption keyring
 * @param keyFile optional explicit path to the keyring file (nullable; when null, {@code <keyringFolder>/attachment.keys})
 * @param artifactLimits the budget, the per-file limit, the chunk size and the disk margin of the artifact store
 * @param stagingTimes how long an unsubmitted upload and a ready download stay
 */
public record StorageSettings(Path artifactsFolder, Path outputsFolder, Path attachmentsFolder, Path keyringFolder, Path keyFile,
                              ArtifactLimits artifactLimits, StagingTimes stagingTimes) {

    public StorageSettings {
        Objects.requireNonNull(artifactsFolder, "artifactsFolder");
        Objects.requireNonNull(outputsFolder, "outputsFolder");
        Objects.requireNonNull(attachmentsFolder, "attachmentsFolder");
        Objects.requireNonNull(keyringFolder, "keyringFolder");
        Objects.requireNonNull(artifactLimits, "artifactLimits");
        Objects.requireNonNull(stagingTimes, "stagingTimes");
    }

    /** Convenience constructor deriving sibling {@code attachments} and {@code keyring} folders alongside {@code artifactsFolder}. */
    public StorageSettings(Path artifactsFolder, Path outputsFolder, ArtifactLimits artifactLimits, StagingTimes stagingTimes) {
        this(artifactsFolder, outputsFolder, deriveSibling(artifactsFolder, "attachments"), deriveSibling(artifactsFolder, "keyring"), null,
            artifactLimits, stagingTimes);
    }

    /** Builds standard installation storage folders under {@code BRIDGE_DATA_DIR}. */
    public static StorageSettings underDataDir(Path dataDir, ArtifactLimits artifactLimits, StagingTimes stagingTimes) {
        Objects.requireNonNull(dataDir, "dataDir");
        Path root = dataDir.toAbsolutePath().normalize();
        return new StorageSettings(
            root.resolve("artifacts"),
            root.resolve("outputs"),
            root.resolve("attachments"),
            root.resolve("keyring"),
            null,
            artifactLimits,
            stagingTimes
        );
    }

    private static Path deriveSibling(Path artifactsFolder, String name) {
        Objects.requireNonNull(artifactsFolder, "artifactsFolder");
        Path parent = artifactsFolder.toAbsolutePath().getParent();
        return parent != null ? parent.resolve(name) : artifactsFolder.resolve(name);
    }
}
