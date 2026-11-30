package io.github.jaeseongs95.opermand.server.secret;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretProvider;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;

/**
 * Resolves {@code secret://file/<name>} references from {@code BRIDGE_SECRET_STORE_DIR} (stage 4 design A.2, S4-RK-04).
 * Rejects path traversal, symbolic links, non-regular files, missing files, and empty content without leaking secret values.
 */
public class LocalFileSecretStore implements SecretProvider {

    public static final String SCHEME = "file";

    private final Path storeDir;

    public LocalFileSecretStore(Path storeDir) {
        this.storeDir = storeDir;
    }

    @Override
    public String provider() {
        return SCHEME;
    }

    @Override
    public SecretValue resolve(SecretReference reference) {
        Objects.requireNonNull(reference, "reference");
        if (!SCHEME.equals(reference.provider())) {
            throw new SecretResolutionException(reference, "Expected provider '" + SCHEME + "'");
        }
        if (storeDir == null) {
            throw new SecretResolutionException(reference, "BRIDGE_SECRET_STORE_DIR is not configured");
        }
        String name = reference.name();
        if (name.contains("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new SecretResolutionException(reference, "Secret name must not contain path separators or traversal segments");
        }
        if (Files.isSymbolicLink(storeDir) || !Files.isDirectory(storeDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretResolutionException(reference, "Secret store directory does not exist or is not a regular directory");
        }
        Path root;
        try {
            root = storeDir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Unable to inspect secret store directory (" + ex.getClass().getSimpleName() + ")", ex);
        }

        Path candidate = root.resolve(name).normalize();
        if (!candidate.startsWith(root) || !Objects.equals(candidate.getParent(), root)) {
            throw new SecretResolutionException(reference, "Resolved secret path escapes secret store directory");
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretResolutionException(reference, "Secret file not found");
        }
        if (Files.isSymbolicLink(candidate)) {
            throw new SecretResolutionException(reference, "Symbolic links are not permitted in the secret store");
        }
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretResolutionException(reference, "Secret entry is not a regular file");
        }

        String raw;
        try {
            raw = Files.readString(candidate, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new SecretResolutionException(reference, "Failed to read secret file (" + ex.getClass().getSimpleName() + ")", ex);
        }
        String stripped = stripTrailingLineEnding(raw);
        if (stripped.isEmpty()) {
            throw new SecretResolutionException(reference, "Secret file is empty");
        }
        return SecretValue.of(stripped);
    }

    private static String stripTrailingLineEnding(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return text.substring(0, end);
    }
}
