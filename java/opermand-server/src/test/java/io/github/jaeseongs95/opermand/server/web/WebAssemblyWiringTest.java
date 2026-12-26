package io.github.jaeseongs95.opermand.server.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.util.Iterator;
import java.util.stream.Stream;

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerProperties;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.server.web.admin.AdminApiAssembly;
import io.github.jaeseongs95.opermand.server.web.mcp.McpServerAssembly;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.mcp.CardResource;
import io.github.jaeseongs95.opermand.web.mcp.McpToolCatalog;
import io.github.jaeseongs95.opermand.web.presentation.SourceOffer;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class WebAssemblyWiringTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4316")
    @Test
    @DisplayName("McpServerAssembly configures McpServerProperties and exposes the MCP Apps card resource")
    void mcpServerAssemblyConfiguresPropertiesAndResources() {
        JsonMapper json = JsonMapper.builder().build();
        CardResource card = new CardResource();
        McpToolCatalog catalog = new McpToolCatalog(json, card, SourceOffer.resolve("", "3.0.1"));
        var bpp = McpServerAssembly.mcpServerPropertiesCustomizer(fixedProvider(catalog));
        McpServerProperties props = new McpServerProperties();
        bpp.postProcessAfterInitialization(props, "mcpServerProperties");
        assertThat(props.getName()).isEqualTo(catalog.serverName());
        assertThat(bpp.postProcessAfterInitialization("other", "other")).isEqualTo("other");
        assertThat(new McpServerAssembly().mcpResources(card)).hasSize(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4317")
    @Test
    @DisplayName("AdminApiAssembly supplies baseline unavailable ReleaseCheckPort matching current version")
    void adminApiAssemblyDefaultReleaseCheckPort() {
        assertThat(new AdminApiAssembly().defaultReleaseCheckPort(Clock.systemUTC()).check(false).currentVersion())
            .isEqualTo(ReleaseCheckPort.CURRENT_VERSION);
    }

    private static <T> ObjectProvider<T> fixedProvider(T value) {
        return new ObjectProvider<>() {
            @Override
            public @NonNull T getObject() {
                return value;
            }

            @Override
            public @NonNull T getObject(Object @NonNull ... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }

            @Override
            public @NonNull Iterator<T> iterator() {
                return Stream.of(value).iterator();
            }

            @Override
            public @NonNull Stream<T> stream() {
                return Stream.of(value);
            }
        };
    }
}
