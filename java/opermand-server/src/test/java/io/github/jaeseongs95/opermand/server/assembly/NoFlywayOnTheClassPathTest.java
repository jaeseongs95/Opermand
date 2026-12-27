package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies on the assembly that Flyway is not on the classpath of the product (runtime and tests), and that the product has no Flyway configuration
 * ({@code spring.flyway.locations} in {@code application.properties}).
 */
@VeridgerKind("UNIT")
class NoFlywayOnTheClassPathTest {

    private static final List<String> FLYWAY_CLASSES = List.of("org.flywaydb.core.Flyway", "org.flywaydb.database.postgresql.PostgreSQLDatabaseType",
        "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration", "org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4266")
    @Test
    @DisplayName("No Flyway class can be loaded on the classpath of the assembly, and no classpath entry contains flyway")
    void noFlywayClass() throws IOException {
        for (String name : FLYWAY_CLASSES) {
            assertThatThrownBy(() -> Class.forName(name)).as(name).isInstanceOf(ClassNotFoundException.class);
            assertThat(getClass().getClassLoader().getResources(name.replace('.', '/') + ".class").hasMoreElements()).as(name + " as a resource").isFalse();
        }
        assertThat(System.getProperty("java.class.path", "").toLowerCase(Locale.ROOT)).as("class path entries").doesNotContain("flyway");
        for (java.net.URL url : java.util.Collections.list(getClass().getClassLoader().getResources("application.properties"))) {
            try (var in = url.openStream()) {
                String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(in.readAllBytes()))
                    .toString();
                assertThat(text.toLowerCase(Locale.ROOT)).as(url.toString()).doesNotContain("flyway");
            }
        }
    }
}
