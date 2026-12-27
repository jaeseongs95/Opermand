package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class BridgePropertiesValidationTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4325")
    @Test
    @DisplayName("BRIDGE_OIDC_OWNER_SUBJECT rejects comma or whitespace without echoing the configured value")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4326")
    @Test
    @DisplayName("SecretValue properties never reveal secret text through toString()")
    void secretPropertiesNeverLeakInToString() {
        String mcpSecret = "mcp-top-secret-token-xyz";
        String adminSecret = "admin-top-secret-token-xyz";
        String oidcSecret = "oidc-top-secret-client-xyz";
        String ticketKey = "ticket-top-secret-key-xyz";

        DefaultConversionService conversion = new DefaultConversionService();
        conversion.addConverter(new SecretValueConverter());
        conversion.addConverter(new BridgeTargetsConverter());
        BridgeProperties props = binderFor(Map.of(
            "BRIDGE_MCP_TOKEN", mcpSecret,
            "BRIDGE_ADMIN_TOKEN", adminSecret,
            "BRIDGE_OIDC_CLIENT_SECRET", oidcSecret,
            "BRIDGE_UI_TICKET_KEY", ticketKey
        ), conversion).bindOrCreate("bridge", BridgeProperties.class);

        String rendered = props.toString();
        assertThat(rendered)
            .doesNotContain(mcpSecret)
            .doesNotContain(adminSecret)
            .doesNotContain(oidcSecret)
            .doesNotContain(ticketKey)
            .contains("SecretValue[redacted]");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4327")
    @Test
    @DisplayName("Rejects invalid ports, auth modes, origins, transfer limits, capacities, and non-https source URL")
    void rejectsInvalidPropertyValues() {
        assertThatThrownBy(() -> new BridgeProperties.Mcp(0, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Mcp(70000, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin.Auth("basic")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "http://insecure.example", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "https://example.com:65536", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "https://example.com:99999", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "https://[::1]:99999", new BridgeProperties.Admin.Auth("token")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(new BridgeProperties.Admin(39125, null, "https://example.com:65535", new BridgeProperties.Admin.Auth("token")).origin())
            .isEqualTo("https://example.com:65535");
        assertThat(new BridgeProperties.Admin(39125, null, "https://[::1]:443", new BridgeProperties.Admin.Auth("token")).origin())
            .isEqualTo("https://[::1]:443");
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
        Binder identicalBinder = binderFor(Map.of(
            "BRIDGE_MCP_TOKEN", "identical-shared-token-12345",
            "BRIDGE_ADMIN_TOKEN", "identical-shared-token-12345"
        ), conversion);
        assertThatThrownBy(() -> identicalBinder.bindOrCreate("bridge", BridgeProperties.class))
            .hasRootCauseInstanceOf(IllegalArgumentException.class);

        assertThat(new BridgeProperties.Source("https://github.com/jaeseongs95/Opermand").url()).startsWith("https://");
        assertThat(new SecretValueConverter().convert("")).isNull();
        assertThat(new SecretValueConverter().convert(null)).isNull();
    }

    private static Binder binderFor(Map<String, Object> env, DefaultConversionService conversion) {
        StandardEnvironment isolated = new StandardEnvironment() {
            @Override
            protected void customizePropertySources(@NonNull MutablePropertySources propertySources) {
                // Keep test binding isolated from host OS environment and JVM system properties.
            }
        };
        isolated.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-systemEnvironment", env));
        return new Binder(ConfigurationPropertySources.get(isolated), null, conversion);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4328")
    @Test
    @DisplayName("Null nested components populate safe defaults, host key modes resolve, and Vault URL/mount validation handles edge formats")
    void defaultsAndEdgeValidationsWork() {
        BridgeProperties defaulted = new BridgeProperties(
            null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null
        );
        assertThat(defaulted.mcp().port()).isEqualTo(39124);
        assertThat(defaulted.admin().port()).isEqualTo(39125);
        assertThat(defaulted.admin().auth().mode()).isEqualTo("token");
        assertThat(defaulted.host().resolvedMode()).isEqualTo(io.github.jaeseongs95.opermand.app.remote.HostKeyMode.STRICT);
        assertThat(defaulted.ui().tool().prefix()).isEqualTo("opermand_");
        assertThat(defaulted.vault().mount()).isEqualTo("secret");

        // Null nested sub-records construct safe defaults cleanly.
        assertThat(new BridgeProperties.Admin(39125, null, null, null).origin()).isEmpty();
        assertThat(new BridgeProperties.Admin.Auth(null).mode()).isEqualTo("token");
        assertThat(new BridgeProperties.Ui(false, null, null).tool().prefix()).isEqualTo("opermand_");
        assertThat(new BridgeProperties.Ui.Tool(null).prefix()).isEqualTo("opermand_");
        assertThat(new BridgeProperties.Host(null).resolvedMode()).isEqualTo(io.github.jaeseongs95.opermand.app.remote.HostKeyMode.STRICT);
        assertThat(new BridgeProperties.Host(new BridgeProperties.Host.Key("STRICT")).resolvedMode())
            .isEqualTo(io.github.jaeseongs95.opermand.app.remote.HostKeyMode.STRICT);
        assertThat(new BridgeProperties.Host(new BridgeProperties.Host.Key("TOFU")).resolvedMode())
            .isEqualTo(io.github.jaeseongs95.opermand.app.remote.HostKeyMode.TOFU);
        assertThatThrownBy(() -> new BridgeProperties.Host.Key("insecure"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(new BridgeProperties.Host.Key(null).mode()).isEqualTo("strict");
        assertThat(new BridgeProperties.Transfer(null, null).max().bytes()).isEqualTo(67_108_864L);
        assertThat(new BridgeProperties.Upload(null).source().hosts()).isEmpty();
        assertThat(new BridgeProperties.Upload.Source(null).hosts()).isEmpty();
        assertThat(new BridgeProperties.Oidc(null, null, null).issuer()).isEmpty();
        assertThat(new BridgeProperties.Oidc.Client(null, null).id()).isEmpty();
        assertThat(new BridgeProperties.Oidc.Owner(null).subject()).isEmpty();
        assertThat(new BridgeProperties.Display(null).name()).isEmpty();
        assertThat(new BridgeProperties.TargetSection(null).display().name()).isEmpty();
        assertThat(new BridgeProperties.TargetSection.Display(null).name()).isEmpty();
        assertThat(new BridgeProperties.DefaultTarget(null).target()).isEmpty();
        assertThat(new BridgeProperties.Secret(null).store().dir()).isNull();
        assertThat(new BridgeProperties.TestSection(null).server().secret().ref()).isEmpty();
        assertThat(new BridgeProperties.TestSection.Server(null).secret().ref()).isEmpty();
        assertThat(new BridgeProperties.TestSection.Server.Secret(null).ref()).isEmpty();
        assertThat(new BridgeProperties.Source(null).url()).isEmpty();

        // Vault edge cases: trimmed slashes, blank mount defaults, malformed URI/userinfo/query/fragment rejections.
        BridgeProperties.Vault trimmed = new BridgeProperties.Vault("  ", " /kv-prod/ ", null);
        assertThat(trimmed.url()).isEmpty();
        assertThat(trimmed.mount()).isEqualTo("kv-prod");
        assertThat(trimmed.token().ref()).isEmpty();
        assertThat(new BridgeProperties.Vault(null, "///", new BridgeProperties.Vault.Token(null)).mount()).isEqualTo("secret");

        assertThatThrownBy(() -> new BridgeProperties.Vault("https://user@vault.internal", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://vault.internal?a=1", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://vault.internal#frag", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https://", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Vault("https:// bad uri", "secret", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BridgeProperties.Admin(39125, null, "https://" + "a".repeat(4096), null))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
