package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class BridgePropertiesValidationTest {

    @Test
    @DisplayName("S4-ST-03: BRIDGE_OIDC_OWNER_SUBJECT rejects comma or whitespace without echoing the configured value")
    void oidcOwnerSubjectRejectsMultipleValuesWithoutEchoing() {
        assertThatThrownBy(() -> new BridgeProperties.Oidc.Owner("userA,userB"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("userA")
            .hasMessageNotContaining("userB");

        assertThatThrownBy(() -> new BridgeProperties.Oidc.Owner("userA userB"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageNotContaining("userA");

        assertThat(new BridgeProperties.Oidc.Owner("auth0|single-owner-123").subject()).isEqualTo("auth0|single-owner-123");
    }

    @Test
    @DisplayName("S4-ST-05: SecretValue properties never reveal secret text through toString()")
    void secretPropertiesNeverLeakInToString() {
        String mcpSecret = "mcp-top-secret-token-xyz";
        String adminSecret = "admin-top-secret-token-xyz";
        String oidcSecret = "oidc-top-secret-client-xyz";
        String ticketKey = "ticket-top-secret-key-xyz";

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        BridgeProperties props = new Binder(ConfigurationPropertySources.from(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
            "BRIDGE_MCP_TOKEN", mcpSecret,
            "BRIDGE_ADMIN_TOKEN", adminSecret,
            "BRIDGE_OIDC_CLIENT_SECRET", oidcSecret,
            "BRIDGE_UI_TICKET_KEY", ticketKey
        ))), null, conversion).bindOrCreate("bridge", BridgeProperties.class);

        String rendered = props.toString();
        assertThat(rendered)
            .doesNotContain(mcpSecret)
            .doesNotContain(adminSecret)
            .doesNotContain(oidcSecret)
            .doesNotContain(ticketKey)
            .contains("SecretValue[redacted]");
    }

    @Test
    @DisplayName("Rejects invalid ports, auth modes, origins, transfer limits, capacities, and non-https source URL")
    void rejectsInvalidPropertyValues() {
        assertThatThrownBy(() -> new BridgeProperties.Mcp(0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Mcp(70000, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin.Auth("basic")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "http://insecure.example", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Host.Key("prompt")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Transfer(new BridgeProperties.Transfer.Max(200), new BridgeProperties.Transfer.Budget(100)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Transfer.Max(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Transfer.Budget(-1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Request(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Queue(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Max(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Source("http://github.com/example/repo")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Mcp(39124, new SecretValueConverter().convert("short-token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, new SecretValueConverter().convert("short-token"), "", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("http://vault.internal:8200", "secret", new BridgeProperties.Vault.Token("")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://vault.internal:8200", "../sys", new BridgeProperties.Vault.Token("")))
            .isInstanceOf(IllegalArgumentException.class);

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        Binder identicalBinder = new Binder(ConfigurationPropertySources.from(new SystemEnvironmentPropertySource("test-systemEnvironment", Map.of(
            "BRIDGE_MCP_TOKEN", "identical-shared-token-12345",
            "BRIDGE_ADMIN_TOKEN", "identical-shared-token-12345"
        ))), null, conversion);
        assertThatThrownBy(() -> identicalBinder.bindOrCreate("bridge", BridgeProperties.class))
            .hasRootCauseInstanceOf(IllegalArgumentException.class);

        assertThat(new BridgeProperties.Source("https://github.com/jaeseongs95/Opermand").url()).startsWith("https://");
        assertThat(new SecretValueConverter().convert("")).isNull();
        assertThat(new SecretValueConverter().convert(null)).isNull();
    }
}
