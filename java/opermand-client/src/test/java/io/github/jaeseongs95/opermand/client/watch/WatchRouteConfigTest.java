package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.cli.ClientCommand;
import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;

class WatchRouteConfigTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("Routes test and prod MCP calls across Claude Code, Codex, and Antigravity and rejects literal tokens in config")
    void parsesAndMatchesRoutesSafely(@TempDir Path tempDir) throws Exception {
        Path testTok = tempDir.resolve("test.tok");
        Files.writeString(testTok, "test-secret-token-value\n", StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("completion-watch.json");
        Files.writeString(configFile, """
            {
              "version": 1,
              "routes": [
                {
                  "name": "test",
                  "origin": "https://test-approve.example.test",
                  "tokenFile": "%s",
                  "tokenEnv": "OPERMAND_TEST_DEVICE_TOKEN",
                  "servers": ["test_server_mcp", "ssh-test"],
                  "tools": ["ssh-test_submit", "ssh-test_observe", "mcp__ssh-test__submit"]
                },
                {
                  "name": "prod",
                  "origin": "https://prod-approve.example.test",
                  "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
                  "servers": ["prod_server_mcp", "ssh-approval-bridge"],
                  "tools": ["ssh-approval-bridge_submit", "mcp__ssh-approval-bridge__submit"]
                }
              ]
            }
            """.formatted(testTok.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);

        WatchRouteConfig cfg = WatchRouteConfig.load(configFile, JSON);
        assertThat(cfg.routes()).hasSize(2);
        assertThat(cfg.findByName("test")).isPresent();
        assertThat(cfg.findByName("prod")).isPresent();
        assertThat(cfg.findByName("missing")).isEmpty();

        // Claude Code / Codex tool matching
        assertThat(cfg.matchTool("mcp__ssh-test__submit", null, null).orElseThrow().name()).isEqualTo("test");
        assertThat(cfg.matchTool("mcp__ssh-approval-bridge__submit", null, null).orElseThrow().name()).isEqualTo("prod");
        // Antigravity call_mcp_tool ServerName / ToolName matching
        assertThat(cfg.matchTool("call_mcp_tool", "test_server_mcp", "ssh-test_submit").orElseThrow().name()).isEqualTo("test");
        assertThat(cfg.matchTool("call_mcp_tool", "prod_server_mcp", "ssh-approval-bridge_observe").orElseThrow().name()).isEqualTo("prod");
        assertThat(cfg.matchTool("mcp__other__tool", "other", "read")).isEmpty();

        // Rejects literal tokens in config
        Path badSecret = tempDir.resolve("bad-secret.json");
        Files.writeString(badSecret, """
            {"version":1,"routes":[{"name":"prod","origin":"https://approve.example.test","token":"literal-secret"}]}
            """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(badSecret, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("literal tokens");

        // Rejects bad tokenEnv name
        Path badEnv = tempDir.resolve("bad-env.json");
        Files.writeString(badEnv, """
            {"version":1,"routes":[{"name":"prod","origin":"https://approve.example.test","tokenEnv":"bad env!"}]}
            """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(badEnv, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Invalid tokenEnv");

        // ClientCommand doctor & PostToolUse route selection
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Path inboxFile = tempDir.resolve("inbox.jsonl");

        StandardEnvironment env = isolatedEnv(Map.of(
            "OPERMAND_WATCH_CONFIG", configFile.toString(),
            "OPERMAND_PROD_DEVICE_TOKEN", "prod-secret-token-value",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        ByteArrayOutputStream docOut = new ByteArrayOutputStream();
        ClientCommand doctorCmd = new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(docOut, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream());
        assertThat(doctorCmd.run(new String[] {"--inbox", inboxFile.toString(), "doctor"})).isZero();
        String docText = docOut.toString(StandardCharsets.UTF_8);
        assertThat(docText).doesNotContain("test-secret-token-value", "prod-secret-token-value");
        JsonNode docJson = JSON.readTree(docText);
        assertThat(docJson.path("routes")).hasSize(2);
        assertThat(docJson.path("routes").get(0).path("tokenConfigured").booleanValue()).isTrue();
        assertThat(docJson.path("routes").get(1).path("tokenConfigured").booleanValue()).isTrue();

        List<List<String>> spawned = new ArrayList<>();
        CommandRunner runner = recordingRunner(spawned);

        String testOpId = "a".repeat(48);
        String prodOpId = "b".repeat(48);
        String testHookIn = """
            {"session_id":"s-test","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"ServerName":"test_server_mcp","ToolName":"ssh-test_submit"},"tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
            """.formatted(testOpId);
        String prodHookIn = """
            {"session_id":"s-prod","hook_event_name":"PostToolUse","tool_name":"mcp__ssh-approval-bridge__submit","tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
            """.formatted(prodOpId);

        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(testHookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), runner
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "antigravity"})).isZero();

        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(prodHookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), runner
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "claude-code"})).isZero();

        assertThat(spawned).hasSize(2);
        assertThat(spawned.get(0)).contains("--origin", "https://test-approve.example.test", "--token-file", testTok.toString());
        assertThat(spawned.get(1)).contains("--origin", "https://prod-approve.example.test", "--token-env", "OPERMAND_PROD_DEVICE_TOKEN");
        assertThat(String.join(" ", spawned.get(0))).doesNotContain("test-secret-token-value");
        assertThat(String.join(" ", spawned.get(1))).doesNotContain("prod-secret-token-value");
    }

    @Test
    @DisplayName("Blocks cross-origin global token fallback, supports custom MCP aliases, validates --token-env, and degrades gracefully on invalid watch config")
    void enforcesCredentialIsolationAndCustomAliasSafety(@TempDir Path tempDir) throws Exception {
        Path missingTestTok = tempDir.resolve("missing-test.tok");
        Path customTok = tempDir.resolve("bastion.tok");
        Files.writeString(customTok, "bastion-token-value", StandardCharsets.UTF_8);

        Path configFile = tempDir.resolve("completion-watch.json");
        Files.writeString(configFile, """
            {
              "version": 1,
              "routes": [
                {
                  "name": "test",
                  "origin": "https://test-approve.example.test",
                  "tokenFile": "%s",
                  "tokenEnv": "OPERMAND_TEST_DEVICE_TOKEN",
                  "servers": ["test_server_mcp"],
                  "tools": ["ssh-test_submit"]
                },
                {
                  "name": "bastion",
                  "origin": "https://bastion.example.test",
                  "tokenFile": "%s",
                  "servers": ["corp_bastion"],
                  "tools": ["bastion_submit"]
                }
              ]
            }
            """.formatted(
                missingTestTok.toString().replace("\\", "\\\\"),
                customTok.toString().replace("\\", "\\\\")
            ), StandardCharsets.UTF_8);

        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Path inboxFile = tempDir.resolve("inbox.jsonl");

        // Global OPERMAND_DEVICE_TOKEN is set (e.g. prod token), but test route has explicit missing tokenFile/tokenEnv.
        StandardEnvironment env = isolatedEnv(Map.of(
            "OPERMAND_WATCH_CONFIG", configFile.toString(),
            "OPERMAND_DEVICE_TOKEN", "global-prod-token-must-not-leak",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        ByteArrayOutputStream docOut = new ByteArrayOutputStream();
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(docOut, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {"--inbox", inboxFile.toString(), "doctor"})).isZero();
        JsonNode docJson = JSON.readTree(docOut.toString(StandardCharsets.UTF_8));
        assertThat(docJson.path("routes").get(0).path("tokenConfigured").booleanValue()).isFalse();
        assertThat(docJson.path("routes").get(1).path("tokenConfigured").booleanValue()).isTrue();

        // watch --route test must fail closed instead of leaking global token or falling back to local mode
        ByteArrayOutputStream watchErr = new ByteArrayOutputStream();
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(watchErr, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {
            "--inbox", inboxFile.toString(),
            "--host", "claude-code",
            "--session", "s-1",
            "--route", "test",
            "watch", "c".repeat(48)
        })).isEqualTo(1);
        assertThat(watchErr.toString(StandardCharsets.UTF_8)).contains("Missing authentication token for watch route: test");

        // PostToolUse for missing-token test route must NOT spawn watcher with global token,
        // while custom alias (no ssh/opermand/portal hint) DOES spawn watcher via route match.
        List<List<String>> spawned = new ArrayList<>();
        CommandRunner runner = recordingRunner(spawned);

        String testHookIn = """
            {"session_id":"s-test","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"ServerName":"test_server_mcp","ToolName":"ssh-test_submit"},"tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
            """.formatted("d".repeat(48));
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(testHookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), runner
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "antigravity"})).isZero();
        assertThat(spawned).isEmpty();

        String customAliasHookIn = """
            {"session_id":"s-bastion","hook_event_name":"PostToolUse","tool_name":"mcp__corp_bastion__bastion_submit","tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
            """.formatted("e".repeat(48));
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(customAliasHookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), runner
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "claude-code"})).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.get(0)).contains("--origin", "https://bastion.example.test", "--token-file", customTok.toString());

        // Rejects unsafe --token-env (e.g., JVM system property names)
        ByteArrayOutputStream badEnvErr = new ByteArrayOutputStream();
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(badEnvErr, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {"--inbox", inboxFile.toString(), "--token-env", "java.class.path", "doctor"})).isEqualTo(1);
        assertThat(badEnvErr.toString(StandardCharsets.UTF_8)).contains("Invalid --token-env");

        // Invalid watch config degrades gracefully in hook mode without breaking host PostToolUse
        Path brokenCfg = tempDir.resolve("broken-watch.json");
        Files.writeString(brokenCfg, "{not-valid-json", StandardCharsets.UTF_8);
        StandardEnvironment brokenEnv = isolatedEnv(Map.of("OPERMAND_WATCH_CONFIG", brokenCfg.toString()));
        ByteArrayOutputStream brokenErr = new ByteArrayOutputStream();
        assertThat(new ClientCommand(brokenEnv, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(brokenErr, true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(testHookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), runner
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "antigravity"})).isZero();
        assertThat(brokenErr.toString(StandardCharsets.UTF_8)).contains("WATCH_CONFIG_INVALID");
    }

    private static StandardEnvironment isolatedEnv(Map<String, Object> props) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return env;
    }

    private static CommandRunner recordingRunner(List<List<String>> spawned) {
        return new CommandRunner() {
            @Override public CommandResult run(List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(List<String> command, Path workingDirectory) {
                spawned.add(command);
                return ProcessHandle.current().pid();
            }
        };
    }

    private static UploadTransport noopUpload() {
        return new UploadTransport() {
            @Override public ArtifactUuid begin(URI o, String a, RequestKey k, FileName f, long s, Digest d) { throw new UnsupportedOperationException(); }
            @Override public ChunkAck putChunk(URI o, String a, ArtifactUuid u, int seq, byte[] b, Digest d) { throw new UnsupportedOperationException(); }
            @Override public ArtifactUuid complete(URI o, String a, ArtifactUuid u) { throw new UnsupportedOperationException(); }
            @Override public StagedStatus stat(URI o, String a, ArtifactUuid u) { throw new UnsupportedOperationException(); }
        };
    }
}
