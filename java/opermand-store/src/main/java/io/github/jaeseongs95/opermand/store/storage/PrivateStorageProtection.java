package io.github.jaeseongs95.opermand.store.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;


import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.app.storage.ProtectionCheck;
import io.github.jaeseongs95.opermand.app.storage.StorageArea;
import io.github.jaeseongs95.opermand.app.storage.StorageProtection;
import io.github.jaeseongs95.opermand.app.storage.UnsafeStorageException;
import io.github.jaeseongs95.opermand.store.StorageRoots;

/**
 * {@link StorageProtection} over {@link PrivateStorages}: every storage folder and all of its existing ancestors must be real
 * local directories (never symbolic links, NTFS junctions, or UNC/device paths). Missing folders are created private to their
 * owner segment-by-segment after pre-validating every area so a linked {@code BRIDGE_DATA_DIR} is rejected with zero side effects.
 * Existing real directories are accepted as they are. Nothing is thrown: a guard that fails returns {@link ProtectionCheck.Unprotected}.
 */
public class PrivateStorageProtection implements StorageProtection {

    private final StorageRoots roots;
    private final PrivateStorages storages;
    private final PrivateFileVault vault;

    public PrivateStorageProtection(StorageRoots roots, PrivateStorages storages) {
        this.roots = roots;
        this.storages = storages;
        this.vault = new PrivateFileVault(storages);
    }

    @Override
    public ProtectionCheck check() {
        for (StorageArea area : StorageArea.values()) {
            try {
                PrivateFileVault.requireNoLinkOrReparseInChain(folderOf(area));
            } catch (IOException | UnsafeStorageException e) {
                return new ProtectionCheck.Unprotected(area, e);
            }
        }
        for (StorageArea area : StorageArea.values()) {
            try {
                requireUsable(folderOf(area));
            } catch (IOException | UnsafeStorageException e) {
                return new ProtectionCheck.Unprotected(area, e);
            }
        }
        return new ProtectionCheck.Protected();
    }

    private Path folderOf(StorageArea area) {
        return switch (area) {
            case ARTIFACTS -> roots.artifacts();
            case OUTPUTS -> roots.outputs();
            case ATTACHMENTS -> roots.attachments();
            case KEYRING -> roots.keyring();
        };
    }

    private void requireUsable(Path folder) throws IOException {
        Path safeFolder = PrivateFileVault.validateNoLinkOrReparseInChain(folder);
        if (Files.exists(safeFolder, LinkOption.NOFOLLOW_LINKS)) {
            storages.requireFolder(safeFolder);
            vault.requireDirectoryNonLink(safeFolder);
            return;
        }
        vault.ensureDirectory(safeFolder);
    }
}
