package io.github.jaeseongs95.opermand.app.storage;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/** Shared parent-directory traversal for private storage creation. */
final class PrivateStorageFolders {

    private PrivateStorageFolders() {
    }

    static Deque<Path> missingDirectories(Path folder) {
        Deque<Path> missing = new ArrayDeque<>();
        for (Path path = folder.toAbsolutePath().normalize(); path != null && !Files.exists(path, LinkOption.NOFOLLOW_LINKS); path = path.getParent()) {
            missing.push(path);
        }
        return missing;
    }
}
