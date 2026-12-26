package io.github.jaeseongs95.opermand.server.lifecycle.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class SystemdUnitFileTest {

    private final SystemdEntry entry = new SystemdEntry();

    @VeridgerCase("SSH_PORTAL-TC-CLI-0111")
    @Test
    @DisplayName("detects systemd supervision via Spring Environment INVOCATION_ID without System.getenv")
    void detectsSupervisionFromEnvironment() {
        StandardEnvironment none = cleanEnv(Map.of());
        assertThat(entry.isSupervised(none)).isFalse();
        assertThat(entry.detectSupervisor(none, false)).isEqualTo(SupervisorKind.NONE);
        assertThat(entry.detectSupervisor(none, true)).isEqualTo(SupervisorKind.WINDOWS_SERVICE);

        StandardEnvironment systemd = cleanEnv(Map.of("INVOCATION_ID", "abc123def456"));
        assertThat(entry.isSupervised(systemd)).isTrue();
        assertThat(entry.detectSupervisor(systemd, false)).isEqualTo(SupervisorKind.SYSTEMD);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0112")
    @Test
    @DisplayName("renders canonical systemd unit file with Restart=on-failure, SuccessExitStatus=143, RestartPreventExitStatus=78, TimeoutStopSec=60")
    void rendersCanonicalUnitFile() {
        String unit = entry.renderUnitFile(SystemdEntry.UnitOptions.standard());

        assertThat(unit)
            .contains("[Unit]")
            .contains("[Service]")
            .contains("Type=simple")
            .contains("Restart=on-failure")
            .contains("RestartSec=2s")
            .contains("SuccessExitStatus=143")
            .contains("RestartPreventExitStatus=78")
            .contains("TimeoutStopSec=60")
            .contains("EnvironmentFile=/etc/opermand/opermand.env")
            .contains("ExecStart=/usr/bin/java --enable-native-access=ALL-UNNAMED -jar /usr/lib/opermand/opermand.jar")
            .contains("NoNewPrivileges=yes")
            .contains("ProtectSystem=strict")
            .contains("ProtectHome=yes")
            .contains("PrivateTmp=yes")
            .contains("PrivateDevices=yes")
            .contains("CapabilityBoundingSet=")
            .contains("RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX")
            .contains("ReadWritePaths=/var/lib/opermand")
            .contains("[Install]");
    }

    private static StandardEnvironment cleanEnv(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        for (String name : env.getPropertySources().stream().map(PropertySource::getName).toList()) {
            env.getPropertySources().remove(name);
        }
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }
}
