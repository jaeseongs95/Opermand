package io.github.jaeseongs95.opermand.client.autostart;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/** Immutable configuration describing the client binary/script entry to register for OS autostart or resident launch. */
public record AutostartConfig(
    String entryName,
    Path executablePath,
    List<String> arguments,
    Path userHomeDir,
    Path workingDirectory
) {

    private static final Pattern ENTRY_NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final SafeFilesystem SAFE_FS = new SafeFilesystem();

    public AutostartConfig {
        Objects.requireNonNull(entryName, "entryName");
        Objects.requireNonNull(executablePath, "executablePath");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(userHomeDir, "userHomeDir");
        Objects.requireNonNull(workingDirectory, "workingDirectory");
        if (!ENTRY_NAME_PATTERN.matcher(entryName).matches() || entryName.contains("..")) {
            throw new IllegalArgumentException("Invalid autostart entry name");
        }
        SAFE_FS.validatePathSyntax(executablePath);
        SAFE_FS.rejectForbiddenScriptExtension(executablePath);
        SAFE_FS.validatePathSyntax(userHomeDir);
        SAFE_FS.validatePathSyntax(workingDirectory);
        if (!executablePath.isAbsolute()) {
            throw new IllegalArgumentException("executablePath must be absolute");
        }
        if (!userHomeDir.isAbsolute() || !workingDirectory.isAbsolute()) {
            throw new IllegalArgumentException("userHomeDir and workingDirectory must be absolute");
        }
        requireNoControlChars(executablePath.toString(), "executablePath");
        requireNoControlChars(userHomeDir.toString(), "userHomeDir");
        requireNoControlChars(workingDirectory.toString(), "workingDirectory");
        arguments = List.copyOf(arguments);
        for (String arg : arguments) {
            requireNoControlChars(arg, "arguments");
        }
    }

    private static void requireNoControlChars(String value, String fieldName) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            int type = Character.getType(c);
            if (Character.isISOControl(c)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR) {
                throw new IllegalArgumentException("Autostart " + fieldName + " must not contain control characters");
            }
        }
    }
}
