package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class BridgePropertiesKeysTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4321")
    @Test
    @DisplayName("default values match settings-keys.json defaults and empty config binds cleanly")
    void defaultsMatchCatalog() {
        SettingsKeys catalog = SettingsKeys.loadDefault();
        BridgeProperties props = bind(Map.of());

        assertThat(String.valueOf(props.mcp().port())).isEqualTo(catalog.defaults().get("BRIDGE_MCP_PORT"));
        assertThat(String.valueOf(props.admin().port())).isEqualTo(catalog.defaults().get("BRIDGE_ADMIN_PORT"));
        assertThat(props.admin().auth().mode()).isEqualTo(catalog.defaults().get("BRIDGE_ADMIN_AUTH_MODE"));
        assertThat(String.valueOf(props.ui().enabled())).isEqualTo(catalog.defaults().get("BRIDGE_UI_ENABLED"));
        assertThat(props.ui().tool().prefix()).isEqualTo(catalog.defaults().get("BRIDGE_UI_TOOL_PREFIX"));
        assertThat(props.host().key().mode()).isEqualTo(catalog.defaults().get("BRIDGE_HOST_KEY_MODE"));
        assertThat(props.host().resolvedMode()).isEqualTo(HostKeyMode.STRICT);
        assertThat(String.valueOf(props.transfer().max().bytes())).isEqualTo(catalog.defaults().get("BRIDGE_TRANSFER_MAX_BYTES"));
        assertThat(String.valueOf(props.transfer().budget().bytes())).isEqualTo(catalog.defaults().get("BRIDGE_TRANSFER_BUDGET_BYTES"));
        assertThat(String.valueOf(props.request().capacity())).isEqualTo(catalog.defaults().get("BRIDGE_REQUEST_CAPACITY"));
        assertThat(props.vault().mount()).isEqualTo(catalog.defaults().get("BRIDGE_VAULT_MOUNT"));
        assertThat(props.targets().isEmpty()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4322")
    @Test
    @DisplayName("resolves supported HostKeyMode values (strict, tofu) case-insensitively and rejects insecure")
    void resolvesAllHostKeyModes() {
        assertThat(bind(Map.of("BRIDGE_HOST_KEY_MODE", "STRICT")).host().resolvedMode()).isEqualTo(HostKeyMode.STRICT);
        assertThat(bind(Map.of("BRIDGE_HOST_KEY_MODE", "tofu")).host().resolvedMode()).isEqualTo(HostKeyMode.TOFU);
        assertThatThrownBy(() -> bind(Map.of("BRIDGE_HOST_KEY_MODE", "Insecure")))
            .hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4323")
    @Test
    @DisplayName("binds viewer/operator tokens, step-up window seconds, and per-agent MCP tokens cleanly")
    void bindsRbacAndAgentTokenKeysAndRejectsInvalidValues() {
        BridgeProperties props = bind(Map.of(
            "BRIDGE_MCP_TOKEN", "mcp-primary-secret-token-1",
            "BRIDGE_ADMIN_TOKEN", "admin-owner-secret-token-1",
            "BRIDGE_VIEWER_TOKEN", "viewer-readonly-secret-1",
            "BRIDGE_OPERATOR_TOKEN", "operator-triage-secret-1",
            "BRIDGE_STEP_UP_WINDOW_SECONDS", "300",
            "BRIDGE_MCP_AGENT_TOKENS", "claude=claude-agent-secret-token-1,codex=codex-agent-secret-token-2"
        ));
        assertThat(props.viewer().token()).isNotNull();
        assertThat(props.operator().token()).isNotNull();
        assertThat(props.step().up().window().seconds()).isEqualTo(300L);
        Map<String, SecretValue> agents = props.mcp().resolvedAgentTokens();
        assertThat(agents).containsKeys("claude", "codex");

        assertThatThrownBy(() -> bind(Map.of("BRIDGE_STEP_UP_WINDOW_SECONDS", "-1")))
            .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bind(Map.of("BRIDGE_MCP_AGENT_TOKENS", "bad=short")))
            .hasRootCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> bind(Map.of(
            "BRIDGE_MCP_TOKEN", "shared-collision-secret-1",
            "BRIDGE_VIEWER_TOKEN", "shared-collision-secret-1"
        ))).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4324")
    @Test
    @DisplayName("SettingsKeys rejects duplicate JSON keys and trailing tokens in settings catalog")
    void settingsKeysRejectsDuplicateKeysAndTrailingTokens() {
        for (String badJson : java.util.List.of(
            "{\"keyPrefix\":\"BRIDGE_\",\"keyPrefix\":\"OTHER_\"}",
            "{\"defaults\":{\"BRIDGE_MCP_PORT\":\"39124\",\"BRIDGE_MCP_PORT\":\"9999\"}}",
            "{\"removedKeys\":[{\"key\":\"A\",\"key\":\"B\",\"reason\":\"r\"}]}",
            "{\"keyPrefix\":\"BRIDGE_\"} trailing"
        )) {
            assertThatThrownBy(() -> SettingsKeys.parse(new ByteArrayInputStream(badJson.getBytes(StandardCharsets.UTF_8))))
                .as("invalid catalog JSON: %s", badJson)
                .isInstanceOf(IllegalStateException.class);
        }
    }

    private static BridgeProperties bind(Map<String, Object> env) {
        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        StandardEnvironment isolated = new StandardEnvironment() {
            @Override
            protected void customizePropertySources(@NonNull MutablePropertySources propertySources) {
                // Keep test binding isolated from host OS environment and JVM system properties.
            }
        };
        isolated.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", env));
        return new Binder(ConfigurationPropertySources.get(isolated), null, conversion)
            .bindOrCreate("bridge", BridgeProperties.class);
    }
}
