package io.github.jaeseongs95.opermand.client.autostart;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Registers and removes per-user OS autostart definitions for the PC client:
 * Windows HKCU {@code Run} registry entries bounded to {@value #WINDOWS_RUN_COMMAND_MAX_CHARS} characters (S4-IN-04)
 * and Linux {@code systemd --user} service units targeting {@code default.target} (S4-IN-05).
 */
public final class ClientAutostartManager {

    public static final int WINDOWS_RUN_COMMAND_MAX_CHARS = 260;
    public static final String WINDOWS_RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";

    private final CommandRunner runner;

    public ClientAutostartManager(CommandRunner runner) {
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /** Formats a quoted command line for HKCU {@code Run} and enforces the 260-character cap (S4-IN-04). */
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

    /** Renders the Linux {@code systemd --user} unit targeting {@code WantedBy=default.target} (S4-IN-05). */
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
            quoteSystemdToken(config.workingDirectory().toString()),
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
            case WINDOWS -> runChecked(List.of("reg.exe", "delete", WINDOWS_RUN_KEY, "/v", config.entryName(), "/f"));
            case LINUX -> unregisterLinux(config);
        }
    }

    private Registration registerWindows(AutostartConfig config) {
        String command = buildWindowsRunCommand(config);
        runChecked(List.of("reg.exe", "add", WINDOWS_RUN_KEY, "/v", config.entryName(), "/t", "REG_SZ", "/d", command, "/f"));
        return new Registration(ClientPlatform.WINDOWS, WINDOWS_RUN_KEY + "\\" + config.entryName(), command);
    }

    private Registration registerLinux(AutostartConfig config) {
        Path unitPath = systemdUserUnitPath(config);
        String unitContent = renderSystemdUserUnit(config);
        try {
            Files.createDirectories(unitPath.getParent());
            Path temp = unitPath.resolveSibling(unitPath.getFileName() + ".tmp");
            Files.writeString(temp, unitContent, StandardCharsets.UTF_8);
            Files.move(temp, unitPath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing systemd --user unit: " + unitPath, ex);
        }
        runChecked(List.of("systemctl", "--user", "daemon-reload"));
        runChecked(List.of("systemctl", "--user", "enable", "--now", config.entryName() + ".service"));
        return new Registration(ClientPlatform.LINUX, unitPath.toString(), unitContent);
    }

    private void unregisterLinux(AutostartConfig config) {
        Path unitPath = systemdUserUnitPath(config);
        runChecked(List.of("systemctl", "--user", "disable", "--now", config.entryName() + ".service"));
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

    private static String quoteToken(String value) {
        if (value.contains("\"")) {
            throw new IllegalArgumentException("Autostart token must not contain embedded double quotes");
        }
        return value.indexOf(' ') >= 0 ? "\"" + value + "\"" : value;
    }

    private static String quoteSystemdToken(String value) {
        if (value.contains("\"")) {
            throw new IllegalArgumentException("Systemd unit token must not contain embedded double quotes");
        }
        return value.indexOf(' ') >= 0 || value.indexOf('%') >= 0 ? "\"" + value.replace("%", "%%") + "\"" : value;
    }

    public record Registration(ClientPlatform platform, String location, String definition) {
    }
}
