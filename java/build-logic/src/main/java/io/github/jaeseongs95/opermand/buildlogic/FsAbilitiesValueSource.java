package io.github.jaeseongs95.opermand.buildlogic;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.gradle.api.GradleException;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.provider.ValueSource;
import org.gradle.api.provider.ValueSourceParameters;

/**
 * Detects filesystem capabilities through a {@link ValueSource} so Configuration Cache stores the
 * result instead of re-probing on every configuration. Any ability explicitly requested via
 * {@code -Pportal.test.require} is never excluded, so a runner lacking a required ability fails the test.
 */
public abstract class FsAbilitiesValueSource implements ValueSource<Set<String>, FsAbilitiesValueSource.Params> {

    public interface Params extends ValueSourceParameters {
        Property<String> getProbeBasePath();

        SetProperty<String> getRequiredAbilities();
    }

    @Override
    public Set<String> obtain() {
        Set<String> required = getParameters().getRequiredAbilities().get();
        Set<String> tags = new LinkedHashSet<>();
        Path probeBase = Path.of(getParameters().getProbeBasePath().get());
        boolean supportsPosix;
        boolean supportsAcl;
        boolean supportsLinks;
        boolean supportsAclDeleteBlocked = false;
        try {
            Files.createDirectories(probeBase);
            FileStore store = Files.getFileStore(probeBase);
            supportsPosix = store.supportsFileAttributeView("posix");
            supportsAcl = store.supportsFileAttributeView("acl");
            Path probeDir = Files.createTempDirectory(probeBase, "fs-probe-");
            try {
                supportsLinks = probeSymlink(probeDir);
                if (supportsAcl) {
                    supportsAclDeleteBlocked = probeAclDeleteBlocked(probeDir);
                }
            } finally {
                deleteProbeDirectory(probeDir);
            }
        } catch (IOException ex) {
            throw new GradleException("Failed to probe filesystem abilities under " + probeBase, ex);
        }
        boolean supportsWindowsNtfs = supportsAcl && !supportsPosix;
        if (!supportsPosix && !required.contains("posix")) {
            tags.add("fs-posix");
        }
        if (!supportsAcl && !required.contains("acl")) {
            tags.add("fs-acl");
        }
        if (!supportsLinks && !required.contains("links")) {
            tags.add("fs-links");
        }
        if (!supportsAclDeleteBlocked) {
            tags.add("fs-acl-delete-blocked");
        }
        if (!supportsWindowsNtfs && !required.contains("acl")) {
            tags.add("windows-only");
        }
        return Set.copyOf(tags);
    }

    private static boolean probeSymlink(Path probeDir) throws IOException {
        Path target = probeDir.resolve("t");
        Path link = probeDir.resolve("l");
        Files.writeString(target, "x");
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            return false;
        }
    }

    private static boolean probeAclDeleteBlocked(Path probeDir) throws IOException {
        Path aclDir = Files.createDirectory(probeDir.resolve("acl"));
        AclFileAttributeView view = Files.getFileAttributeView(aclDir, AclFileAttributeView.class);
        if (view == null) {
            return false;
        }
        UserPrincipal owner = view.getOwner();
        EnumSet<AclEntryPermission> withoutDelete = EnumSet.complementOf(
            EnumSet.of(AclEntryPermission.DELETE, AclEntryPermission.DELETE_CHILD)
        );
        view.setAcl(List.of(
            AclEntry.newBuilder()
                .setType(AclEntryType.ALLOW)
                .setPrincipal(owner)
                .setPermissions(withoutDelete)
                .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                .build()
        ));
        Path probe = Files.createFile(aclDir.resolve("p"));
        try {
            Files.delete(probe);
            return false;
        } catch (AccessDeniedException ex) {
            return true;
        } finally {
            view.setAcl(List.of(
                AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                    .build()
            ));
            Files.deleteIfExists(probe);
        }
    }

    private static void deleteProbeDirectory(Path probeDir) {
        if (!Files.exists(probeDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(probeDir)) {
            List<Path> entries = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path entry : entries) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException ex) {
            throw new GradleException("Failed to remove filesystem probe directory: " + probeDir, ex);
        }
        if (Files.exists(probeDir)) {
            throw new GradleException("Failed to remove filesystem probe directory: " + probeDir);
        }
    }
}
