package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

class SecretEnvFileLoaderTest {

    private final SecretEnvFileLoader loader = new SecretEnvFileLoader();

    @Test
    @DisplayName("Parses KEY=VALUE, export prefix, comments, blank lines, and single/double quotes into Spring Environment")
    void parsesEnvFileAndRegistersPropertySource(@TempDir Path dir) throws Exception {
        Path envFile = Files.writeString(dir.resolve("opermand.env"), """
            # Comment line

            BRIDGE_MCP_PORT=39124
            export\tBRIDGE_ADMIN_TOKEN='single-quoted-secret'
            BRIDGE_DISPLAY_NAME="Opermand\\tLine\\r\\n\\"Quoted\\"\\\\End\\x"
            """, StandardCharsets.UTF_8);

        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(SecretEnvFileLoader.FILE_PROPERTY, envFile.toString())));

        loader.postProcessEnvironment(env, null);

        assertThat(env.getProperty("BRIDGE_MCP_PORT")).isEqualTo("39124");
        assertThat(env.getProperty("BRIDGE_ADMIN_TOKEN")).isEqualTo("single-quoted-secret");
        assertThat(env.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Opermand\tLine\r\n\"Quoted\"\\End\\x");
        assertThat(loader.getOrder()).isEqualTo(SecretEnvFileLoader.ORDER);

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        BridgeProperties bound = new Binder(ConfigurationPropertySources.get(env), null, conversion).bindOrCreate("bridge", BridgeProperties.class);
        assertThat(bound.mcp().port()).isEqualTo(39124);
        assertThat(bound.admin().token()).isEqualTo(SecretValue.of("single-quoted-secret"));
        assertThat(bound.display().name()).isEqualTo("Opermand\tLine\r\n\"Quoted\"\\End\\x");
    }

    @Test
    @DisplayName("Skips cleanly when opermand.secret-env-file is unset and fails fast on missing or malformed files without leaking values")
    void skipsWhenUnsetAndFailsOnMalformedEntries(@TempDir Path dir) throws Exception {
        StandardEnvironment emptyEnv = new StandardEnvironment();
        loader.postProcessEnvironment(emptyEnv, null);
        assertThat(emptyEnv.getPropertySources().contains(SecretEnvFileLoader.PROPERTY_SOURCE_NAME)).isFalse();

        Path missing = dir.resolve("does-not-exist.env");
        assertThatThrownBy(() -> loader.loadInto(emptyEnv, missing))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("does not exist");

        Path missingEquals = Files.writeString(dir.resolve("bad1.env"), "NOT_A_PAIR\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(missingEquals))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("line 1");

        Path badKey = Files.writeString(dir.resolve("bad2.env"), "BAD$KEY=secret123\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(badKey))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("secret123");

        Path unterminated = Files.writeString(dir.resolve("bad3.env"), "BRIDGE_ADMIN_TOKEN=\"unterminated-secret\n", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> loader.parseFile(unterminated))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unterminated quote")
            .hasMessageNotContaining("unterminated-secret");
    }
}
