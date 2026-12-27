package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * verifies the product settings key catalog ({@code settings/settings-keys.json}) matches the Stage 4 contract baseline
 * ({@code settings-contract.json}) and that every one of the 54 allowed keys binds cleanly into {@link BridgeProperties}.
 */
@VeridgerKind("UNIT")
class SettingsContractTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4279")
    @Test
    @DisplayName("product settings-keys.json matches contract baseline settings-contract.json in prefix, auth modes, 54 allowed keys, defaults, and 12 removed keys")
    void productCatalogMatchesContractBaseline() throws Exception {
        SettingsKeys catalog = SettingsKeys.loadDefault();
        Path contractPath = Path.of("..", "opermand-web", "src", "test", "resources", "contract", "settings", "settings-contract.json").normalize();
        assertThat(Files.isRegularFile(contractPath)).as("contract baseline exists at %s", contractPath).isTrue();

        JsonNode contract = mapper.readTree(Files.readString(contractPath));

        assertThat(catalog.keyPrefix()).isEqualTo(contract.path("keyPrefix").asString());

        List<String> expectedModes = new ArrayList<>();
        contract.path("adminAuthModes").forEach(n -> expectedModes.add(n.asString()));
        assertThat(catalog.adminAuthModes()).containsExactlyElementsOf(expectedModes);

        List<String> expectedAllowed = new ArrayList<>();
        contract.path("allowedKeys").forEach(n -> expectedAllowed.add(n.asString()));
        assertThat(catalog.allowedKeys()).containsExactlyElementsOf(expectedAllowed).hasSize(54);

        Map<String, String> expectedDefaults = new LinkedHashMap<>();
        contract.path("defaults").properties().forEach(e -> expectedDefaults.put(e.getKey(), e.getValue().asString()));
        assertThat(catalog.defaults()).containsExactlyEntriesOf(expectedDefaults);

        Map<String, String> expectedRemoved = new LinkedHashMap<>();
        contract.path("removedKeys").forEach(n -> expectedRemoved.put(n.path("key").asString(), n.path("reason").asString()));
        assertThat(catalog.removedKeys()).containsExactlyEntriesOf(expectedRemoved).hasSize(12);
        java.util.regex.Pattern originPattern = java.util.regex.Pattern.compile(contract.path("originPattern").asString());
        assertThat(originPattern.matcher("https://example.com").matches()).isTrue();
        assertThat(originPattern.matcher("https://example.com\n").matches()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4280")
    @Test
    @DisplayName("every single key in allowedKeys binds cleanly into BridgeProperties with no unbound keys")
    void everyAllowedKeyBindsIntoBridgeProperties() {
        SettingsKeys catalog = SettingsKeys.loadDefault();
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("BRIDGE_MCP_PORT", "39124");
        env.put("BRIDGE_MCP_TOKEN", "mcp-secret-token-012345");
        env.put("BRIDGE_MCP_AGENT_TOKENS", "claude=claude-secret-token-012345");
        env.put("BRIDGE_ADMIN_PORT", "39125");
        env.put("BRIDGE_ADMIN_TOKEN", "admin-secret-token-012345");
        env.put("BRIDGE_VIEWER_TOKEN", "viewer-secret-token-012345");
        env.put("BRIDGE_OPERATOR_TOKEN", "operator-secret-token-012345");
        env.put("BRIDGE_STEP_UP_WINDOW_SECONDS", "600");
        env.put("BRIDGE_ADMIN_SESSION_IDLE_SECONDS", "3600");
        env.put("BRIDGE_ADMIN_SESSION_MAX_SECONDS", "86400");
        env.put("BRIDGE_ADMIN_ORIGIN", "https://opermand.example");
        env.put("BRIDGE_ADMIN_AUTH_MODE", "oidc");
        env.put("BRIDGE_UI_ENABLED", "true");
        env.put("BRIDGE_UI_TOOL_PREFIX", "custom_");
        env.put("BRIDGE_UI_TICKET_KEY", "ticket-secret");
        env.put("BRIDGE_HOST_KEY_MODE", "strict");
        env.put("BRIDGE_TRANSFER_MAX_BYTES", "1048576");
        env.put("BRIDGE_TRANSFER_BUDGET_BYTES", "4194304");
        env.put("BRIDGE_REQUEST_CAPACITY", "50");
        env.put("BRIDGE_QUEUE_CAPACITY", "16");
        env.put("BRIDGE_MAX_CONCURRENCY", "4");
        env.put("BRIDGE_CONFIG_PATH", "/etc/opermand/profiles.toml");
        env.put("BRIDGE_DATA_DIR", "/var/lib/opermand");
        env.put("BRIDGE_UPLOAD_SOURCE_HOSTS", "127.0.0.1,localhost");
        env.put("BRIDGE_OIDC_ISSUER", "https://idp.example");
        env.put("BRIDGE_OIDC_CLIENT_ID", "opermand-client");
        env.put("BRIDGE_OIDC_CLIENT_SECRET", "oidc-secret");
        env.put("BRIDGE_OIDC_OWNER_SUBJECT", "owner-sub-001");
        env.put("BRIDGE_DISPLAY_NAME", "Opermand Prod");
        env.put("BRIDGE_TARGET_DISPLAY_NAME", "Primary Host");
        env.put("BRIDGE_TARGETS", "[{\"id\":\"alpha\",\"readProfile\":\"ro\",\"writeProfile\":\"rw\"}]");
        env.put("BRIDGE_DEFAULT_TARGET", "alpha");
        env.put("BRIDGE_SECRET_STORE_DIR", "/etc/opermand/secrets");
        env.put("BRIDGE_TEST_SERVER_SECRET_REF", "secret://file/test-secret");
        env.put("BRIDGE_VAULT_URL", "https://vault.example:8200");
        env.put("BRIDGE_VAULT_MOUNT", "kv");
        env.put("BRIDGE_VAULT_TOKEN_REF", "secret://file/vault-token");
        env.put("BRIDGE_SOURCE_URL", "https://github.com/jaeseongs95/Opermand");
        env.put("BRIDGE_OAUTH_ENABLED", "true");
        env.put("BRIDGE_ADMIN_OAUTH_ENABLED", "true");
        env.put("BRIDGE_OAUTH_PUBLIC_URL", "https://mcp.example/mcp");
        env.put("BRIDGE_OAUTH_AUTHORIZATION_URL", "https://admin.example/oauth/authorize");
        env.put("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL", "https://mcp.example/mcp");
        env.put("BRIDGE_OAUTH_KEY_DIRECTORY", "/var/lib/opermand/oauth-keys");
        env.put("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS", "600");
        env.put("BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", "86400");
        env.put("BRIDGE_OAUTH_AUTH_CODE_TTL_SECONDS", "90");
        env.put("BRIDGE_OAUTH_HANDOFF_TTL_SECONDS", "240");
        env.put("BRIDGE_OAUTH_DCR_ENABLED", "true");
        env.put("BRIDGE_OAUTH_DCR_MAX_CLIENTS", "50");
        env.put("BRIDGE_OAUTH_PRUNE_RETENTION_SECONDS", "86400");
        env.put("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", "app.example.com, Client.Example.org");
        env.put("BRIDGE_OAUTH_PAUSED", "true");
        env.put("BRIDGE_OAUTH_FORCE_OFF", "true");

        assertThat(env.keySet()).containsExactlyInAnyOrderElementsOf(catalog.allowedKeys());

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
        Binder binder = new Binder(ConfigurationPropertySources.get(isolated), null, conversion);

        BridgeProperties props = binder.bindOrCreate("bridge", BridgeProperties.class);
        assertThat(props.mcp().port()).isEqualTo(39124);
        assertThat(props.mcp().resolvedAgentTokens()).containsKey("claude");
        assertThat(props.viewer().token()).isNotNull();
        assertThat(props.operator().token()).isNotNull();
        assertThat(props.step().up().window().seconds()).isEqualTo(600L);
        assertThat(props.admin().session().idle().seconds()).isEqualTo(3600L);
        assertThat(props.admin().session().max().seconds()).isEqualTo(86_400L);
        assertThat(props.admin().origin()).isEqualTo("https://opermand.example");
        assertThat(props.admin().auth().mode()).isEqualTo("oidc");
        assertThat(props.ui().enabled()).isTrue();
        assertThat(props.ui().tool().prefix()).isEqualTo("custom_");
        assertThat(props.host().key().mode()).isEqualTo("strict");
        assertThat(props.transfer().max().bytes()).isEqualTo(1_048_576L);
        assertThat(props.transfer().budget().bytes()).isEqualTo(4_194_304L);
        assertThat(props.request().capacity()).isEqualTo(50);
        assertThat(props.queue().capacity()).isEqualTo(16);
        assertThat(props.max().concurrency()).isEqualTo(4);
        assertThat(props.upload().source().hosts()).isEqualTo("127.0.0.1,localhost");
        assertThat(props.oidc().issuer()).isEqualTo("https://idp.example");
        assertThat(props.oidc().client().id()).isEqualTo("opermand-client");
        assertThat(props.oidc().owner().subject()).isEqualTo("owner-sub-001");
        assertThat(props.display().name()).isEqualTo("Opermand Prod");
        assertThat(props.target().display().name()).isEqualTo("Primary Host");
        assertThat(props.targets().targets()).hasSize(1);
        assertThat(props.defaultTarget().target()).isEqualTo("alpha");
        assertThat(props.test().server().secret().ref()).isEqualTo("secret://file/test-secret");
        assertThat(props.vault().url()).isEqualTo("https://vault.example:8200");
        assertThat(props.vault().mount()).isEqualTo("kv");
        assertThat(props.vault().token().ref()).isEqualTo("secret://file/vault-token");
        assertThat(props.source().url()).isEqualTo("https://github.com/jaeseongs95/Opermand");
        assertThat(props.oauth().enabled()).isTrue();
        assertThat(props.admin().oauth().enabled()).isTrue();
        assertThat(props.oauth().publicUrl().url()).isEqualTo("https://mcp.example/mcp");
        assertThat(props.oauth().authorization().url()).isEqualTo("https://admin.example/oauth/authorize");
        assertThat(props.admin().oauth().mcp().resource().url()).isEqualTo("https://mcp.example/mcp");
        assertThat(props.oauth().key().directory()).isEqualTo(Path.of("/var/lib/opermand/oauth-keys"));
        assertThat(props.oauth().access().token().ttl().seconds()).isEqualTo(600L);
        assertThat(props.oauth().refresh().token().ttl().seconds()).isEqualTo(86_400L);
        assertThat(props.oauth().auth().code().ttl().seconds()).isEqualTo(90L);
        assertThat(props.oauth().handoff().ttl().seconds()).isEqualTo(240L);
        assertThat(props.oauth().dcr().enabled()).isTrue();
        assertThat(props.oauth().dcr().max().clients()).isEqualTo(50);
        assertThat(props.oauth().dcr().redirect().hosts()).isEqualTo("app.example.com, Client.Example.org");
        assertThat(props.oauth().toRuntimePolicy().dcrRedirectHosts()).containsExactly("app.example.com", "client.example.org");
        assertThat(props.oauth().prune().retention().seconds()).isEqualTo(86_400L);
        assertThat(props.oauth().paused()).isTrue();
        assertThat(props.oauth().force().off()).isTrue();
    }
}
