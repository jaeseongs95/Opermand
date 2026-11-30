package io.github.jaeseongs95.opermand.client.autostart;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Immutable configuration describing the client binary/script entry to register for OS autostart or resident launch. */
public record AutostartConfig(
    String entryName,
    Path executablePath,
    List<String> arguments,
    Path userHomeDir,
    Path workingDirectory
) {

    private static final Pattern ENTRY_NAME_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    public AutostartConfig {
        Objects.requireNonNull(entryName, "entryName");
        Objects.requireNonNull(executablePath, "executablePath");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(userHomeDir, "userHomeDir");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        if (!ENTRY_NAME_PATTERN.matcher(entryName).matches() || entryName.contains("..")) {
            throw new IllegalArgumentException("Invalid autostart entry name");
        }
        if (!executablePath.isAbsolute()) {
            throw new IllegalArgumentException("executablePath must be absolute");
        }
        if (!userHomeDir.isAbsolute() || !workingDirectory.isAbsolute()) {
            throw new IllegalArgumentException("userHomeDir and workingDirectory must be absolute");
        }
        arguments = List.copyOf(arguments);
        for (String arg : arguments) {
            if (arg == null || arg.indexOf('\n') >= 0 || arg.indexOf('\r') >= 0 || arg.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Autostart arguments must not contain null or line breaks");
            }
        }
    }
}
