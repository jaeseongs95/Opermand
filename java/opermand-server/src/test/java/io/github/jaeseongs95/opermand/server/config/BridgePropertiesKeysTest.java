package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;

class BridgePropertiesKeysTest {

    @Test
    @DisplayName("S4-ST-01, S4-ST-02: default values match settings-keys.json defaults and empty config binds cleanly")
    void defaultsMatchCatalog() {
        SettingsKeys catalog = SettingsKeys.loadDefault();
        BridgeProperties props = bind(Map.of());

        assertThat(String.valueOf(props.mcp().port())).isEqualTo(catalog.defaults().get("BRIDGE_MCP_PORT"));
        assertThat(String.valueOf(props.admin().port())).isEqualTo(catalog.defaults().get("BRIDGE_ADMIN_PORT"));
        assertThat(props.admin().auth().mode()).isEqualTo(catalog.defaults().get("BRIDGE_ADMIN_AUTH_MODE"));
        assertThat(String.valueOf(props.ui().enabled())).isEqualTo(catalog.defaults().get("BRIDGE_UI_ENABLED"));
        assertThat(props.ui().tool().prefix()).isEqualTo(catalog.defaults().get("BRIDGE_UI_TOOL_PREFIX"));
        assertThat(props.host().key().mode()).isEqualTo(catalog.defaults().get("BRIDGE_HOST_KEY_MODE"));
        assertThat(props.host().resolvedMode()).isEqualTo(HostKeyMode.TOFU);
        assertThat(String.valueOf(props.transfer().max().bytes())).isEqualTo(catalog.defaults().get("BRIDGE_TRANSFER_MAX_BYTES"));
        assertThat(String.valueOf(props.transfer().budget().bytes())).isEqualTo(catalog.defaults().get("BRIDGE_TRANSFER_BUDGET_BYTES"));
        assertThat(String.valueOf(props.request().capacity())).isEqualTo(catalog.defaults().get("BRIDGE_REQUEST_CAPACITY"));
        assertThat(props.vault().mount()).isEqualTo(catalog.defaults().get("BRIDGE_VAULT_MOUNT"));
        assertThat(props.targets().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("S4-ST-02: resolves all HostKeyMode values (tofu, strict, insecure) case-insensitively")
    void resolvesAllHostKeyModes() {
        assertThat(bind(Map.of("BRIDGE_HOST_KEY_MODE", "STRICT")).host().resolvedMode()).isEqualTo(HostKeyMode.STRICT);
        assertThat(bind(Map.of("BRIDGE_HOST_KEY_MODE", "Insecure")).host().resolvedMode()).isEqualTo(HostKeyMode.INSECURE);
        assertThat(bind(Map.of("BRIDGE_HOST_KEY_MODE", "tofu")).host().resolvedMode()).isEqualTo(HostKeyMode.TOFU);
    }

    private static BridgeProperties bind(Map<String, Object> env) {
        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        return new Binder(ConfigurationPropertySources.from(new SystemEnvironmentPropertySource("test-systemEnvironment", env)), null, conversion)
            .bindOrCreate("bridge", BridgeProperties.class);
    }
}
