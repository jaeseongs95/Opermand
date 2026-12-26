package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class BridgeTargetsConverterTest {

    private final BridgeTargetsConverter converter = new BridgeTargetsConverter();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4329")
    @Test
    @DisplayName("parses empty input, Linux targets with POSIX python and capacity overrides, and Windows targets")
    void parsesValidTargets() {
        assertThat(Objects.requireNonNull(converter.convert(null)).isEmpty()).isTrue();
        assertThat(Objects.requireNonNull(converter.convert("   ")).isEmpty()).isTrue();

        String json = """
            [
              {
                "id": "prod-linux",
                "displayName": "Production Linux",
                "readProfile": "linux_ro",
                "writeProfile": "linux_rw",
                "credentialRevision": "rev2",
                "enabled": true,
                "os": "linux",
                "posixPython": "/usr/bin/python3",
                "queueCapacity": 12,
                "maxConcurrency": 3
              },
              {
                "id": "build-win",
                "readProfile": "win_ro",
                "writeProfile": "win_rw",
                "enabled": false,
                "os": "windows",
                "windows": {
                  "workdir": "C:\\\\work",
                  "pythonExecutable": "C:\\\\Python312\\\\python.exe"
                }
              }
            ]
            """;

        ConfiguredTargetList list = Objects.requireNonNull(converter.convert(json));
        assertThat(list.targets()).hasSize(2);

        Target linux = list.targets().getFirst();
        assertThat(linux.id().value()).isEqualTo("prod-linux");
        assertThat(linux.displayName().value()).isEqualTo("Production Linux");
        assertThat(linux.os()).isEqualTo(TargetOs.LINUX);
        assertThat(linux.posixPython()).isEqualTo(Setting.given(new PosixPythonExecutable("/usr/bin/python3")));
        assertThat(linux.queueCapacity()).isEqualTo(new CapacityOverride.Explicit(new Capacity(12)));
        assertThat(linux.maxConcurrency()).isEqualTo(new CapacityOverride.Explicit(new Capacity(3)));

        Target windows = list.targets().get(1);
        assertThat(windows.id().value()).isEqualTo("build-win");
        assertThat(windows.displayName().value()).isEqualTo("build-win");
        assertThat(windows.isEnabled()).isFalse();
        assertThat(windows.os()).isEqualTo(TargetOs.WINDOWS);
        assertThat(windows.windows().workdir()).isEqualTo(Setting.given(new WindowsDirectory("C:\\work")));
        assertThat(windows.windows().python()).isEqualTo(Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe")));
        assertThat(windows.queueCapacity()).isEqualTo(new CapacityOverride.Inherited());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4330")
    @Test
    @DisplayName("rejects malformed JSON, duplicate target IDs, unknown fields, and invalid platform blocks")
    void rejectsMalformedOrInvalidTargets() {
        assertThatThrownBy(() -> converter.convert("{not-an-array}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\"")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[\"not-an-object\"]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[] extra")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires id, readProfile, and writeProfile");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"unknown\":1}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unknown field");
        assertThatThrownBy(() -> converter.convert("""
            [
              {"id":"dup","readProfile":"ro","writeProfile":"rw"},
              {"id":"dup","readProfile":"ro","writeProfile":"rw"}
            ]
            """))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate target id");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"macos\"}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported target os");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"linux\",\"windows\":{\"workdir\":\"C:\\\\work\"}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("only allowed for Windows");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"windows\":\"not-obj\"}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"windows\":{\"extra\":1}}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":123,\"readProfile\":\"ro\",\"writeProfile\":\"rw\"}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"displayName\":123,\"readProfile\":\"ro\",\"writeProfile\":\"rw\"}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"enabled\":\"yes\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\"}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"queueCapacity\":\"bad\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\"}]"))
            .isInstanceOf(IllegalArgumentException.class);

        ConfiguredTargetList withNulls = Objects.requireNonNull(converter.convert("""
            [{"id":"win2","displayName":null,"readProfile":"w_ro","writeProfile":"w_rw","os":"windows","windows":null,"pythonExecutable":"C:\\\\Python312\\\\python.exe","queueCapacity":null,"desktop":{"enabled":false}}]
            """));
        assertThat(withNulls.targets()).hasSize(1);
        assertThat(withNulls.targets().getFirst().windows().python()).isEqualTo(Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe")));
        assertThat(withNulls.targets().getFirst().desktop()).isEqualTo(new DesktopSettings.NoDesktop());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4331")
    @Test
    @DisplayName("strictly binds desktop blocks for rfb, xvnc, rdp, none, and null, and rejects invalid desktop configurations")
    void bindsAndValidatesDesktopSettings() {
        ConfiguredTargetList parsed = converter.convert("""
            [
              {
                "id": "linux-rfb",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "desktop": {"backend": "rfb", "enabled": true, "port": 5901, "width": 1280, "height": 720}
              },
              {
                "id": "linux-xvnc",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "desktop": {"backend": "xvnc", "enabled": false, "width": 1920, "height": 1080}
              },
              {
                "id": "win-rdp",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "windows",
                "desktop": {"backend": "rdp", "enabled": true, "credentialRef": "secret://file/rdp-cred"}
              },
              {
                "id": "none-explicit",
                "readProfile": "ro",
                "writeProfile": "rw",
                "desktop": {"backend": "none"}
              },
              {
                "id": "null-desktop",
                "readProfile": "ro",
                "writeProfile": "rw",
                "desktop": null
              }
            ]
            """);
        assertThat(Objects.requireNonNull(parsed).targets().getFirst().desktop())
            .isEqualTo(new DesktopSettings.AttachedRfb(Toggle.ON, 5901, new DesktopGeometry(1280, 720)));
        assertThat(parsed.targets().get(1).desktop())
            .isEqualTo(new DesktopSettings.ManagedXvnc(Toggle.OFF, new DesktopGeometry(1920, 1080)));
        assertThat(parsed.targets().get(2).desktop())
            .isEqualTo(new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://file/rdp-cred"), DesktopGeometry.standard()));
        assertThat(parsed.targets().get(3).desktop()).isEqualTo(new DesktopSettings.NoDesktop());
        assertThat(parsed.targets().get(4).desktop()).isEqualTo(new DesktopSettings.NoDesktop());

        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":\"bad\"}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"rfb\"}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires port");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"rfb\",\"port\":5900,\"width\":1280}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("width and desktop.height");
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"desktop\":{\"backend\":\"xvnc\"}}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rdp\",\"credentialRef\":\"secret://file/x\"}}]"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> converter.convert("[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"none\",\"unknown\":1}}]"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unknown field");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4332")
    @Test
    @DisplayName("validates allowedRoot boundaries and every desktop backend field constraint (none, rfb, xvnc, rdp, omitted backend, null/non-int numbers)")
    void validatesAllowedRootAndDesktopBackendConstraints() {
        ConfiguredTargetList parsed = converter.convert("""
            [
              {
                "id": "linux-root",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "allowedRoot": "/srv/app",
                "desktop": {"backend": "   ", "enabled": false, "credentialRef": "   ", "port": null, "width": null, "height": null}
              },
              {
                "id": "linux-blank-root",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "allowedRoot": "   ",
                "desktop": {"backend": "none", "credentialRef": "   "}
              },
              {
                "id": "linux-rfb-blank-cred",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "desktop": {"backend": "rfb", "port": 5902, "credentialRef": "   "}
              },
              {
                "id": "linux-xvnc-blank-cred",
                "readProfile": "ro",
                "writeProfile": "rw",
                "os": "linux",
                "desktop": {"backend": "xvnc", "port": null, "credentialRef": "   "}
              }
            ]
            """);
        assertThat(Objects.requireNonNull(parsed).targets().getFirst().allowedRoot()).isEqualTo(Setting.given(new PosixRemotePath("/srv/app")));
        assertThat(parsed.targets().getFirst().desktop()).isEqualTo(new DesktopSettings.NoDesktop());
        assertThat(parsed.targets().get(1).allowedRoot()).isEqualTo(Setting.unset());
        assertThat(parsed.targets().get(1).desktop()).isEqualTo(new DesktopSettings.NoDesktop());
        assertThat(parsed.targets().get(2).desktop())
            .isEqualTo(new DesktopSettings.AttachedRfb(Toggle.ON, 5902, DesktopGeometry.standard()));
        assertThat(parsed.targets().get(3).desktop())
            .isEqualTo(new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));

        // allowedRoot rejected on Windows targets
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"w\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"allowedRoot\":\"/srv\"}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("allowedRoot");

        // Missing/blank backend expects enabled to be false with all other fields unset
        for (String badDesktop : java.util.List.of(
            "{\"enabled\":true}",
            "{\"enabled\":false,\"port\":5900}",
            "{\"enabled\":false,\"credentialRef\":\"secret://file/x\"}",
            "{\"enabled\":false,\"width\":1280}",
            "{\"enabled\":false,\"height\":720}"
        )) {
            assertThatThrownBy(() -> converter.convert(
                "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":" + badDesktop + "}]"
            )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("desktop.backend is required");
        }

        // backend=none rejects port, credentialRef, and geometry
        for (String badNone : java.util.List.of(
            "{\"backend\":\"none\",\"port\":5900}",
            "{\"backend\":\"none\",\"credentialRef\":\"secret://file/x\"}",
            "{\"backend\":\"none\",\"width\":1280,\"height\":720}"
        )) {
            assertThatThrownBy(() -> converter.convert(
                "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":" + badNone + "}]"
            )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("none");
        }

        // backend=rfb rejects credentialRef; non-integer port rejected
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"rfb\",\"port\":5901,\"credentialRef\":\"secret://file/x\"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rfb");
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"rfb\",\"port\":\"5901\"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("desktop.port must be an integer");

        // backend=xvnc rejects port and credentialRef
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"xvnc\",\"port\":5901}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("xvnc");
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"a\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"desktop\":{\"backend\":\"xvnc\",\"credentialRef\":\"secret://file/x\"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("xvnc");

        // backend=rdp rejects port and requires non-blank credentialRef
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"w\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"desktop\":{\"backend\":\"rdp\",\"port\":3389,\"credentialRef\":\"secret://file/x\"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("rdp");
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"w\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"desktop\":{\"backend\":\"rdp\"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires credentialRef");
        assertThatThrownBy(() -> converter.convert(
            "[{\"id\":\"w\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\",\"os\":\"windows\",\"desktop\":{\"backend\":\"rdp\",\"credentialRef\":\"   \"}}]"
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires credentialRef");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4333")
    @Test
    @DisplayName("rejects duplicate JSON keys at top-level, aliased fields, and nested windows/desktop objects")
    void rejectsDuplicateJsonKeysAtAllLevels() {
        for (String duplicateJson : java.util.List.of(
            "[{\"id\":\"t1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"allowedRoot\":\"/srv/safe\",\"allowedRoot\":\"/etc\"}]",
            "[{\"id\":\"t1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"enabled\":false,\"enabled\":true}]",
            "[{\"id\":\"t1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"writeProfile\":\"w2\"}]",
            "[{\"id\":\"t1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"pythonExecutable\":\"/usr/bin/py1\",\"posixPython\":\"/usr/bin/py2\"}]",
            "[{\"id\":\"w1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"windows\",\"windows\":{\"workdir\":\"C:\\\\safe\",\"workdir\":\"C:\\\\evil\"}}]",
            "[{\"id\":\"w1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"os\":\"windows\",\"windows\":{\"pythonExecutable\":\"C:\\\\py1.exe\",\"python\":\"C:\\\\py2.exe\"}}]",
            "[{\"id\":\"d1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"desktop\":{\"backend\":\"rfb\",\"port\":5901,\"port\":5902}}]",
            "[{\"id\":\"d1\",\"readProfile\":\"r\",\"writeProfile\":\"w\",\"desktop\":{\"backend\":\"none\",\"backend\":\"xvnc\"}}]"
        )) {
            assertThatThrownBy(() -> converter.convert(duplicateJson))
                .as("duplicate JSON should be rejected: %s", duplicateJson)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
