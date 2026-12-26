package io.github.jaeseongs95.opermand.web.spike;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The smallest test that reads the files of the 3.0 contract baseline ({@code contract/**}). It pins the facts that
 * the web and MCP adapters build on, so that a later edit of the baseline that breaks one of them fails here. It
 * does not replace the adapter contract tests: {@code AdminRoutesContractTest} compares the routes the server really registers,
 * {@code McpToolListContractTest} compares the tools the server really lists, and
 * {@code SettingsContractTest} (in {@code opermand-server}) compares the keys the product really reads.
 * This test remains as a fast module-local sanity check on the baseline JSON resources themselves.
 */
@VeridgerKind("UNIT")
class ContractBaselineIntegrityTest {

    private static final Set<String> AUTH30 = Set.of("public", "mcp-bearer", "owner", "owner-or-device", "owner-token", "login", "static", "session-probe",
        "download-capability");

    private final JsonMapper mapper = JsonMapper.builder().build();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3866")
    @Test
    @DisplayName("every route of admin-routes.json has a 3.0 category, no route is listed twice and the owner catch-all is the last one")
    void everyRouteHasACategory() {
        JsonNode routes = read("contract/http/admin-routes.json");
        assertThat(routes.size()).as("routes: baseline routes plus session reauth/policy/revoke, source offer, version update, dynamic target management, batch operation watch, and built-in OAuth 2.1 endpoints").isEqualTo(94);
        Set<String> seen = new HashSet<>();
        for (JsonNode route : routes) {
            String key = route.path("method").asString() + " " + route.path("pathPattern").asString();
            assertThat(seen.add(key)).as("duplicate route %s", key).isTrue();
            assertThat(AUTH30).as(key).contains(route.path("auth30").asString());
            assertThat(route.path("port").asString()).as(key).isIn("mcp", "admin");
            String pattern = route.path("pathPattern").asString();
            if (pattern.startsWith("^") && !pattern.contains(" with query ")) {
                assertThat(Pattern.compile(pattern)).isNotNull();
            }
        }
        JsonNode last = routes.get(routes.size() - 1);
        assertThat(last.path("pathPattern").asString()).isEqualTo("(any other admin path)");
        assertThat(last.path("auth30").asString()).isEqualTo("owner");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3867")
    @Test
    @DisplayName("the settings contract: 54 allowed keys, every default is allowed, the twelve removed 2.x keys are not allowed and are listed with a reason")
    void settingsContractIsConsistent() {
        JsonNode settings = read("contract/settings/settings-contract.json");
        List<String> allowed = new ArrayList<>();
        settings.path("allowedKeys").forEach(key -> allowed.add(key.asString()));
        assertThat(allowed).hasSize(54).doesNotHaveDuplicates().contains("BRIDGE_DATA_DIR", "BRIDGE_OIDC_OWNER_SUBJECT", "BRIDGE_OIDC_CLIENT_SECRET", "BRIDGE_SOURCE_URL");
        for (String key : allowed) {
            assertThat(key.startsWith(settings.path("keyPrefix").asString())).as(key).isTrue();
        }
        for (String key : settings.path("defaults").propertyNames()) {
            assertThat(allowed).as("default %s is an allowed key", key).contains(key);
        }
        List<String> removed = new ArrayList<>();
        for (JsonNode entry : settings.path("removedKeys")) {
            removed.add(entry.path("key").asString());
            assertThat(entry.path("reason").asString()).as(entry.path("key").asString()).isNotBlank();
        }
        assertThat(removed).containsExactlyInAnyOrder("BRIDGE_ACCESS_TEAM_DOMAIN", "BRIDGE_ACCESS_AUD", "BRIDGE_ACCESS_OWNER_EMAILS", "BRIDGE_OIDC_OWNER_EMAILS",
            "BRIDGE_OIDC_JWKS_URL", "BRIDGE_AUDIT_PATH", "BRIDGE_TRANSFER_ROOT", "BRIDGE_COMMAND_AUTOMATION", "BRIDGE_JEV_ENABLED", "BRIDGE_JEV_MAX_CALLS",
            "BRIDGE_JEV_KEY_REF", "JEV_API_KEY");
        assertThat(allowed).doesNotContainAnyElementsOf(removed);
        assertThat(settings.path("adminAuthModes").toString()).isEqualTo("[\"token\",\"oidc\"]");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3868")
    @Test
    @DisplayName("the web layer codes are not in the eight enums' count and each has an HTTP status")
    void webLayerCodesAreListed() {
        JsonNode entries = read("contract/mcp/envelope.schema.json").path("x-portal-errorCodes").path("webLayerCodes").path("entries");
        List<String> codes = new ArrayList<>();
        for (JsonNode entry : entries) {
            codes.add(entry.get(0).asString());
            assertThat(entry.get(1).asInt()).isBetween(400, 599);
        }
        assertThat(codes).containsExactly("UNAUTHENTICATED", "FORBIDDEN", "CSRF_REJECTED", "ORIGIN_REJECTED", "LOGIN_THROTTLED", "LOGIN_BUSY");
    }

    private JsonNode read(String resource) {
        try (InputStream in = ContractBaselineIntegrityTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("%s is on the test classpath", resource).isNotNull();
            return mapper.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
