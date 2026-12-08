package io.github.jaeseongs95.opermand.migrate.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrateSettingsUnitTest {

    @Test
    @DisplayName("EnvText rejects oversized inputs and control characters inside values while handling single and mismatched quotes")
    void envTextBoundaries() {
        EnvText envText = new EnvText(new SettingsContract());

        byte[] tooBig = new byte[EnvText.MAX_BYTES + 1];
        EnvText.Parsed oversized = envText.parse(tooBig);
        assertThat(oversized.problems()).anyMatch(p -> p.contains("larger than"));

        EnvText.Parsed withCr = envText.parse("BRIDGE_CONFIG_PATH=abc\rdef\n".getBytes(StandardCharsets.UTF_8));
        assertThat(withCr.problems()).anyMatch(p -> p.contains("control character"));

        EnvText.Parsed withNul = envText.parse("BRIDGE_CONFIG_PATH=abc\0def\n".getBytes(StandardCharsets.UTF_8));
        assertThat(withNul.problems()).anyMatch(p -> p.contains("control character"));

        EnvText.Parsed quotes = envText.parse(
            "BRIDGE_CONFIG_PATH='quoted-single'\nBRIDGE_MCP_PORT=8\nBRIDGE_ADMIN_AUTH_MODE=\"mismatched'\n".getBytes(StandardCharsets.UTF_8));
        assertThat(quotes.problems()).isEmpty();
        assertThat(quotes.entries().get("BRIDGE_CONFIG_PATH").value()).isEqualTo("quoted-single");
        assertThat(quotes.entries().get("BRIDGE_MCP_PORT").value()).isEqualTo("8");
        assertThat(quotes.entries().get("BRIDGE_ADMIN_AUTH_MODE").value()).isEqualTo("\"mismatched'");
    }

    @Test
    @DisplayName("SettingsPlanner handles invalid config path syntax and SettingsWriter enforces valid plans and probe states")
    void plannerAndWriterBoundaries(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("legacy.env");
        Files.writeString(envFile, "BRIDGE_CONFIG_PATH=bad<path>|invalid?\n", StandardCharsets.UTF_8);

        SettingsPlan plan = new SettingsPlanner().plan(envFile, tempDir.resolve("out.env"), tempDir.resolve("data"));
        assertThat(plan.hasProblems()).isFalse();
        assertThat(plan.notes()).anyMatch(n -> n.contains("not a path") || n.contains("names no regular file"));

        SettingsWriter writer = new SettingsWriter();
        SettingsPlan broken = new SettingsPlan(tempDir.resolve("never.env"), null, List.of(), List.of(),
            List.of(new SettingsPlan.Problem("CODE", "ref", "bad")));
        assertThatThrownBy(() -> writer.write(broken))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("never written");

        assertThat(writer.probe(plan)).isEqualTo(SettingsWriter.Result.WRITTEN);
        assertThat(writer.write(plan)).isEqualTo(SettingsWriter.Result.WRITTEN);
        assertThat(writer.probe(plan)).isEqualTo(SettingsWriter.Result.ALREADY_THERE);
        assertThat(writer.write(plan)).isEqualTo(SettingsWriter.Result.ALREADY_THERE);

        Files.writeString(plan.out(), "# edited by operator\n", StandardCharsets.UTF_8);
        assertThat(writer.probe(plan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);
        assertThat(writer.write(plan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);

        Path injectedPath = (Path) java.lang.reflect.Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[] {Path.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "toAbsolutePath" -> proxy;
                case "toString" -> "bad\ndata";
                default -> null;
            });
        SettingsPlan injectedDirPlan = new SettingsPlanner().plan(envFile, tempDir.resolve("bad-out.env"), injectedPath);
        assertThat(injectedDirPlan.hasProblems()).isTrue();
    }

    @Test
    @DisplayName("OwnerOnlyFile creates nested private folders, refuses existing files, and cleans up staging on failure")
    void ownerOnlyFileNestedAndRollback(@TempDir Path tempDir) throws Exception {
        OwnerOnlyFile ownerOnlyFile = new OwnerOnlyFile();
        Path nested = tempDir.resolve("a/b/c/secret.env");
        ownerOnlyFile.createNew(nested, "BRIDGE_PORT=8080\n".getBytes(StandardCharsets.UTF_8));
        assertThat(Files.readString(nested, StandardCharsets.UTF_8)).isEqualTo("BRIDGE_PORT=8080\n");

        assertThatThrownBy(() -> ownerOnlyFile.createNew(nested, "other".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(FileAlreadyExistsException.class);

        // Move failure after staging + folder creation rolls back both staging file and newly created parent folders
        Path rollbackRoot = tempDir.resolve("move-rollback");
        Path tooLongFile = rollbackRoot.resolve("sub").resolve("x".repeat(260));
        assertThatThrownBy(() -> ownerOnlyFile.createNew(tooLongFile, "secret".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
        assertThat(Files.exists(rollbackRoot)).isFalse();

        // Folder creation failure midway rolls back previously created ancestor folders
        Path dirRollbackRoot = tempDir.resolve("dir-rollback");
        Path tooLongDirFile = dirRollbackRoot.resolve("y".repeat(260)).resolve("secret.env");
        assertThatThrownBy(() -> ownerOnlyFile.createNew(tooLongDirFile, "secret".getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(java.io.IOException.class);
        assertThat(Files.exists(dirRollbackRoot)).isFalse();
    }
}
