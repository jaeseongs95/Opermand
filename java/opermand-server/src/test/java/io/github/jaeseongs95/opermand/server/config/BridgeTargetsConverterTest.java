package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsPythonExecutable;

class BridgeTargetsConverterTest {

    private final BridgeTargetsConverter converter = new BridgeTargetsConverter();

    @Test
    @DisplayName("S4-ST-06: parses empty input, Linux targets with POSIX python and capacity overrides, and Windows targets")
    void parsesValidTargets() {
        assertThat(converter.convert(null).isEmpty()).isTrue();
        assertThat(converter.convert("   ").isEmpty()).isTrue();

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

        ConfiguredTargetList list = converter.convert(json);
        assertThat(list.targets()).hasSize(2);

        Target linux = list.targets().get(0);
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

    @Test
    @DisplayName("S4-ST-06: rejects malformed JSON, duplicate target IDs, unknown fields, and invalid platform blocks")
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

        ConfiguredTargetList withNulls = converter.convert("""
            [{"id":"win2","displayName":null,"readProfile":"w_ro","writeProfile":"w_rw","os":"windows","windows":null,"pythonExecutable":"C:\\\\Python312\\\\python.exe","queueCapacity":null,"desktop":{"enabled":false}}]
            """);
        assertThat(withNulls.targets()).hasSize(1);
        assertThat(withNulls.targets().get(0).windows().python()).isEqualTo(Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe")));
    }
}
