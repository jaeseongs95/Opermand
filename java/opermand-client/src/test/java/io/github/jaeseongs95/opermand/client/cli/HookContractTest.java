package io.github.jaeseongs95.opermand.client.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class HookContractTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final List<String> HOOK_FILES = List.of(
        "claude-code.json",
        "codex.json",
        "antigravity.json",
        "antigravity-sidecar.json",
        "claude-plugin.json",
        "codex-plugin.json"
    );

    @VeridgerCase("SSH_PORTAL-TC-CLI-0096")
    @Test
    @DisplayName("Shipped hook and plugin manifests use Java opermand-client.jar, preserve Contract 3.0 fields, and stay synced")
    void shippedHooksPreserveContractAndEliminateNodeScripts() throws IOException {
        Path contractHookDir = findRepoRoot().resolve("java/opermand-web/src/test/resources/contract/hooks");

        for (String name : HOOK_FILES) {
            String shipped = readResource("/hooks/" + name);
            assertThat(shipped)
                .as("hook %s must not reference legacy Node scripts or 2.4.2", name)
                .doesNotContain("portal-files.mjs")
                .doesNotContain("2.4.2");

            String contractCopy = Files.readString(contractHookDir.resolve(name), StandardCharsets.UTF_8);
            assertThat(JSON.readTree(shipped)).isEqualTo(JSON.readTree(contractCopy));
        }

        JsonNode claude = JSON.readTree(readResource("/hooks/claude-code.json"));
        JsonNode claudeHooks = claude.path("hooks");
        assertThat(claudeHooks.path("SessionStart").get(0).path("hooks")).hasSize(2);
        JsonNode waitHook = claudeHooks.path("SessionStart").get(0).path("hooks").get(1);
        assertThat(waitHook.path("command").stringValue()).isEqualTo("java");
        assertThat(waitHook.has("async")).isFalse();
        assertThat(waitHook.path("asyncRewake").booleanValue()).isTrue();
        assertThat(waitHook.has("rewakeMessage")).isFalse();
        assertThat(waitHook.has("rewakeSummary")).isFalse();
        assertThat(waitHook.path("timeout").intValue()).isEqualTo(86400);

        JsonNode postToolUse = claudeHooks.path("PostToolUse").get(0);
        assertThat(postToolUse.path("matcher").stringValue()).isEqualTo("mcp__.*(ssh|opermand).*");

        JsonNode stopHook = claudeHooks.path("Stop").get(0).path("hooks").get(0);
        assertThat(stopHook.path("args").toString()).doesNotContain("--wait");
        assertThat(stopHook.has("asyncRewake")).isFalse();
        assertThat(stopHook.path("timeout").intValue()).isEqualTo(10);

        JsonNode codex = JSON.readTree(readResource("/hooks/codex.json"));
        assertThat(codex.path("hooks").path("SessionStart").get(0).path("hooks").get(0).path("command").stringValue())
            .contains("opermand-client.jar", "--host codex");

        JsonNode agy = JSON.readTree(readResource("/hooks/antigravity.json")).path("ssh-completion-inbox");
        assertThat(agy.path("enabled").booleanValue()).isTrue();
        assertThat(agy.path("PreInvocation").get(0).path("command").stringValue())
            .contains("opermand-client.jar", "--host antigravity --event PreInvocation");
        JsonNode agyPostTool = agy.path("PostToolUse").get(0);
        assertThat(agyPostTool.path("matcher").stringValue()).contains("call_mcp_tool");
        assertThat(agyPostTool.path("hooks").get(0).path("command").stringValue())
            .contains("opermand-client.jar", "--host antigravity --event PostToolUse");

        String expectedVersion = readGradleVersion();
        assertThat(JSON.readTree(readResource("/hooks/claude-plugin.json")).path("version").stringValue()).isEqualTo(expectedVersion);
        JsonNode codexPlugin = JSON.readTree(readResource("/hooks/codex-plugin.json"));
        assertThat(codexPlugin.path("version").stringValue()).isEqualTo(expectedVersion);
        assertThat(codexPlugin.path("extensions").path("com.openai").path("hooks").stringValue()).isEqualTo("./hooks/codex.json");

        JsonNode agySidecar = JSON.readTree(readResource("/hooks/antigravity-sidecar.json"));
        assertThat(agySidecar.path("command").stringValue()).isEqualTo("java");
        assertThat(agySidecar.path("args").toString()).contains("-Xmx64m", "relay", "--host", "antigravity");
        assertThat(agySidecar.path("restart_policy").stringValue()).isEqualTo("always");
        assertThat(agySidecar.path("has_web_ui").booleanValue()).isFalse();
        assertThat(agySidecar.path("agent_permissions").path("allows_user_interactions").booleanValue()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0097")
    @Test
    @DisplayName("selectBackgroundJavaBinary prefers sibling javaw.exe on Windows while preserving java.exe/java fallback")
    void selectBackgroundJavaBinaryPrefersJavawWhenPresent(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        assertThat(ClientCommand.selectBackgroundJavaBinary(null)).isNull();
        Path fsRoot = dir.toAbsolutePath().getRoot();
        if (fsRoot != null) {
            assertThat(ClientCommand.selectBackgroundJavaBinary(fsRoot)).isEqualTo(fsRoot);
        }

        Path posixJava = dir.resolve("bin").resolve("java");
        Files.createDirectories(posixJava.getParent());
        Files.writeString(posixJava, "bin", StandardCharsets.UTF_8);
        assertThat(ClientCommand.selectBackgroundJavaBinary(posixJava)).isEqualTo(posixJava);

        Path winDir = dir.resolve("win-bin");
        Files.createDirectories(winDir);
        Path javaExe = winDir.resolve("java.exe");
        Files.writeString(javaExe, "bin", StandardCharsets.UTF_8);
        assertThat(ClientCommand.selectBackgroundJavaBinary(javaExe)).isEqualTo(javaExe);

        Path javawExe = winDir.resolve("javaw.exe");
        Files.writeString(javawExe, "bin", StandardCharsets.UTF_8);
        assertThat(ClientCommand.selectBackgroundJavaBinary(javaExe)).isEqualTo(javawExe.toAbsolutePath().normalize());
    }

    private static String readResource(String path) throws IOException {
        try (InputStream in = HookContractTest.class.getResourceAsStream(path)) {
            assertThat(in).as("resource exists: %s", path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String readGradleVersion() throws IOException {
        Path props = findRepoRoot().resolve("java/gradle.properties");
        for (String line : Files.readAllLines(props, StandardCharsets.UTF_8)) {
            if (line.startsWith("version=")) {
                return line.substring("version=".length()).trim();
            }
        }
        throw new IllegalStateException("version missing from " + props);
    }

    private static Path findRepoRoot() {
        Path start = Path.of("").toAbsolutePath().normalize();
        Path current = start;
        while (current != null) {
            if (Files.isRegularFile(current.resolve("packaging/debian/control"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Repo root not found from " + start);
    }
}
