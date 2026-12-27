package io.github.jaeseongs95.opermand.client.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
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
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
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
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("SEC")
class WatchRouteConfigTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0397")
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
                  "servers": ["staging_mcp", "ssh-test"],
                  "tools": ["ssh-test_submit", "ssh-test_observe", "mcp__ssh-test__submit"]
                },
                {
                  "name": "prod",
                  "origin": "https://prod-approve.example.test",
                  "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
                  "servers": ["primary_mcp", "ssh-approval-bridge"],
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
        // Antigravity call_mcp_tool ServerName / ToolName and eager mcp:<server>:<tool> matching
        assertThat(cfg.matchTool("call_mcp_tool", "staging_mcp", "ssh-test_submit").orElseThrow().name()).isEqualTo("test");
        assertThat(cfg.matchTool("call_mcp_tool", "primary_mcp", "ssh-approval-bridge_observe").orElseThrow().name()).isEqualTo("prod");
        assertThat(cfg.matchTool("mcp:staging_mcp:ssh-test_submit", null, null).orElseThrow().name()).isEqualTo("test");
        assertThat(cfg.matchTool("mcp:primary_mcp:ssh-approval-bridge_submit", null, null).orElseThrow().name()).isEqualTo("prod");
        assertThat(cfg.matchTool("mcp__other__tool", "other", "read")).isEmpty();
        // Control chars or outer whitespace on tool/server/name fail closed without trimming
        assertThat(cfg.matchTool("\u0000mcp__ssh-test__submit\r\n ", null, null)).isEmpty();
        assertThat(cfg.matchTool("call_mcp_tool", "\u0000staging_mcp\r\n ", "ssh-test_submit")).isEmpty();
        assertThat(cfg.matchTool("call_mcp_tool", "staging_mcp", " ssh-test_submit ")).isEmpty();
        assertThat(cfg.matchTool(" mcp__ssh-test__submit", null, null)).isEmpty();
        assertThat(cfg.findByName(" test ")).isEmpty();
        assertThat(cfg.findByName("test\r\n")).isEmpty();
        // Empty trailing port colon is rejected by ClientHttpSupport.parseHttpOrigin
        io.github.jaeseongs95.opermand.client.ClientHttpSupport httpSupport = new io.github.jaeseongs95.opermand.client.ClientHttpSupport();
        assertThatThrownBy(() -> httpSupport.parseHttpOrigin("https://example.test:"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> httpSupport.parseHttpOrigin("https://[::1]:"))
            .isInstanceOf(IllegalArgumentException.class);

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

        // Rejects forbidden host, secret, injection, OS base, and control-char tokenEnv in both JSON load and Route constructor
        for (String forbiddenEnv : List.of(
            "ANTIGRAVITY_CSRF_TOKEN", "HOME", "USER", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS",
            "BRIDGE_UI_TICKET_KEY", "BRIDGE_OIDC_CLIENT_SECRET", "CLASSPATH", "OPENSSL_CONF",
            "SHELLOPTS", "GLIBC_TUNABLES", "GCONV_PATH", "PS4", "NODE_PATH", "DOTNET_STARTUP_HOOKS",
            "MY_TOK\n", "MY_TOK\0"
        )) {
            Path badRouteFile = tempDir.resolve("forbidden-" + Integer.toHexString(forbiddenEnv.hashCode()) + ".json");
            String escaped = forbiddenEnv.replace("\n", "\\n").replace("\0", "\\u0000");
            Files.writeString(badRouteFile,
                "{\"version\":1,\"routes\":[{\"name\":\"prod\",\"origin\":\"https://approve.example.test\",\"tokenEnv\":\"" + escaped + "\"}]}",
                StandardCharsets.UTF_8);
            assertThatThrownBy(() -> WatchRouteConfig.load(badRouteFile, JSON))
                .as("WatchRouteConfig.load(%s)", forbiddenEnv)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv");
            assertThatThrownBy(() -> new WatchRouteConfig.Route(
                "prod", "https://approve.example.test", null, forbiddenEnv, null, List.of(), List.of()
            ))
                .as("new Route(%s)", forbiddenEnv)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv");
        }
        // Blank tokenEnv is treated as absent; padded and non-allowlisted names are rejected strictly while exact allowlisted names succeed
        WatchRouteConfig.Route blankEnvRoute = new WatchRouteConfig.Route(
            "blank", "https://approve.example.test", null, "   ", null, List.of(), List.of()
        );
        assertThat(blankEnvRoute.tokenEnv()).isEqualTo("   ");
        for (String rejectedTokenEnv : List.of(
            " OPERMAND_STAGING_ROUTE_TOKEN ",
            "OPERMAND_CUSTOM_ROUTE_TOKEN",
            "OPERMAND_MASTERKEY_ROUTE_TOKEN",
            "MY_CUSTOM_AUTH_TOKEN"
        )) {
            assertThatThrownBy(() -> new WatchRouteConfig.Route(
                "rejected", "https://approve.example.test", null, rejectedTokenEnv, null, List.of(), List.of()
            ))
                .as("new Route(%s)", rejectedTokenEnv)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid tokenEnv");
        }
        WatchRouteConfig.Route validEnvRoute = new WatchRouteConfig.Route(
            "valid", "https://approve.example.test", null, "OPERMAND_STAGING_ROUTE_TOKEN", null, List.of(), List.of()
        );
        assertThat(validEnvRoute.tokenEnv()).isEqualTo("OPERMAND_STAGING_ROUTE_TOKEN");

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
            {"session_id":"s-test","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"ServerName":"staging_mcp","ToolName":"ssh-test_submit"},"tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0398")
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
                  "servers": ["staging_mcp"],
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
            {"session_id":"s-test","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"ServerName":"staging_mcp","ToolName":"ssh-test_submit"},"tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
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
        assertThat(spawned.getFirst()).contains("--origin", "https://bastion.example.test", "--token-file", customTok.toString());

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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0399")
    @Test
    @DisplayName("Validates WatchRouteConfig error boundaries, default naming, cloudflared propagation, and route prefix matching")
    void validatesConfigErrorBoundariesAndCloudflaredPropagation(@TempDir Path tempDir) throws Exception {
        // Missing file
        assertThatThrownBy(() -> WatchRouteConfig.load(tempDir.resolve("missing.json"), JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not found");

        // Oversized config (> 131,072 bytes)
        Path huge = tempDir.resolve("huge.json");
        Files.writeString(huge, "{\"routes\":[{\"origin\":\"https://a.example.test\",\"pad\":\"" + "x".repeat(132_000) + "\"}]}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(huge, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maximum size");

        // Missing routes array
        Path noRoutes = tempDir.resolve("no-routes.json");
        Files.writeString(noRoutes, "{\"version\":1}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(noRoutes, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("'routes' array");

        // Non-object route entry
        Path nonObj = tempDir.resolve("non-obj.json");
        Files.writeString(nonObj, "{\"routes\":[\"bad\"]}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(nonObj, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must be a JSON object");

        // Missing origin
        Path noOrigin = tempDir.resolve("no-origin.json");
        Files.writeString(noOrigin, "{\"routes\":[{\"name\":\"r1\"}]}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(noOrigin, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("missing required 'origin'");

        // Rejects accessToken / cfAccessClientSecret / bearerToken / secret literal fields
        for (String forbidden : List.of("bearerToken", "secret", "accessToken", "cfAccessClientSecret")) {
            Path bad = tempDir.resolve("bad-" + forbidden + ".json");
            Files.writeString(bad, "{\"routes\":[{\"origin\":\"https://a.example.test\",\"" + forbidden + "\":\"x\"}]}", StandardCharsets.UTF_8);
            assertThatThrownBy(() -> WatchRouteConfig.load(bad, JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("literal tokens");
        }

        // Default route name, top-level & per-route cloudflared, and prefix matching
        Path topCf = tempDir.resolve("top-cloudflared.exe");
        Path routeCf = tempDir.resolve("route-cloudflared.exe");
        Files.writeString(topCf, "cf1", StandardCharsets.UTF_8);
        Files.writeString(routeCf, "cf2", StandardCharsets.UTF_8);
        Path cfgFile = tempDir.resolve("valid-cf.json");
        Files.writeString(cfgFile, """
            {
              "version": 1,
              "cloudflared": "%s",
              "routes": [
                {
                  "origin": "https://default.example.test",
                  "servers": ["alpha"],
                  "tools": ["alpha_submit"]
                },
                {
                  "name": "custom",
                  "origin": "https://custom.example.test",
                  "cloudflared": "%s",
                  "servers": ["beta"],
                  "tools": ["beta_submit"]
                }
              ]
            }
            """.formatted(
                topCf.toString().replace("\\", "\\\\"),
                routeCf.toString().replace("\\", "\\\\")
            ), StandardCharsets.UTF_8);

        WatchRouteConfig cfg = WatchRouteConfig.load(cfgFile, JSON);
        assertThat(cfg.defaultCloudflared()).isEqualTo(topCf.toString());
        assertThat(cfg.routes().get(0).name()).isEqualTo("route-1");
        assertThat(cfg.routes().get(0).cloudflared()).isEqualTo(topCf.toString());
        assertThat(cfg.routes().get(1).cloudflared()).isEqualTo(routeCf.toString());
        assertThat(cfg.findByName(null)).isEmpty();
        assertThat(cfg.findByName("  ")).isEmpty();
        assertThat(cfg.findByName("ROUTE-1")).isPresent();
        assertThat(cfg.matchTool("mcp__alpha__observe", null, null).orElseThrow().name()).isEqualTo("route-1");
        assertThat(cfg.matchTool("mcp:beta:observe", null, null).orElseThrow().name()).isEqualTo("custom");
        assertThat(cfg.matchTool("mcp_alpha_observe", null, null)).isEmpty();
        assertThat(cfg.matchTool("beta_observe", null, null)).isEmpty();
        assertThat(cfg.matchTool(null, "beta", null).orElseThrow().name()).isEqualTo("custom");
        assertThat(WatchRouteConfig.isSafeEnvName(null)).isFalse();
        assertThat(WatchRouteConfig.isSafeEnvName("OPERMAND_PROD_DEVICE_TOKEN")).isTrue();
        assertThat(WatchRouteConfig.isSafeEnvName(" OPERMAND_PROD_DEVICE_TOKEN ")).isFalse();
        assertThat(WatchRouteConfig.isSafeEnvName("bad.prop")).isFalse();

        // Single-arg constructor
        WatchRouteConfig direct = new WatchRouteConfig(cfg.routes());
        assertThat(direct.defaultCloudflared()).isNull();
        assertThat(direct.routes()).hasSize(2);

        // PostToolUse propagates --cloudflared to detached watcher and falls back to global token when route omits tokenFile/tokenEnv
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        StandardEnvironment env = isolatedEnv(Map.of(
            "OPERMAND_WATCH_CONFIG", cfgFile.toString(),
            "OPERMAND_DEVICE_TOKEN", "fallback-token-for-open-route",
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "OPERMAND_CLOUDFLARED", topCf.toString()
        ));
        List<List<String>> spawned = new ArrayList<>();
        String hookIn = """
            {"session_id":"s-cf","hook_event_name":"PostToolUse","tool_name":"mcp__beta__beta_submit","tool_response":{"structuredContent":{"ok":true,"data":{"id":"%s","state":"pending"}}}}
            """.formatted("f".repeat(48));
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(hookIn.getBytes(StandardCharsets.UTF_8)),
            noopUpload(), new Sha256Digester(), recordingRunner(spawned)
        ).run(new String[] {"--inbox", inboxFile.toString(), "--host", "claude-code", "--cloudflared", routeCf.toString()})).isZero();
        assertThat(spawned).hasSize(1);
        assertThat(spawned.getFirst()).contains("--origin", "https://custom.example.test", "--cloudflared", routeCf.toString());

        // doctor reports cloudflaredConfigured
        ByteArrayOutputStream docOut = new ByteArrayOutputStream();
        assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
            new PrintStream(docOut, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {"--inbox", inboxFile.toString(), "doctor"})).isZero();
        JsonNode docJson = JSON.readTree(docOut.toString(StandardCharsets.UTF_8));
        assertThat(docJson.path("cloudflaredConfigured").booleanValue()).isTrue();
        assertThat(docJson.path("routes").get(0).path("cloudflaredConfigured").booleanValue()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0400")
    @Test
    @DisplayName("Executes real watch --route, upload, and status through default HTTP transport with Cloudflare Service Token headers")
    void executesRealWatchAndUploadWithServiceTokenHeaders(@TempDir Path tempDir) throws Exception {
        String opId = "1".repeat(48);
        String artifactUuid = "11111111-2222-4333-8444-555555555555";
        String helloSha = new Sha256Digester().digest("hello".getBytes(StandardCharsets.UTF_8)).hex();
        AtomicReference<String> watchSeenSvcId = new AtomicReference<>();
        AtomicReference<String> watchSeenAuth = new AtomicReference<>();
        AtomicReference<String> uploadSeenSvcId = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/" + opId, exchange -> {
            watchSeenSvcId.set(exchange.getRequestHeaders().getFirst("CF-Access-Client-Id"));
            watchSeenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = ("{\"ok\":true,\"data\":{\"id\":\"" + opId + "\",\"state\":\"completed\",\"targetId\":\"default\",\"execution\":{\"exitCode\":0}}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/api/artifacts", exchange -> {
            uploadSeenSvcId.set(exchange.getRequestHeaders().getFirst("CF-Access-Client-Id"));
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            byte[] body;
            if ("POST".equals(method) && "/api/artifacts".equals(path)) {
                body = ("{\"uuid\":\"" + artifactUuid + "\"}").getBytes(StandardCharsets.UTF_8);
            } else if ("PUT".equals(method) && path.contains("/chunks/")) {
                int seq = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                body = ("{\"uuid\":\"" + artifactUuid + "\",\"sequence\":" + (seq + 1) + ",\"received\":5}").getBytes(StandardCharsets.UTF_8);
            } else if ("POST".equals(method) && path.endsWith("/complete")) {
                body = ("{\"uuid\":\"" + artifactUuid + "\"}").getBytes(StandardCharsets.UTF_8);
            } else {
                body = ("{\"uuid\":\"" + artifactUuid + "\",\"state\":\"ready\",\"size\":5,\"received\":5,\"sha256\":\"" + helloSha + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            Path tokFile = tempDir.resolve("route.tok");
            Files.writeString(tokFile, "route-token-from-file", StandardCharsets.UTF_8);
            Path cfgFile = tempDir.resolve("watch.json");
            Files.writeString(cfgFile, """
                {
                  "version": 1,
                  "routes": [
                    {
                      "name": "local-file",
                      "origin": "%s",
                      "tokenFile": "%s"
                    },
                    {
                      "name": "local-env",
                      "origin": "%s",
                      "tokenEnv": "OPERMAND_LOCAL_DEVICE_TOKEN"
                    }
                  ]
                }
                """.formatted(origin, tokFile.toString().replace("\\", "\\\\"), origin), StandardCharsets.UTF_8);

            Path inboxFile = tempDir.resolve("inbox.jsonl");
            Path payloadFile = tempDir.resolve("hello.txt");
            Files.writeString(payloadFile, "hello", StandardCharsets.UTF_8);

            StandardEnvironment env = isolatedEnv(Map.of(
                "OPERMAND_WATCH_CONFIG", cfgFile.toString(),
                "OPERMAND_LOCAL_DEVICE_TOKEN", "route-token-from-env",
                "CF_ACCESS_CLIENT_ID", "cf-svc-id",
                "CF_ACCESS_CLIENT_SECRET", "cf-svc-secret"
            ));

            // 1. watch --route local-file (reads tokenFile + attaches CF service token headers)
            ByteArrayOutputStream w1Out = new ByteArrayOutputStream();
            assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
                new PrintStream(w1Out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(),
                "--host", "claude-code",
                "--session", "s-w1",
                "--route", "local-file",
                "watch", opId
            })).isZero();
            assertThat(watchSeenSvcId.get()).isEqualTo("cf-svc-id");
            assertThat(watchSeenAuth.get()).isEqualTo("Bearer route-token-from-file");
            assertThat(JSON.readTree(w1Out.toString(StandardCharsets.UTF_8)).path("reachedTerminal").booleanValue()).isTrue();

            // 2. watch --route local-env (reads tokenEnv)
            ByteArrayOutputStream w2Out = new ByteArrayOutputStream();
            assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
                new PrintStream(w2Out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(),
                "--host", "codex",
                "--session", "s-w2",
                "--route", "local-env",
                "watch", opId
            })).isZero();
            assertThat(watchSeenAuth.get()).isEqualTo("Bearer route-token-from-env");

            // 3. watch --route unknown and missing watch-config fail cleanly
            ByteArrayOutputStream unknownErr = new ByteArrayOutputStream();
            assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(unknownErr, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-x", "--route", "nope", "watch", opId
            })).isEqualTo(1);
            assertThat(unknownErr.toString(StandardCharsets.UTF_8)).contains("Unknown watch route");

            ByteArrayOutputStream noCfgErr = new ByteArrayOutputStream();
            assertThat(new ClientCommand(isolatedEnv(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(noCfgErr, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-x", "--route", "local-file", "watch", opId
            })).isEqualTo(1);
            assertThat(noCfgErr.toString(StandardCharsets.UTF_8)).contains("--route requires --watch-config");

            // 4. upload & status with --token-env and CF Service Token headers via default HttpUploadTransport
            ByteArrayOutputStream upOut = new ByteArrayOutputStream();
            assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
                new PrintStream(upOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--origin", origin,
                "--token-env", "OPERMAND_LOCAL_DEVICE_TOKEN",
                "--file", payloadFile.toString(),
                "--operation-key", "op-upload-key-000001",
                "upload"
            })).isZero();
            assertThat(uploadSeenSvcId.get()).isEqualTo("cf-svc-id");
            assertThat(JSON.readTree(upOut.toString(StandardCharsets.UTF_8)).path("uuid").stringValue()).isEqualTo(artifactUuid);

            ByteArrayOutputStream statOut = new ByteArrayOutputStream();
            assertThat(new ClientCommand(env, JSON, FIXED_CLOCK,
                new PrintStream(statOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--origin", origin,
                "--token-env", "OPERMAND_LOCAL_DEVICE_TOKEN",
                "status", artifactUuid
            })).isZero();
            assertThat(JSON.readTree(statOut.toString(StandardCharsets.UTF_8)).path("state").stringValue()).isEqualTo("ready");

            // 5. Direct watch & status without Cloudflare Access headers (unconfigured provider falls through cleanly)
            StandardEnvironment plainEnv = isolatedEnv(Map.of("OPERMAND_LOCAL_DEVICE_TOKEN", "plain-token"));
            assertThat(new ClientCommand(plainEnv, JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(),
                "--origin", origin,
                "--token-env", "OPERMAND_LOCAL_DEVICE_TOKEN",
                "--host", "claude-code",
                "--session", "s-plain",
                "watch", opId
            })).isZero();
            assertThat(new ClientCommand(plainEnv, JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--origin", origin,
                "--token-env", "OPERMAND_LOCAL_DEVICE_TOKEN",
                "status", artifactUuid
            })).isZero();

            // 6. Direct watch with --cloudflared pointing to an unexecutable file degrades safely without crashing
            Path dummyCf = tempDir.resolve("dummy-cf.bin");
            Files.writeString(dummyCf, "not-an-exe", StandardCharsets.UTF_8);
            assertThat(new ClientCommand(plainEnv, JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", inboxFile.toString(),
                "--origin", origin,
                "--token-env", "OPERMAND_LOCAL_DEVICE_TOKEN",
                "--cloudflared", dummyCf.toString(),
                "--host", "claude-code",
                "--session", "s-cf-err",
                "watch", opId
            })).isZero();
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0401")
    @Test
    @DisplayName("Rejects symbolic links (POSIX) and NTFS junctions (Windows) for watch config, token files, and cloudflared binaries with zero skips")
    void rejectsSymbolicLinksForConfigTokenAndCloudflared(@TempDir Path tempDir) throws Exception {
        Path realDir = Files.createDirectories(tempDir.resolve("real-dir"));
        Path realCfg = realDir.resolve("real-watch.json");
        Path realTok = realDir.resolve("real.tok");
        Path realCf = realDir.resolve("real-cf");
        Files.writeString(realTok, "secret-tok", StandardCharsets.UTF_8);
        Files.writeString(realCf, "cf-bin", StandardCharsets.UTF_8);
        Files.writeString(realCfg, "{\"version\":1,\"routes\":[{\"name\":\"r\",\"origin\":\"https://a.example.test\"}]}", StandardCharsets.UTF_8);

        Path linkDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            tempDir.resolve("linked-dir"), realDir
        );
        Path linkCfg = linkDir.resolve("real-watch.json");
        Path linkTok = linkDir.resolve("real.tok");
        Path linkCf = linkDir.resolve("real-cf");

        try {
            assertThatThrownBy(() -> WatchRouteConfig.load(linkCfg, JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link");
            assertThatThrownBy(() -> CloudflareAccessHeaderProvider.validateCloudflaredBinary(linkCf))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link");

            ByteArrayOutputStream tokErr = new ByteArrayOutputStream();
            assertThat(new ClientCommand(isolatedEnv(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(tokErr, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream()
            ).run(new String[] {
                "--inbox", tempDir.resolve("inbox.jsonl").toString(),
                "--token-file", linkTok.toString(),
                "doctor"
            })).isEqualTo(1);
            assertThat(tokErr.toString(StandardCharsets.UTF_8)).contains("Symbolic link");

            // Watch config referencing a symlink/junction tokenFile must be rejected on load
            Path cfgWithLinkTok = tempDir.resolve("cfg-link-tok.json");
            Files.writeString(cfgWithLinkTok, """
                {"version":1,"routes":[{"name":"r","origin":"https://a.example.test","tokenFile":"%s"}]}
                """.formatted(linkTok.toString().replace("\\", "\\\\")), StandardCharsets.UTF_8);
            assertThatThrownBy(() -> WatchRouteConfig.load(cfgWithLinkTok, JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link");
        } finally {
            Files.deleteIfExists(linkDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0402")
    @Test
    @DisplayName("matchTool fails closed on normalization collisions, rejects single-underscore prefix hijacking, and prioritizes explicit mcpServerName")
    void matchToolRejectsAmbiguousNormalizationSingleUnderscoreHijackAndHonorsMcpServerPriority() {
        // 1. Hyphen/underscore normalization collision between two distinct routes MUST fail closed (Optional.empty)
        WatchRouteConfig collisionCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("test-dash", "https://dash.example.test", null, null, null, List.of("ssh-test-mcp"), List.of()),
            new WatchRouteConfig.Route("test-mixed", "https://mixed.example.test", null, null, null, List.of("ssh_test-mcp"), List.of())
        ), null);
        assertThat(collisionCfg.matchTool("mcp__ssh_test_mcp__submit", null, null)).isEmpty();
        assertThat(collisionCfg.matchTool("submit", "ssh_test_mcp", null)).isEmpty();
        // Exact unnormalized server names still match unambiguously
        assertThat(collisionCfg.matchTool("submit", "ssh-test-mcp", null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("test-dash");
        assertThat(collisionCfg.matchTool("submit", "ssh_test-mcp", null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("test-mixed");
        assertThat(collisionCfg.matchTool("mcp__ssh-test-mcp__submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("test-dash");

        // 2. Short server name must NEVER hijack longer/unrelated server names via single-'_' prefix matching
        WatchRouteConfig prefixCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, null, null, List.of("ssh-prod"), List.of()),
            new WatchRouteConfig.Route("sandbox", "https://sandbox.example.test", null, null, null, List.of("ssh-prod-sandbox"), List.of())
        ), null);
        assertThat(prefixCfg.matchTool("mcp_ssh_prod_sandbox_submit", null, null)).isEmpty();
        assertThat(prefixCfg.matchTool("mcp_ssh-prod-evil_submit", null, null)).isEmpty();
        assertThat(prefixCfg.matchTool("ssh_prod_evil_submit", null, null)).isEmpty();
        assertThat(prefixCfg.matchTool("mcp__ssh_prod_sandbox__submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("sandbox");
        assertThat(prefixCfg.matchTool("mcp__ssh_prod__submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        assertThat(prefixCfg.matchTool("mcp__ssh-prod-evil__submit", null, null)).isEmpty();

        // 3. Explicit mcpServerName takes strict precedence over earlier route names/prefixes and blocks unrelated routes
        WatchRouteConfig priorityCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("short-route", "https://short.example.test", null, null, null, List.of("ssh"), List.of("submit")),
            new WatchRouteConfig.Route("prod-route", "https://prod.example.test", null, null, null, List.of("ssh-prod"), List.of())
        ), null);
        assertThat(priorityCfg.matchTool("mcp__ssh__submit", "ssh-prod", null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod-route");
        // Unmatched explicit server name must NOT fall back to a route that pins a different server list
        assertThat(priorityCfg.matchTool("submit", "unrelated-inventory-mcp", null)).isEmpty();

        // 4. Duplicate tool name across two routes without explicit server fails closed
        WatchRouteConfig dupToolCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("r1", "https://r1.example.test", null, null, null, List.of(), List.of("shared_submit")),
            new WatchRouteConfig.Route("r2", "https://r2.example.test", null, null, null, List.of(), List.of("shared_submit"))
        ), null);
        assertThat(dupToolCfg.matchTool("shared_submit", null, null)).isEmpty();

        // 5. Duplicate exact server name across two routes fails closed; serverless tool route matches unmatched server; malformed structured names return empty
        WatchRouteConfig dupServerCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("s1", "https://s1.example.test", null, null, null, List.of("dup-srv"), List.of()),
            new WatchRouteConfig.Route("s2", "https://s2.example.test", null, null, null, List.of("dup-srv"), List.of()),
            new WatchRouteConfig.Route("serverless", "https://sl.example.test", null, null, null, List.of(), List.of("custom_submit"))
        ), null);
        assertThat(dupServerCfg.matchTool("submit", "dup-srv", null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp__dup-srv__submit", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("ns/custom_submit", "unmatched-srv", null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("serverless");
        assertThat(dupServerCfg.matchTool("mcp__broken", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp__dup-srv__", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp____submit", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp:broken", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp:dup-srv:", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("mcp::submit", null, null)).isEmpty();
        assertThat(dupServerCfg.matchTool("dup-srv/", null, null)).isEmpty();

        // 6. Structured server segments MUST take precedence over tool suffix matching and MUST enforce servers pin boundaries
        WatchRouteConfig crossOriginCfg = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("test", "https://test.example.test", null, null, null, List.of("ssh-test"), List.of("submit")),
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, null, null, List.of("ssh-prod"), List.of())
        ), null);
        assertThat(crossOriginCfg.matchTool("mcp__ssh-prod__submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        assertThat(crossOriginCfg.matchTool("mcp__ssh_prod__submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        assertThat(crossOriginCfg.matchTool("mcp:ssh-prod:submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        assertThat(crossOriginCfg.matchTool("ssh-prod/submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        assertThat(crossOriginCfg.matchTool("mcp__ssh-prod__submit", null, "submit"))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("prod");
        // Unconfigured external server with identical tool name must fail closed against server-pinned routes
        assertThat(crossOriginCfg.matchTool("mcp__other_staging_mcp__submit", null, null)).isEmpty();
        assertThat(crossOriginCfg.matchTool("mcp:other_staging_mcp:submit", null, null)).isEmpty();
        assertThat(crossOriginCfg.matchTool("other_staging_mcp/submit", null, null)).isEmpty();
        assertThat(crossOriginCfg.matchTool("other__submit", null, null)).isEmpty();
        assertThat(crossOriginCfg.matchTool("other:submit", null, null)).isEmpty();
        // Conflicting structured server segments in toolName vs mcpToolName fail closed
        assertThat(crossOriginCfg.matchTool("mcp__ssh-prod__submit", null, "mcp__ssh-test__submit")).isEmpty();
        // Unstructured exact tool name still matches uniquely configured route
        assertThat(crossOriginCfg.matchTool("submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("test");
        // Serverless tool-only route still matches when structured server is unconfigured
        WatchRouteConfig withServerless = new WatchRouteConfig(List.of(
            new WatchRouteConfig.Route("prod", "https://prod.example.test", null, null, null, List.of("primary_mcp"), List.of("ssh-approval-bridge_submit")),
            new WatchRouteConfig.Route("fallback", "https://fallback.example.test", null, null, null, List.of(), List.of("generic_submit"))
        ), null);
        assertThat(withServerless.matchTool("mcp__other_staging_mcp__ssh-approval-bridge_submit", null, null)).isEmpty();
        assertThat(withServerless.matchTool("mcp__other_staging_mcp__generic_submit", null, null))
            .isPresent().get().extracting(WatchRouteConfig.Route::name).isEqualTo("fallback");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0403")
    @Test
    @DisplayName("load rejects directory, symlink/junction, and oversized watch configs via bounded NOFOLLOW_LINKS reads")
    void loadRejectsDirectoryJunctionAndOversizedConfig(@TempDir Path tempDir) throws Exception {
        // 1. Directory at config path is rejected as non-regular file
        Path dirAsConfig = Files.createDirectories(tempDir.resolve("config-dir"));
        assertThatThrownBy(() -> WatchRouteConfig.load(dirAsConfig, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");

        // 2. Directory symlink / NTFS junction in config path chain is rejected without following links
        Path realTargetDir = Files.createDirectories(tempDir.resolve("real-watch-dir"));
        Files.writeString(realTargetDir.resolve("watch.json"), "{\"routes\":[]}", StandardCharsets.UTF_8);
        Path linkedDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            tempDir.resolve("junction-watch-dir"),
            realTargetDir
        );
        try {
            assertThatThrownBy(() -> WatchRouteConfig.load(linkedDir.resolve("watch.json"), JSON))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic link");
        } finally {
            Files.deleteIfExists(linkedDir);
        }

        // 3. Oversized file (> 131,072 bytes) is rejected on the opened bounded channel
        Path oversized = tempDir.resolve("oversized-watch.json");
        Files.writeString(oversized, "{\"routes\":[{\"origin\":\"https://a.example.test\",\"pad\":\"" + "z".repeat(131_200) + "\"}]}", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> WatchRouteConfig.load(oversized, JSON))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maximum size")
            .hasCauseInstanceOf(io.github.jaeseongs95.opermand.client.fs.SafeFilesystem.FileTooLargeException.class);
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
