package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Registers and removes per-user OS autostart definitions for the PC client:
 * Windows HKCU {@code Run} registry entries bounded to {@value #WINDOWS_RUN_COMMAND_MAX_CHARS} characters
 * and Linux {@code systemd --user} service units targeting {@code default.target}.
 */
public final class ClientAutostartManager {

    public static final int WINDOWS_RUN_COMMAND_MAX_CHARS = 260;
    public static final String WINDOWS_RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";

    private final CommandRunner runner;
    private final SafeFilesystem fs = new SafeFilesystem();
    private final String systemRoot;

    public ClientAutostartManager(CommandRunner runner) {
        this(runner, null);
    }

    public ClientAutostartManager(CommandRunner runner, String systemRoot) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.systemRoot = systemRoot;
    }

    /** Formats a quoted command line for HKCU {@code Run} and enforces the 260-character cap. */
    public String buildWindowsRunCommand(AutostartConfig config) {
        Objects.requireNonNull(config, "config");
        StringBuilder sb = new StringBuilder();
        sb.append(quoteToken(config.executablePath().toString()));
        for (String arg : config.arguments()) {
            sb.append(' ').append(quoteToken(arg));
        }
        String command = sb.toString();
        if (command.length() > WINDOWS_RUN_COMMAND_MAX_CHARS) {
            throw new IllegalArgumentException(
                "Windows HKCU Run command length (" + command.length() + ") exceeds " + WINDOWS_RUN_COMMAND_MAX_CHARS + " characters"
            );
        }
        return command;
    }

    /** Renders the Linux {@code systemd --user} unit targeting {@code WantedBy=default.target}. */
    public String renderSystemdUserUnit(AutostartConfig config) {
        Objects.requireNonNull(config, "config");
        List<String> tokens = new ArrayList<>();
        tokens.add(quoteSystemdToken(config.executablePath().toString()));
        for (String arg : config.arguments()) {
            tokens.add(quoteSystemdToken(arg));
        }
        return """
            [Unit]
            Description=Opermand client completion watcher (%s)
            After=network-online.target

            [Service]
            Type=simple
            WorkingDirectory=%s
            ExecStart=%s
            Restart=on-failure
            RestartSec=5
            NoNewPrivileges=yes

            [Install]
            WantedBy=default.target
            """.formatted(
            config.entryName(),
            formatSystemdWorkingDirectory(config.workingDirectory()),
            String.join(" ", tokens)
        );
    }

    /** Computes the user unit path {@code <home>/.config/systemd/user/<entryName>.service}. */
    public Path systemdUserUnitPath(AutostartConfig config) {
        Objects.requireNonNull(config, "config");
        return config.userHomeDir().resolve(".config").resolve("systemd").resolve("user").resolve(config.entryName() + ".service");
    }

    /** Registers autostart for {@code platform} and returns the created command line or unit path. */
    public Registration register(ClientPlatform platform, AutostartConfig config) {
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(config, "config");
        return switch (platform) {
            case WINDOWS -> registerWindows(config);
            case LINUX -> registerLinux(config);
        };
    }

    /** Unregisters autostart for {@code platform}. */
    public void unregister(ClientPlatform platform, AutostartConfig config) {
        Objects.requireNonNull(platform, "platform");
        Objects.requireNonNull(config, "config");
        switch (platform) {
            case WINDOWS -> runChecked(List.of(resolveWindowsRegExe(), "delete", WINDOWS_RUN_KEY, "/v", config.entryName(), "/f"));
            case LINUX -> unregisterLinux(config);
        }
    }

    private Registration registerWindows(AutostartConfig config) {
        String command = buildWindowsRunCommand(config);
        runChecked(List.of(resolveWindowsRegExe(), "add", WINDOWS_RUN_KEY, "/v", config.entryName(), "/t", "REG_SZ", "/d", command, "/f"));
        return new Registration(ClientPlatform.WINDOWS, WINDOWS_RUN_KEY + "\\" + config.entryName(), command);
    }

    String resolveWindowsRegExe() {
        String root = systemRoot != null && !systemRoot.isBlank() ? systemRoot : "C:\\Windows";
        if (hasControlChars(root)) {
            throw new IllegalArgumentException("SystemRoot contains control characters");
        }
        int firstCp = root.codePointAt(0);
        int lastCpRoot = Character.codePointBefore(root, root.length());
        if (isSpaceLike(firstCp) || isSpaceLike(lastCpRoot)) {
            throw new IllegalArgumentException("SystemRoot must not have leading or trailing whitespace");
        }
        String normalized = root.replace('/', '\\');
        while (normalized.endsWith("\\") && normalized.length() > 3) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.startsWith("\\\\") || normalized.contains("..\\") || normalized.contains("\\..") || normalized.equals("..")) {
            throw new IllegalArgumentException("SystemRoot must not be a UNC or relative traversal path");
        }
        if (normalized.length() < 3 || !SafeFilesystem.isAsciiLetter(normalized.charAt(0)) || normalized.charAt(1) != ':' || normalized.charAt(2) != '\\') {
            throw new IllegalArgumentException("SystemRoot must be a rooted Windows path");
        }
        fs.validatePathSyntax(normalized);
        if (normalized.length() > 3) {
            for (String segment : normalized.substring(3).split("\\\\", -1)) {
                if (segment.isEmpty()) {
                    continue;
                }
                int lastCp = Character.codePointBefore(segment, segment.length());
                if (lastCp == '.' || Character.isWhitespace(lastCp) || Character.isSpaceChar(lastCp)) {
                    throw new IllegalArgumentException("SystemRoot segment must not end with a dot or whitespace");
                }
            }
        }
        if (normalized.length() == 3) {
            return normalized + "System32\\reg.exe";
        }
        return normalized + "\\System32\\reg.exe";
    }

    private Registration registerLinux(AutostartConfig config) {
        Path unitPath = systemdUserUnitPath(config);
        String unitContent = renderSystemdUserUnit(config);
        try {
            fs.writeAtomicFsync(unitPath, unitContent);
        } catch (UncheckedIOException ex) {
            IOException cause = ex.getCause() != null ? ex.getCause() : new IOException(ex);
            throw new UncheckedIOException("Failed writing systemd --user unit: " + unitPath, cause);
        }
        runChecked(List.of("systemctl", "--user", "daemon-reload"));
        runChecked(List.of("systemctl", "--user", "enable", "--now", "--", config.entryName() + ".service"));
        return new Registration(ClientPlatform.LINUX, unitPath.toString(), unitContent);
    }

    private void unregisterLinux(AutostartConfig config) {
        Path unitPath = systemdUserUnitPath(config);
        fs.validateSafePath(unitPath);
        fs.rejectReparsePoint(unitPath, false);
        runChecked(List.of("systemctl", "--user", "disable", "--now", "--", config.entryName() + ".service"));
        fs.validateSafePath(unitPath);
        fs.rejectReparsePoint(unitPath, false);
        try {
            Files.deleteIfExists(unitPath);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed deleting systemd --user unit: " + unitPath, ex);
        }
        runChecked(List.of("systemctl", "--user", "daemon-reload"));
    }

    private void runChecked(List<String> command) {
        CommandRunner.CommandResult result = runner.run(command);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("Command failed with exit code " + result.exitCode() + ": " + String.join(" ", command));
        }
    }

    static String formatSystemdWorkingDirectory(Path workingDirectory) {
        String raw = Objects.requireNonNull(workingDirectory, "workingDirectory").toString();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Systemd WorkingDirectory must not be empty");
        }
        if (isSpaceLike(raw.codePointAt(0)) || isSpaceLike(Character.codePointBefore(raw, raw.length()))) {
            throw new IllegalArgumentException("Systemd WorkingDirectory must not have leading or trailing whitespace");
        }
        char first = raw.charAt(0);
        if (first == '-' || first == '~' || first == '+' || first == '@' || first == ':' || first == '!') {
            throw new IllegalArgumentException("Systemd WorkingDirectory must not start with systemd prefix characters");
        }
        if (raw.endsWith("\\")) {
            throw new IllegalArgumentException("Systemd WorkingDirectory must not end with a backslash");
        }
        if (raw.indexOf('"') >= 0) {
            throw new IllegalArgumentException("Systemd WorkingDirectory must not contain double quotes");
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (isUnsafeControlOrFormatChar(ch)) {
                throw new IllegalArgumentException("Systemd WorkingDirectory must not contain control characters");
            }
            if (ch == '%') {
                sb.append("%%");
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String quoteToken(String value) {
        if (value.contains("\"") || hasControlChars(value)) {
            throw new IllegalArgumentException("Autostart token must not contain embedded double quotes or control characters");
        }
        if (value.isEmpty()) {
            return "\"\"";
        }
        if (value.indexOf(' ') >= 0 || value.indexOf('\t') >= 0) {
            int trailingBackslashes = 0;
            for (int i = value.length() - 1; i >= 0 && value.charAt(i) == '\\'; i--) {
                trailingBackslashes++;
            }
            return "\"" + value + "\\".repeat(trailingBackslashes) + "\"";
        }
        return value;
    }

    private static String quoteSystemdToken(String value) {
        if (value.contains("\"") || hasControlChars(value)) {
            throw new IllegalArgumentException("Systemd unit token must not contain embedded double quotes or control characters");
        }
        if (value.isEmpty()) {
            return "\"\"";
        }
        StringBuilder escaped = new StringBuilder(value.length());
        char first = value.charAt(0);
        boolean needsQuotes = first == '+' || first == '@' || first == ':' || first == '!' || first == '-';
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '\\' -> {
                    escaped.append("\\\\");
                    needsQuotes = true;
                }
                case '$' -> {
                    escaped.append("$$");
                    needsQuotes = true;
                }
                case '\'' -> {
                    escaped.append("\\'");
                    needsQuotes = true;
                }
                case ';' -> {
                    escaped.append(';');
                    needsQuotes = true;
                }
                case '%' -> {
                    escaped.append("%%");
                    needsQuotes = true;
                }
                case ' ', '\t' -> {
                    escaped.append(ch);
                    needsQuotes = true;
                }
                default -> escaped.append(ch);
            }
        }
        return needsQuotes ? "\"" + escaped + "\"" : escaped.toString();
    }

    private static boolean hasControlChars(String text) {
        return text.codePoints().anyMatch(ClientAutostartManager::isUnsafeControlOrFormatCodePoint);
    }

    private static boolean isUnsafeControlOrFormatChar(char ch) {
        return isUnsafeControlOrFormatCodePoint(ch);
    }

    private static boolean isUnsafeControlOrFormatCodePoint(int cp) {
        int type = Character.getType(cp);
        return Character.isISOControl(cp)
            || type == Character.FORMAT
            || type == Character.LINE_SEPARATOR
            || type == Character.PARAGRAPH_SEPARATOR;
    }

    private static boolean isSpaceLike(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == '\ufeff';
    }

    public record Registration(ClientPlatform platform, String location, String definition) {
    }
}
