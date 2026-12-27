package io.github.jaeseongs95.opermand.ssh.sftp;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.util.Objects;

/**
 * Where the SFTP server program of a POSIX target is: an absolute path of the target, as the administrator configured it or as a distribution's package puts it. The path
 * becomes a word of the command {@code sudo -n <path>} (always written through {@link ShellWord}), so the type refuses what is no path of a POSIX target: a path that is
 * not absolute, one with a hidden or control character (a command line has no line break, NUL, or formatting override), and one longer than 512 characters.
 *
 * @param value the path
 */
public record SftpServerPath(String value) {

    private static final int MAX_LENGTH = 512;

    public SftpServerPath {
        Objects.requireNonNull(value, "value");
        if (!value.startsWith("/") || value.length() > MAX_LENGTH || Utf8Text.hasInvalidOrHiddenCharacters(value)) {
            throw new IllegalArgumentException("The SFTP server program of a target is an absolute path of at most " + MAX_LENGTH + " characters without hidden or control characters");
        }
    }
}
