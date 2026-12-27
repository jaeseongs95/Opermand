package io.github.jaeseongs95.opermand.server.lifecycle.service;

import java.util.Objects;

import org.springframework.core.env.Environment;

import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;

/**
 * systemd integration helper: detects supervision via Spring {@link Environment} ({@code INVOCATION_ID}, obeying rule A-ENV)
 * and renders the canonical {@code opermand.service} unit file.
 */
public class SystemdEntry {

    public static final String INVOCATION_ID_KEY = "INVOCATION_ID";

    /** Options for rendering a systemd service unit file. */
    public record UnitOptions(String description, String user, String group, String workingDirectory, String environmentFile, String javaExecutable, String jarPath) {
        public UnitOptions {
            Objects.requireNonNull(description, "description");
            Objects.requireNonNull(user, "user");
            Objects.requireNonNull(group, "group");
            Objects.requireNonNull(workingDirectory, "workingDirectory");
            Objects.requireNonNull(environmentFile, "environmentFile");
            Objects.requireNonNull(javaExecutable, "javaExecutable");
            Objects.requireNonNull(jarPath, "jarPath");
        }

        public static UnitOptions standard() {
            return new UnitOptions(
                "Opermand SSH Approval Portal",
                "opermand",
                "opermand",
                "/var/lib/opermand",
                "/etc/opermand/opermand.env",
                "/usr/bin/java",
                "/usr/lib/opermand/opermand.jar"
            );
        }
    }

    /** Returns {@code true} when {@code INVOCATION_ID} is present and non-blank in {@code environment}. */
    public boolean isSupervised(Environment environment) {
        Objects.requireNonNull(environment, "environment");
        String invocationId = environment.getProperty(INVOCATION_ID_KEY);
        return invocationId != null && !invocationId.isBlank();
    }

    /** Detects the active {@link SupervisorKind} without calling {@code System.getenv}. */
    public SupervisorKind detectSupervisor(Environment environment, boolean windowsServiceActive) {
        if (windowsServiceActive) {
            return SupervisorKind.WINDOWS_SERVICE;
        }
        return isSupervised(environment) ? SupervisorKind.SYSTEMD : SupervisorKind.NONE;
    }

    /** Renders the canonical systemd unit file with safe restart-loop protection ({@code RestartPreventExitStatus=78}). */
    public String renderUnitFile(UnitOptions options) {
        Objects.requireNonNull(options, "options");
        requireNoControlLineBreak(options.description(), "description");
        requireNoControlLineBreak(options.user(), "user");
        requireNoControlLineBreak(options.group(), "group");
        requireNoControlLineBreak(options.workingDirectory(), "workingDirectory");
        requireNoControlLineBreak(options.environmentFile(), "environmentFile");
        requireNoControlLineBreak(options.javaExecutable(), "javaExecutable");
        requireNoControlLineBreak(options.jarPath(), "jarPath");
        return """
            [Unit]
            Description=%s
            After=network-online.target
            Wants=network-online.target

            [Service]
            Type=simple
            User=%s
            Group=%s
            WorkingDirectory=%s
            EnvironmentFile=%s
            ExecStart=%s --enable-native-access=ALL-UNNAMED -jar %s
            Restart=on-failure
            RestartSec=2s
            SuccessExitStatus=143
            RestartPreventExitStatus=%d
            TimeoutStopSec=60
            UMask=0077
            NoNewPrivileges=yes
            ProtectSystem=strict
            ProtectHome=yes
            PrivateTmp=yes
            PrivateDevices=yes
            ProtectKernelTunables=yes
            ProtectKernelModules=yes
            ProtectControlGroups=yes
            RestrictSUIDSGID=yes
            CapabilityBoundingSet=
            AmbientCapabilities=
            RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
            ReadWritePaths=%s %s

            [Install]
            WantedBy=multi-user.target
            """.formatted(
            options.description(),
            options.user(),
            options.group(),
            options.workingDirectory(),
            options.environmentFile(),
            options.javaExecutable(),
            options.jarPath(),
            ExitCodeRestartRequester.CONFIG_ERROR_EXIT_STATUS,
            options.workingDirectory(),
            parentDirOf(options.jarPath())
        );
    }

    private static String parentDirOf(String jarPath) {
        int slash = jarPath.lastIndexOf('/');
        return slash > 0 ? jarPath.substring(0, slash) : "/usr/lib/opermand";
    }

    private static void requireNoControlLineBreak(String value, String field) {
        Objects.requireNonNull(value, field);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("systemd unit field '" + field + "' must not contain CR, LF, or NUL");
            }
        }
    }
}
