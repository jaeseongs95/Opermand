package io.github.jaeseongs95.opermand.client.cli;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.upload.UploadTransport;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class ClientMainTest {

    private static final Logger LOG = LoggerFactory.getLogger(ClientMainTest.class);
    private static final JsonMapper JSON = new JsonMapper();
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-02T03:15:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-CLI-0081")
    @Test
    @DisplayName("Supports hook record, poll, Claude asyncRewake exit 2, explicit ack, and watch subcommands")
    void hookAndInboxLifecycle(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        StandardEnvironment env = testEnv(Map.of());

        // 1. Record a pending completion notice for Codex.
        InvocationResult rec = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "record", "--host", "codex", "--session", "codex-1", "--request-id", "req-01",
            "--receipt", "r-01", "--claim", "c-01", "--outcome", "COMPLETED"
        );
        assertThat(rec.exitCode).isZero();
        assertThat(rec.out).contains("\"recorded\":true", "\"receipt\":\"r-01\"");

        // 2. Codex hook reads pending notice via stdin session_id without auto-acking.
        byte[] hookStdin = "{\"session_id\":\"codex-1\",\"hook_event_name\":\"PostToolUse\"}".getBytes(StandardCharsets.UTF_8);
        InvocationResult poll1 = invoke(env, new ByteArrayInputStream(hookStdin), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "codex"
        );
        assertThat(poll1.exitCode).isZero();
        assertThat(poll1.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "r-01", "c-01");

        // 3. Explicit ACK marks notice handled; subsequent hook poll is silent.
        InvocationResult ack = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "ack", "--host", "codex", "--session", "codex-1", "--receipt", "r-01", "--claim", "c-01"
        );
        assertThat(ack.exitCode).isZero();
        assertThat(ack.out).contains("\"acked\":true");

        InvocationResult poll2 = invoke(env, new ByteArrayInputStream(hookStdin), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "codex"
        );
        assertThat(poll2.exitCode).isZero();
        assertThat(poll2.out).isBlank();

        // 4. Watch records completion and Claude --wait returns exit 2 with asyncRewake stderr notice.
        InvocationResult watch = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "watch", "req-claude-9", "--notify-hook", "--host", "claude-code", "--session", "cc-9",
            "--receipt", "r-cc-9", "--claim", "c-cc-9"
        );
        assertThat(watch.exitCode).isZero();
        assertThat(watch.out).contains("\"pendingCount\":1");

        InvocationResult wake = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "--host", "claude-code", "--session", "cc-9", "--wait", "--wait-timeout-ms", "100"
        );
        assertThat(wake.exitCode).isEqualTo(2);
        assertThat(wake.err).contains("[Opermand completion notice]", "\"receipt\":\"r-cc-9\"");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0082")
    @Test
    @DisplayName("doctor redacts tokens and upload/status delegate cleanly to UploadTransport")
    void doctorUploadAndStatus(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("doc-inbox.jsonl");
        Path sampleFile = tempDir.resolve("payload.bin");
        byte[] content = "opermand-client-payload".getBytes(StandardCharsets.UTF_8);
        Files.write(sampleFile, content);

        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "BRIDGE_DEVICE_TOKEN", "super-secret-token-value"
        ));
        StubTransport transport = new StubTransport();
        transport.expectedDigest = new Sha256Digester().digest(content);
        transport.expectedSize = content.length;

        InvocationResult doctor = invoke(env, InputStream.nullInputStream(), transport,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "doctor"
        );
        assertThat(doctor.exitCode).isZero();
        assertThat(doctor.out).contains("\"ok\":true", "\"tokenConfigured\":true");
        assertThat(doctor.out).doesNotContain("super-secret-token-value");

        InvocationResult upload = invoke(env, InputStream.nullInputStream(), transport,
            "upload", "--file", sampleFile.toString(), "--operation-key", "op-key-1234567890"
        );
        assertThat(upload.exitCode).isZero();
        JsonNode uploadJson = JSON.readTree(upload.out);
        assertThat(uploadJson.path("uuid").stringValue()).isEqualTo(transport.fixedUuid.text());

        InvocationResult status = invoke(env, InputStream.nullInputStream(), transport,
            "status", transport.fixedUuid.text()
        );
        assertThat(status.exitCode).isZero();
        assertThat(status.out).contains("\"state\":\"READY\"", "\"receivedBytes\":" + content.length);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0083")
    @Test
    @DisplayName("Rejects unknown hosts, bad flags, and runs Spring non-web Boot CLI cleanly")
    void validationAndBootRunner(@TempDir Path tempDir) {
        StandardEnvironment env = testEnv(Map.of());
        InvocationResult badHost = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", tempDir.resolve("i.jsonl").toString(), "--host", "unknown-host"
        );
        assertThat(badHost.exitCode).isEqualTo(1);
        assertThat(badHost.err).contains("Unsupported hook host");

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        int bootCode = new ClientCliRunner(
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            InputStream.nullInputStream()
        ).run(new String[] {"--inbox", tempDir.resolve("boot.jsonl").toString(), "doctor"});
        assertThat(bootCode).isZero();
        assertThat(outBuf.toString(StandardCharsets.UTF_8)).contains("\"ok\":true");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0084")
    @Test
    @DisplayName("Supports --help, =value flags, env inbox fallback resolution, hook JSON stdin, and rejects invalid CLI flags/origins")
    void cliFlagsEnvFallbackAndErrorBoundaries(@TempDir Path tempDir) throws Exception {
        StandardEnvironment env = testEnv(Map.of(
            "LOCALAPPDATA", tempDir.resolve("localappdata").toString()
        ));

        InvocationResult help = invoke(env, InputStream.nullInputStream(), new StubTransport(), "--help");
        assertThat(help.exitCode).isZero();
        assertThat(help.out).contains("Usage: opermand-client");

        InvocationResult noArgs = invoke(env, InputStream.nullInputStream(), new StubTransport());
        assertThat(noArgs.exitCode).isEqualTo(1);
        assertThat(noArgs.out).contains("Usage: opermand-client");

        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(), "bogus"),
            "UNKNOWN_SUBCOMMAND",
            "Unsupported subcommand: bogus"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(), "--unknown-flag"),
            "INVALID_REQUEST",
            "Unknown flag: --unknown-flag"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(), "--host"),
            "INVALID_REQUEST",
            "Missing value for --host"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(), "doctor", "--origin", "ftp://bad"),
            "INVALID_REQUEST",
            "Origin must use https"
        );
        InvocationResult userinfoDoc = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--origin", "https://user:SECRET_DOC_PASS@host/path?token=SECRET_DOC_QUERY");
        assertCliError(userinfoDoc, "INVALID_REQUEST", "Origin must not contain userinfo, query, or fragment");
        assertThat(userinfoDoc.err).doesNotContain("SECRET_DOC_PASS").doesNotContain("SECRET_DOC_QUERY");

        StandardEnvironment xdgEnv = testEnv(Map.of("XDG_STATE_HOME", tempDir.resolve("xdg").toString()));
        InvocationResult xdgDoctor = invoke(xdgEnv, InputStream.nullInputStream(), new StubTransport(), "doctor");
        assertThat(xdgDoctor.exitCode).isZero();
        assertThat(xdgDoctor.out).contains("completion-inbox.jsonl");

        StandardEnvironment homeEnv = testEnv(Map.of("HOME", tempDir.resolve("home").toString()));
        assertThat(invoke(homeEnv, InputStream.nullInputStream(), new StubTransport(), "doctor").exitCode).isZero();

        StandardEnvironment emptyEnv = testEnv(Map.of());
        assertCliError(
            invoke(emptyEnv, InputStream.nullInputStream(), new StubTransport(), "doctor"),
            "INVALID_REQUEST",
            "Unable to determine default completion inbox location"
        );

        Path inboxFile = tempDir.resolve("eq-inbox.jsonl");
        InvocationResult recEq = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile,
            "record", "--host=codex", "--session=s-eq", "--request-id=req-eq", "--target=prod",
            "--receipt=rcpt-eq", "--claim=clm-eq", "--exit-code=1", "--terminal=true", "--wake-executable=ignored"
        );
        assertThat(recEq.exitCode).isZero();

        InvocationResult waitCodex = invoke(env,
            new ByteArrayInputStream("{\"sessionId\":\"s-eq\",\"event\":\"PostToolUse\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex", "--wait", "--wait-timeout-ms=50"
        );
        assertThat(waitCodex.exitCode).isZero();
        assertThat(waitCodex.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "rcpt-eq");

        InvocationResult recClaude = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "watch", "req-c", "--notify-hook", "--host=claude-code", "--session=sc", "--outcome=FAILED"
        );
        assertThat(recClaude.exitCode).isZero();
        InvocationResult wakeClaude = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code", "--event=Stop", "--session=sc", "--wait", "--wait-timeout-ms=50"
        );
        assertThat(wakeClaude.exitCode).isEqualTo(2);
        assertThat(wakeClaude.err).contains("\"event\":\"Stop\"");

        // Claude Code PostToolUse ignores non-Opermand tools and emits notices only for matching MCP tools
        InvocationResult nonOpermandTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"Bash\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(nonOpermandTool.exitCode).isZero();
        assertThat(nonOpermandTool.out).isBlank();

        InvocationResult nonSshMcpTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"toolName\":\"mcp__other__read\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(nonSshMcpTool.exitCode).isZero();
        assertThat(nonSshMcpTool.out).isBlank();

        InvocationResult opermandTool = invoke(env,
            new ByteArrayInputStream("{\"session_id\":\"sc\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh-approval-bridge__submit\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=claude-code"
        );
        assertThat(opermandTool.exitCode).isZero();
        assertThat(opermandTool.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"PostToolUse\"", "req-c");

        InvocationResult badStdin = invoke(env,
            new ByteArrayInputStream("not-json".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "--inbox=" + inboxFile, "--host=antigravity", "--session=none"
        );
        assertThat(badStdin.exitCode).isEqualTo(1);
        assertThat(badStdin.err).contains("Failed reading/parsing hook stdin context");

        // Piped stream reporting available()==0 before returning valid bytes must still be read
        byte[] zeroAvailPayload = "{\"session_id\":\"s-eq\",\"hook_event_name\":\"Stop\"}".getBytes(StandardCharsets.UTF_8);
        InputStream zeroAvailStream = new InputStream() {
            private int idx = 0;
            @Override public int available() { return 0; }
            @Override public int read() { return idx < zeroAvailPayload.length ? (zeroAvailPayload[idx++] & 0xFF) : -1; }
        };
        InvocationResult zeroAvailHook = invoke(env, zeroAvailStream, new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex"
        );
        assertThat(zeroAvailHook.exitCode).isZero();
        assertThat(zeroAvailHook.out).contains("\"decision\":\"block\"", "rcpt-eq");

        // --token in argv is forbidden and must never echo the secret value; --token-file and --token-stdin work; non-loopback http is rejected
        InvocationResult tokenEqRejected = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token=tok-1234567890123456",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(tokenEqRejected.exitCode).isEqualTo(1);
        assertThat(tokenEqRejected.err)
            .contains("INVALID_REQUEST")
            .contains("Passing --token via process arguments is forbidden")
            .doesNotContain("tok-1234567890123456");
        assertThat(tokenEqRejected.out).doesNotContain("tok-1234567890123456");

        // Unknown --flag=SECRET must strip the value before reporting the unknown flag
        InvocationResult unknownFlagSecret = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--unknown-secret=SUPER_SECRET_NEVER_ECHO_999"
        );
        assertThat(unknownFlagSecret.exitCode).isEqualTo(1);
        assertThat(unknownFlagSecret.err)
            .contains("Unknown flag: --unknown-secret")
            .doesNotContain("SUPER_SECRET_NEVER_ECHO_999");

        // Control characters in Bearer token (file, stdin, or env) are rejected without echoing the token
        String secretWithCrlf = "SUPER_SECRET_BEARER_CRLF_777\r\nX-Injected: 1";
        Path badTokenFile = tempDir.resolve("bad-crlf.tok");
        Files.writeString(badTokenFile, secretWithCrlf, StandardCharsets.UTF_8);
        InvocationResult badFileTok = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token-file=" + badTokenFile,
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(badFileTok.exitCode).isEqualTo(1);
        assertThat(badFileTok.err)
            .contains("INVALID_REQUEST")
            .contains("Authentication token contains invalid characters")
            .doesNotContain("SUPER_SECRET_BEARER_CRLF_777")
            .doesNotContain("X-Injected");
        assertThat(badFileTok.out).doesNotContain("SUPER_SECRET_BEARER_CRLF_777");

        InvocationResult badStdinTok = invoke(env,
            new ByteArrayInputStream(secretWithCrlf.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token-stdin",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(badStdinTok.exitCode).isEqualTo(1);
        assertThat(badStdinTok.err)
            .contains("Authentication token contains invalid characters")
            .doesNotContain("SUPER_SECRET_BEARER_CRLF_777");

        StandardEnvironment badEnvTok = testEnv(Map.of("OPERMAND_DEVICE_TOKEN", secretWithCrlf));
        InvocationResult badEnvRes = invoke(badEnvTok, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=https://approve.example.test",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(badEnvRes.exitCode).isEqualTo(1);
        assertThat(badEnvRes.err)
            .contains("Authentication token contains invalid characters")
            .doesNotContain("SUPER_SECRET_BEARER_CRLF_777");

        // Strict boolean flag parsing rejects non-boolean --terminal values
        InvocationResult badTerminalFlag = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "record", "--host=codex", "--session=s1", "--request-id=req-1", "--terminal=invalid"
        );
        assertThat(badTerminalFlag.exitCode).isEqualTo(1);
        assertThat(badTerminalFlag.err).contains("Invalid boolean value for --terminal");

        // UNC paths in LOCALAPPDATA / XDG_STATE_HOME / HOME / --state-dir are rejected fail-closed
        for (String envVar : java.util.List.of("LOCALAPPDATA", "XDG_STATE_HOME", "HOME")) {
            StandardEnvironment uncEnv = testEnv(Map.of(envVar, "\\\\127.0.0.1\\share\\evil"));
            InvocationResult uncRes = invoke(uncEnv, InputStream.nullInputStream(), new StubTransport(), "doctor");
            assertThat(uncRes.exitCode).isEqualTo(1);
            assertThat(uncRes.err).contains("INVALID_REQUEST");
        }
        InvocationResult uncStateDir = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "daemon", "--stop", "--inbox=" + inboxFile, "--state-dir=\\/127.0.0.1/share/state"
        );
        assertThat(uncStateDir.exitCode).isEqualTo(1);
        assertThat(uncStateDir.err).contains("INVALID_REQUEST");

        assertCliError(
            invoke(testEnv(Map.of("OPERMAND_DEVICE_TOKEN", "valid-status-token")), InputStream.nullInputStream(), new StubTransport(),
                "status", "--origin=http://approve.example.test",
                "--uuid=12345678-1234-4234-8234-123456789abc"
            ),
            "INVALID_REQUEST",
            "Non-loopback origins must use https"
        );

        Path tokenFile = tempDir.resolve("device.tok");
        Files.writeString(tokenFile, "file-token-0123456789abcdef\n", StandardCharsets.UTF_8);
        InvocationResult statEq = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "status", "--origin=http://127.0.0.1:39125", "--token-file=" + tokenFile,
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(statEq.exitCode).isZero();

        InvocationResult statStdin = invoke(env,
            new ByteArrayInputStream("stdin-token-0123456789abcdef".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(),
            "status", "--origin=https://approve.example.test", "--token-stdin",
            "--uuid=12345678-1234-4234-8234-123456789abc"
        );
        assertThat(statStdin.exitCode).isZero();

        // Missing required option, null array elements in args, watch without --wait, and IOException from stdin
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "--inbox=" + inboxFile, "record", "--host=codex"
            ),
            "INVALID_REQUEST",
            "Missing required option: --session"
        );
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            null, "--help"
        ).exitCode).isZero();
        InvocationResult watchNoWait = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox=" + inboxFile, "watch", "req-nowait", "--host=codex", "--session=s-eq"
        );
        assertThat(watchNoWait.exitCode).isZero();
        InputStream failingIn = new InputStream() {
            @Override public int read() throws java.io.IOException { throw new java.io.IOException("broken-pipe"); }
        };
        InvocationResult ioErr = invoke(env, failingIn, new StubTransport(),
            "--inbox=" + inboxFile, "--host=codex"
        );
        assertThat(ioErr.exitCode).isEqualTo(1);
        assertThat(ioErr.err).contains("broken-pipe");

        // autostart CLI dispatch
        Path exePath = tempDir.resolve("bin").resolve("java.exe").toAbsolutePath();
        InvocationResult regAuto = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(),
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) { return 42L; }
            },
            "autostart", "register", "--platform", "windows", "--name", "opermand-watch",
            "--executable", exePath.toString(), "--workdir", tempDir.toAbsolutePath().toString(), "--arg", "watch"
        );
        assertThat(regAuto.exitCode).isZero();
        assertThat(regAuto.out).contains("\"registered\":true", "\"platform\":\"windows\"");

        InvocationResult unregAuto = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(),
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
                @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) { return 42L; }
            },
            "autostart", "unregister", "--platform", "linux", "--name", "opermand-watch",
            "--executable", exePath.toString(), "--home", tempDir.toAbsolutePath().toString()
        );
        assertThat(unregAuto.exitCode).isZero();
        assertThat(unregAuto.out).contains("\"unregistered\":true", "\"platform\":\"linux\"");

        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "autostart", "badaction", "--platform", "windows", "--executable", exePath.toString()),
            "INVALID_REQUEST",
            "autostart requires action 'register' or 'unregister'"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "autostart", "register", "--platform", "darwin", "--executable", exePath.toString()),
            "INVALID_REQUEST",
            "Unsupported --platform"
        );

        // Origin & token resolution boundary checks on upload (provide valid token for origin checks so origin guards run directly)
        Path sampleUpload = tempDir.resolve("sample.bin");
        java.nio.file.Files.writeString(sampleUpload, "payload");
        Path emptyTokFile = tempDir.resolve("empty.tok");
        java.nio.file.Files.writeString(emptyTokFile, "  \n");
        Environment bareEnv = testEnv(Map.of());
        Environment tokenEnv = testEnv(Map.of("OPERMAND_DEVICE_TOKEN", "valid-upload-token-123"));
        assertCliError(
            invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
                "upload", "--origin", "https://example.com", "--operation-key", "k1", "--file", sampleUpload.toString()),
            "INVALID_REQUEST",
            "Missing authentication token"
        );
        InvocationResult uploadUserinfo = invoke(tokenEnv, InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "https://user:SECRET_UPLOAD_PASS@example.com", "--operation-key", "k1", "--file", sampleUpload.toString());
        assertCliError(uploadUserinfo, "INVALID_REQUEST", "Origin must not contain userinfo, query, or fragment");
        assertThat(uploadUserinfo.err).doesNotContain("SECRET_UPLOAD_PASS");
        assertCliError(
            invoke(tokenEnv, InputStream.nullInputStream(), new StubTransport(),
                "upload", "--origin", "ftp://example.com", "--operation-key", "k1", "--file", sampleUpload.toString()),
            "INVALID_REQUEST",
            "Origin must use https"
        );
        assertCliError(
            invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
                "upload", "--origin", "http://[::1]:8080", "--operation-key", "k1", "--file", sampleUpload.toString(),
                "--token-file", emptyTokFile.toString()),
            "INVALID_REQUEST",
            "Token file is empty"
        );
        assertCliError(
            invoke(bareEnv, InputStream.nullInputStream(), new StubTransport(),
                "upload", "--origin", "http://[::1]:8080", "--operation-key", "k1", "--file", sampleUpload.toString(),
                "--token-file", tempDir.resolve("missing.tok").toString()),
            "INVALID_REQUEST",
            "Expected existing regular file"
        );
        assertCliError(
            invoke(bareEnv, new ByteArrayInputStream("  ".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
                "upload", "--origin", "https://bridge.internal", "--operation-key", "k1", "--file", sampleUpload.toString(),
                "--token-stdin"),
            "INVALID_REQUEST",
            "No token received on stdin"
        );

        // LOCALAPPDATA default inbox path resolution
        Environment localAppDataEnv = testEnv(Map.of("LOCALAPPDATA", tempDir.resolve("localappdata").toString()));
        assertThat(invoke(localAppDataEnv, InputStream.nullInputStream(), new StubTransport(),
            "watch", "req-none", "--host", "codex", "--session", "s1").exitCode).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0085")
    @Test
    @DisplayName("Server watch mode long-polls until terminal, records notice with summary, and PostToolUse auto-spawns deduplicated watcher without leaking tokens")
    void serverWatchAndPostToolUseAutoSpawn(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("server-watch.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar-placeholder", StandardCharsets.UTF_8);
        String opId = "b".repeat(48);
        String opKey = "auto-watch-key-0001";

        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "BRIDGE_DEVICE_TOKEN", "secret-device-token-never-in-argv",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        // 1. Server watch mode transitions pending -> failed (exitCode=2) and records into inbox
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        io.github.jaeseongs95.opermand.client.watch.OperationObserver observer =
            createPendingThenFailedObserver(opId, opKey, polls);

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ClientCommand watchCmd = createWatchCommand(env, outBuf, observer);
        int watchExit = watchCmd.run(new String[] {
            "--inbox", inboxFile.toString(),
            "watch", opId, "--host", "claude-code", "--session", "cc-live", "--poll-wait-ms", "5000"
        });
        assertThat(watchExit).isZero();
        String watchOut = outBuf.toString(StandardCharsets.UTF_8);
        assertThat(watchOut).contains("\"mode\":\"server\"", "\"reachedTerminal\":true", "\"outcome\":\"FAILED\"", "\"exitCode\":2");
        assertThat(watchOut).contains("Call observe(id=" + opId + ", includeOutput=true)");
        assertThat(watchOut).doesNotContain("secret-device-token-never-in-argv");

        // Claude --wait hook immediately wakes with exit code 2
        InvocationResult wake = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(), "--host", "claude-code", "--session", "cc-live", "--wait", "--wait-timeout-ms", "100"
        );
        assertThat(wake.exitCode).isEqualTo(2);
        assertThat(wake.err).contains("\"outcome\":\"FAILED\"", "\"summary\":");

        // 2. PostToolUse hook auto-spawns detached watcher for pending submit response (and Antigravity call_mcp_tool)
        java.util.List<java.util.List<String>> spawnedCommands = new java.util.ArrayList<>();
        java.util.List<AutoCloseable> heldWatcherLocks = new java.util.ArrayList<>();
        long currentPid = ProcessHandle.current().pid();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recordingRunner =
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override
                public CommandResult run(java.util.List<String> command) {
                    return new CommandResult(0, "", "");
                }

                @Override
                public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                    spawnedCommands.add(command);
                    acquireSimulatedWatcherLock(command, heldWatcherLocks);
                    return currentPid;
                }
            };

        String submitHookStdin = """
            {
              "session_id": "agy-1",
              "hook_event_name": "PostToolUse",
              "tool_name": "call_mcp_tool",
              "tool_input": {"ServerName": "primary_mcp", "ToolName": "ssh-approval-bridge_submit"},
              "tool_response": {
                "content": [
                  {"type": "text", "text": "{\\"contractVersion\\":\\"3.0\\",\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"operationKey\\":\\"%s\\",\\"targetId\\":\\"default\\",\\"state\\":\\"pending\\"},\\"error\\":null}"}
                ]
              }
            }
            """.formatted(opId, opKey);

        try {
            InvocationResult post1 = invokeWithRunner(env,
                new ByteArrayInputStream(submitHookStdin.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(),
                recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity"
            );
            assertThat(post1.exitCode).isZero();
            assertThat(spawnedCommands).hasSize(1);
            assertThat(spawnedCommands.getFirst()).contains("watch", opId, "--host", "antigravity", "--session", "agy-1", "--origin", "https://approve.example.test");
            assertThat(String.join(" ", spawnedCommands.getFirst())).doesNotContain("secret-device-token-never-in-argv", "--token");

            // Second PostToolUse for same pending op does NOT spawn duplicate watcher while kernel alive lock is held
            InvocationResult post2 = invokeWithRunner(env,
                new ByteArrayInputStream(submitHookStdin.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(),
                recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity"
            );
            assertThat(post2.exitCode).isZero();
            assertThat(spawnedCommands).hasSize(1);

            // Terminal operation response does NOT spawn watcher
            String terminalHookStdin = """
                {
                  "session_id": "agy-2",
                  "hook_event_name": "PostToolUse",
                  "tool_name": "mcp__ssh-approval-bridge__observe",
                  "tool_response": {
                    "structuredContent": {"ok": true, "data": {"id": "%s", "state": "completed"}}
                  }
                }
                """.formatted("c".repeat(48));
            InvocationResult postTerminal = invokeWithRunner(env,
                new ByteArrayInputStream(terminalHookStdin.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(),
                recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "codex"
            );
            assertThat(postTerminal.exitCode).isZero();
            assertThat(spawnedCommands).hasSize(1);
        } finally {
            closeAll(heldWatcherLocks);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0086")
    @Test
    @DisplayName("Supports real Antigravity camelCase PostToolUse by operationKey and injectSteps/Stop output contracts")
    void handlesAntigravityRealHookInputAndOutputContracts(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("inbox.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        StandardEnvironment env = testEnv(Map.of(
            "BRIDGE_ORIGIN", "https://approve.example.test",
            "OPERMAND_DEVICE_TOKEN", "secret-ag-device-token",
            "OPERMAND_CLIENT_JAR", fakeJar.toString()
        ));

        java.util.List<java.util.List<String>> spawned = new java.util.ArrayList<>();
        java.util.List<AutoCloseable> heldWatcherLocks = new java.util.ArrayList<>();
        long currentPid = ProcessHandle.current().pid();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recordingRunner =
            new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
                @Override
                public CommandResult run(java.util.List<String> command) {
                    return new CommandResult(0, "", "");
                }

                @Override
                public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                    spawned.add(command);
                    acquireSimulatedWatcherLock(command, heldWatcherLocks);
                    return currentPid;
                }
            };

        String convId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        String opKeyObj = "ag-live-submit-obj-0001";
        String opKeyStr = "ag-live-submit-str-0002";
        String opKeyEager = "ag-live-submit-egr-0003";

        // 1. Real Antigravity PostToolUse with object Arguments and NO tool_response
        String agPostObj = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_01",
                "name": "call_mcp_tool",
                "args": {
                  "ServerName": "staging_mcp",
                  "ToolName": "ssh-test_submit",
                  "Arguments": {
                    "kind": "command",
                    "command": "echo ok",
                    "operationKey": "%s",
                    "target": "default"
                  }
                }
              }
            }
            """.formatted(convId, opKeyObj);
        try {
            InvocationResult r1 = invokeWithRunner(env,
                new ByteArrayInputStream(agPostObj.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            );
            assertThat(r1.exitCode).isZero();
            assertThat(r1.out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(1);
            assertThat(spawned.getFirst()).contains("watch", "--host", "antigravity", "--session", convId, "--operation-key", opKeyObj, "--target", "default");

            // Duplicate call with same operationKey does not respawn while kernel alive lock is held
            InvocationResult r1Dup = invokeWithRunner(env,
                new ByteArrayInputStream(agPostObj.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            );
            assertThat(r1Dup.exitCode).isZero();
            assertThat(r1Dup.out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(1);

            // 2. Real Antigravity PostToolUse with JSON-string Arguments
            String agPostStr = """
                {
                  "conversationId": "%s",
                  "hookEventName": "PostToolUse",
                  "toolCall": {
                    "id": "toolu_02",
                    "name": "call_mcp_tool",
                    "args": {
                      "ServerName": "primary_mcp",
                      "ToolName": "ssh-approval-bridge_submit",
                      "Arguments": "{\\"operationKey\\":\\"%s\\",\\"target\\":\\"prod-a\\"}"
                    }
                  }
                }
                """.formatted(convId, opKeyStr);
            InvocationResult r2 = invokeWithRunner(env,
                new ByteArrayInputStream(agPostStr.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            );
            assertThat(r2.exitCode).isZero();
            assertThat(r2.out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(2);
            assertThat(spawned.get(1)).contains("--operation-key", opKeyStr, "--target", "prod-a");

            // 3. Eager MCP tool (mcp:<server>:<tool>) with operationKey directly under toolCall.args
            String agPostEager = """
                {
                  "conversationId": "%s",
                  "hookEventName": "PostToolUse",
                  "toolCall": {
                    "id": "toolu_03",
                    "name": "mcp:staging_mcp:ssh-test_submit",
                    "args": {
                      "operationKey": "%s"
                    }
                  }
                }
                """.formatted(convId, opKeyEager);
            InvocationResult r3 = invokeWithRunner(env,
                new ByteArrayInputStream(agPostEager.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            );
            assertThat(r3.exitCode).isZero();
            assertThat(r3.out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(3);
            assertThat(spawned.get(2)).contains("--operation-key", opKeyEager);

            // 4. Failed tool call (error present) or non-submit observe call must NOT spawn watcher
            String agPostErr = """
                {
                  "conversationId": "%s",
                  "hookEventName": "PostToolUse",
                  "error": "HTTP 502",
                  "toolCall": {
                    "id": "toolu_04",
                    "name": "call_mcp_tool",
                    "args": {"ServerName": "staging_mcp", "ToolName": "ssh-test_submit", "Arguments": {"operationKey": "ag-live-submit-err-0004"}}
                  }
                }
                """.formatted(convId);
            assertThat(invokeWithRunner(env,
                new ByteArrayInputStream(agPostErr.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            ).out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(3);

            String agPostObserve = """
                {
                  "conversationId": "%s",
                  "hookEventName": "PostToolUse",
                  "toolCall": {
                    "id": "toolu_05",
                    "name": "call_mcp_tool",
                    "args": {"ServerName": "staging_mcp", "ToolName": "ssh-test_observe", "Arguments": {"operationKey": "ag-live-observe-ign-0005"}}
                  }
                }
                """.formatted(convId);
            assertThat(invokeWithRunner(env,
                new ByteArrayInputStream(agPostObserve.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recordingRunner,
                "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
            ).out.trim()).isEqualTo("{}");
            assertThat(spawned).hasSize(3);
        } finally {
            closeAll(heldWatcherLocks);
        }

        // 5. Empty inbox PreInvocation and Stop both emit valid empty JSON {}
        String preStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"PreInvocation\"}";
        InvocationResult emptyPre = invoke(env, new ByteArrayInputStream(preStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PreInvocation");
        assertThat(emptyPre.exitCode).isZero();
        assertThat(emptyPre.out.trim()).isEqualTo("{}");

        String stopStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"continuationActive\":false}";
        InvocationResult emptyStop = invoke(env, new ByteArrayInputStream(stopStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(emptyStop.exitCode).isZero();
        assertThat(emptyStop.out.trim()).isEqualTo("{}");

        // 6. Record a terminal notice for conversationId -> PreInvocation injects systemMessage, Stop continues once, Stop with continuationActive=true yields {}
        String opId = "f".repeat(48);
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "antigravity", "--session", convId,
            "--request-id", opId, "--operation-key", opKeyObj, "--target", "default",
            "--receipt", "rcpt-ag-1", "--claim", "clm-ag-1", "--outcome", "COMPLETED", "--exit-code", "0"
        ).exitCode).isZero();

        InvocationResult preWithNotice = invoke(env, new ByteArrayInputStream(preStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PreInvocation");
        assertThat(preWithNotice.exitCode).isZero();
        JsonNode preJson = JSON.readTree(preWithNotice.out);
        assertThat(preJson.path("injectSteps").isArray()).isTrue();
        String sysMsg = preJson.path("injectSteps").get(0).path("systemMessage").path("systemMessage").stringValue();
        assertThat(sysMsg)
            .contains("[Opermand completion notice]", opId, opKeyObj, "COMPLETED", "exitCode=0", "rcpt-ag-1", "clm-ag-1", convId);

        InvocationResult stopContinue = invoke(env, new ByteArrayInputStream(stopStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(stopContinue.exitCode).isZero();
        JsonNode stopJson = JSON.readTree(stopContinue.out);
        assertThat(stopJson.path("decision").stringValue()).isEqualTo("continue");
        assertThat(stopJson.path("reason").stringValue()).contains("[Opermand completion notice]", opId, "rcpt-ag-1");

        String stopContTrue = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"continuationActive\":true}";
        InvocationResult stopGuard = invoke(env, new ByteArrayInputStream(stopContTrue.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop");
        assertThat(stopGuard.exitCode).isZero();
        assertThat(stopGuard.out.trim()).isEqualTo("{}");

        // 7. Antigravity PostInvocation suppresses duplicate injection; Stop guards USER_CANCELED / fullyIdle=false / error
        String postInvStdin = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"PostInvocation\"}";
        assertThat(invoke(env, new ByteArrayInputStream(postInvStdin.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostInvocation").out.trim())
            .isEqualTo("{}");
        String stopCanceled = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"terminationReason\":\"USER_CANCELED\"}";
        assertThat(invoke(env, new ByteArrayInputStream(stopCanceled.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop").out.trim())
            .isEqualTo("{}");
        String stopNotIdle = "{\"conversationId\":\"" + convId + "\",\"hookEventName\":\"Stop\",\"fullyIdle\":false}";
        assertThat(invoke(env, new ByteArrayInputStream(stopNotIdle.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "Stop").out.trim())
            .isEqualTo("{}");

        // 8. --wake-executable propagates to detached watcher and invalid operationKey is ignored
        Path wakeBin = tempDir.resolve("wake-bin.exe");
        Files.writeString(wakeBin, "bin", StandardCharsets.UTF_8);
        String agPostWake = """
            {
              "conversationId": "%s",
              "hookEventName": "PostToolUse",
              "toolCall": {
                "id": "toolu_06",
                "name": "call_mcp_tool",
                "args": {"ServerName": "staging_mcp", "ToolName": "ssh-test_submit", "Arguments": {"operationKey": "ag-live-wake-prop-0006"}}
              }
            }
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(agPostWake.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse", "--wake-executable", wakeBin.toString()
        ).exitCode).isZero();
        assertThat(spawned).hasSize(4);
        assertThat(spawned.get(3)).contains("--wake-executable", wakeBin.toString());

        String shortKeyPost = """
            {"conversationId":"%s","hookEventName":"PostToolUse","toolCall":{"name":"call_mcp_tool","args":{"ServerName":"staging_mcp","ToolName":"ssh-test_submit","Arguments":{"operationKey":"too-short"}}}}
            """.formatted(convId);
        assertThat(invokeWithRunner(env,
            new ByteArrayInputStream(shortKeyPost.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recordingRunner,
            "--inbox", inboxFile.toString(), "--host", "antigravity", "--event", "PostToolUse"
        ).out.trim()).isEqualTo("{}");
        assertThat(spawned).hasSize(4);

        // 9. Codex/Claude Stop with stop_hook_active=true outputs nothing (loop guard)
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", convId,
            "--request-id", opId, "--receipt", "rcpt-cx-1", "--claim", "clm-cx-1", "--outcome", "DENIED", "--exit-code", "-1"
        ).exitCode).isZero();
        String cxStopBlocked = "{\"session_id\":\"" + convId + "\",\"hook_event_name\":\"Stop\",\"stop_hook_active\":true}";
        assertThat(invoke(env, new ByteArrayInputStream(cxStopBlocked.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex").out).isBlank();
        String cxUps = "{\"session_id\":\"" + convId + "\",\"hook_event_name\":\"UserPromptSubmit\"}";
        InvocationResult cxUpsRes = invoke(env, new ByteArrayInputStream(cxUps.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(cxUpsRes.out).contains("\"hookSpecificOutput\"", "\"hookEventName\":\"UserPromptSubmit\"", "DENIED", "rcpt-cx-1");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0087")
    @Test
    @DisplayName("Covers doctor route/daemon status, watch --route validation, autostart register/unregister, waiter FileLock slot, and daemon-backed ack")
    void doctorWatchRouteAutostartAndDaemonAckBoundaries(@TempDir Path tempDir) throws Exception {
        Path stateDir = tempDir.resolve("state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        Path tokFile = tempDir.resolve("prod.tok");
        Files.writeString(tokFile, "prod-secret-tok\n", StandardCharsets.UTF_8);
        Path fakeCf = tempDir.resolve("cloudflared.exe");
        Files.writeString(fakeCf, "bin", StandardCharsets.UTF_8);
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);

        Path watchCfg = tempDir.resolve("watch-routes.json");
        Files.writeString(watchCfg, """
            {
              "routes": [
                {
                  "name": "prod",
                  "origin": "https://prod.example.test",
                  "tokenFile": "%s",
                  "cloudflared": "%s",
                  "servers": ["primary_mcp"]
                },
                {
                  "name": "missing-tok",
                  "origin": "https://missing.example.test",
                  "tokenEnv": "OPERMAND_DEV_ROUTE_TOKEN",
                  "servers": ["missing_mcp"]
                }
              ]
            }
            """.formatted(
                tokFile.toString().replace("\\", "\\\\"),
                fakeCf.toString().replace("\\", "\\\\")
            ), StandardCharsets.UTF_8);

        StandardEnvironment env = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "HOME", tempDir.toString()
        ));

        // 1. watch --route error boundaries
        assertCliError(
            invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
                "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(), "--route", "prod"),
            "INVALID_REQUEST",
            "--route requires --watch-config"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(),
                "--watch-config", watchCfg.toString(), "--route", "unknown"),
            "INVALID_REQUEST",
            "Unknown watch route: unknown"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "watch", "a".repeat(48), "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString(),
                "--watch-config", watchCfg.toString(), "--route", "missing-tok"),
            "INVALID_REQUEST",
            "Missing authentication token for watch route: missing-tok"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "watch", "--host", "codex", "--session", "s1", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "Missing required option: <requestId> or --operation-key"
        );

        // 2. autostart register & unregister on windows/linux and invalid action/platform refusals
        java.util.List<java.util.List<String>> cmds = new java.util.ArrayList<>();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner mockRunner = new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
            @Override
            public CommandResult run(java.util.List<String> command) {
                cmds.add(command);
                return new CommandResult(0, "ok", "");
            }

            @Override
            public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                cmds.add(command);
                return 4242L;
            }
        };
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "register", "--platform", "windows", "--executable", fakeJar.toString(), "--name", "opermand-daemon"
        ).exitCode).isZero();
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "unregister", "--platform", "windows", "--executable", fakeJar.toString(), "--name", "opermand-daemon"
        ).exitCode).isZero();
        assertThat(invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
            "autostart", "register", "--platform", "linux", "--executable", fakeJar.toString(), "--workdir", tempDir.toString()
        ).exitCode).isZero();
        assertCliError(
            invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "autostart", "invalid", "--platform", "windows", "--executable", fakeJar.toString()),
            "INVALID_REQUEST",
            "autostart requires action 'register' or 'unregister'"
        );
        assertCliError(
            invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "autostart", "register", "--platform", "beos", "--executable", fakeJar.toString()),
            "INVALID_REQUEST",
            "Unsupported --platform"
        );

        // 3. SessionStart skips launch cleanly when running unpacked classes (no JAR), auto-launches when JAR exists, and skips when daemon is running
        String sessStart = "{\"session_id\":\"s-auto\",\"hook_event_name\":\"SessionStart\"}";
        assertThat(invokeWithRunner(testEnv(Map.of("HOME", tempDir.toString())),
            new ByteArrayInputStream(sessStart.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), mockRunner,
            "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(), "--watch-config", watchCfg.toString(), "--host", "codex"
        ).exitCode).isZero();
        int beforeCmds = cmds.size();
        assertThat(invokeWithRunner(env, new ByteArrayInputStream(sessStart.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), mockRunner,
            "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(), "--watch-config", watchCfg.toString(), "--host", "codex"
        ).exitCode).isZero();
        assertThat(cmds.size()).isGreaterThan(beforeCmds);

        // Start a real in-process ResidentDaemon and test doctor + daemon-only ack + PostToolUse daemon watch registration
        io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig loadedCfg =
            io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig.load(watchCfg, JSON);
        assertThat(loadedCfg.matchTool("call_mcp_tool", "primary_mcp", "submit"))
            .isPresent()
            .get()
            .extracting(io.github.jaeseongs95.opermand.client.watch.WatchRouteConfig.Route::name)
            .isEqualTo("prod");
        assertThat(loadedCfg.matchTool("call_mcp_tool", "unknown_mcp", "submit")).isEmpty();
        io.github.jaeseongs95.opermand.client.watch.OperationObserver stubObs = new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
            @Override
            public ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs) {
                return new ObservedOperation(requestId, null, "srv-1", "RUNNING", null, null, null, true);
            }

            @Override
            public ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs) {
                return new ObservedOperation("b".repeat(48), operationKey, "srv-1", "RUNNING", null, null, null, true);
            }
        };
        org.springframework.core.task.SimpleAsyncTaskExecutor exec = new org.springframework.core.task.SimpleAsyncTaskExecutor("cli-daemon-");
        exec.setVirtualThreads(true);
        try (exec;
             io.github.jaeseongs95.opermand.client.daemon.ResidentDaemon daemon =
                 io.github.jaeseongs95.opermand.client.daemon.ResidentDaemon.tryStart(
                     stateDir, loadedCfg, stubObs,
                     new io.github.jaeseongs95.opermand.client.watch.CompletionWaker(env, JSON, mockRunner),
                     null, env, FIXED_CLOCK, new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem(), exec, JSON
                 ).orElseThrow()) {

            InvocationResult docLive = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(),
                "--watch-config", watchCfg.toString(), "--cloudflared", fakeCf.toString(), "--host", "antigravity", "doctor"
            );
            assertThat(docLive.exitCode).isZero();
            JsonNode docJson = JSON.readTree(docLive.out);
            assertThat(docJson.path("daemonRunning").asBoolean()).isTrue();
            assertThat(docJson.path("routes")).hasSize(2);
            assertThat(docJson.path("routes").get(0).path("tokenConfigured").asBoolean()).isTrue();
            assertThat(docJson.path("routes").get(1).path("tokenConfigured").asBoolean()).isFalse();

            // Record notice directly in daemon store (not in legacy file inbox) and ack via CLI
            io.github.jaeseongs95.opermand.client.daemon.DaemonStateStore.RecordOutcome rec =
                daemon.store().recordTerminalNotice("prod", "codex", "s-daemon", "c".repeat(48), null, "srv-1", "COMPLETED", 0);
            InvocationResult ackRes = invokeWithRunner(env, InputStream.nullInputStream(), new StubTransport(), mockRunner,
                "--inbox", inboxFile.toString(), "--state-dir", stateDir.toString(),
                "ack", "--host", "codex", "--session", "s-daemon",
                "--receipt", rec.notice().receipt(), "--claim", rec.notice().claim()
            );
            assertThat(ackRes.exitCode).isZero();
            assertThat(ackRes.out).contains("\"acked\":true");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0088")
    @Test
    @DisplayName("Covers hook tool_response envelope variants, token source validation, origin guards, waiter FileLock slots, and custom event output")
    void hookEnvelopesTokenSourcesWaiterSlotsAndCustomEventBoundaries(@TempDir Path tempDir) throws Exception {
        Path inboxFile = tempDir.resolve("env-state").resolve("completion-inbox.jsonl");
        Path fakeJar = tempDir.resolve("opermand-client.jar");
        Files.writeString(fakeJar, "jar", StandardCharsets.UTF_8);
        Path goodTok = tempDir.resolve("good.tok");
        Files.writeString(goodTok, "file-tok-123\n", StandardCharsets.UTF_8);
        Path emptyTok = tempDir.resolve("empty.tok");
        Files.writeString(emptyTok, "   \n", StandardCharsets.UTF_8);

        java.util.List<java.util.List<String>> spawned = new java.util.ArrayList<>();
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner recRunner = new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
            @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                spawned.add(command);
                return 7000L + spawned.size();
            }
        };

        // 1. Token resolution boundaries: --token-file (valid/empty/missing), --token-stdin (valid/empty), --token-env (valid/invalid/unset)
        StandardEnvironment env = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "http://127.0.0.1:8080",
            "OPERMAND_STAGING_DEVICE_TOKEN", "env-tok-val"
        ));
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-file", goodTok.toString()).out).contains("\"tokenConfigured\":true");
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--token-file", emptyTok.toString()),
            "INVALID_REQUEST",
            "Token file is empty"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--token-file", tempDir.resolve("missing.tok").toString()),
            "INVALID_REQUEST",
            "Expected existing regular file"
        );
        assertThat(invoke(env, new ByteArrayInputStream("stdin-tok-1\n".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-stdin").out).contains("\"tokenConfigured\":true");
        assertCliError(
            invoke(env, new ByteArrayInputStream("  \n".getBytes(StandardCharsets.UTF_8)), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--token-stdin"),
            "INVALID_REQUEST",
            "No token received on stdin"
        );
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-env", "OPERMAND_STAGING_DEVICE_TOKEN").out).contains("\"tokenConfigured\":true");
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--token-env", "OPERMAND_DEV_ROUTE_TOKEN").out).contains("\"tokenConfigured\":false");
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--token-env", "bad-var-name"),
            "INVALID_REQUEST",
            "Invalid --token-env variable name"
        );

        // 2. Origin boundaries: localhost, [::1], remote http rejected, https missing host rejected, fragment rejected
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http://localhost:8080").exitCode).isZero();
        assertThat(invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "http://[::1]:8080").exitCode).isZero();
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--origin", "http://remote.example.test"),
            "INVALID_REQUEST",
            "Non-loopback origins must use https"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--origin", "https:///no-host"),
            "INVALID_REQUEST",
            "Origin must include a host"
        );
        assertCliError(
            invoke(env, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--origin", "https://portal.example.test#frag"),
            "INVALID_REQUEST",
            "Origin must not contain userinfo, query, or fragment"
        );

        // 3. Hook tool_response envelope variants: stringified JSON, structuredContent.data.request, content[].text, and ignored non-pending/invalid shapes
        String id1 = "1".repeat(48);
        String id2 = "2".repeat(48);
        String id3 = "3".repeat(48);
        StandardEnvironment watchEnv = testEnv(Map.of(
            "OPERMAND_CLIENT_JAR", fakeJar.toString(),
            "BRIDGE_ORIGIN", "https://portal.example.test",
            "OPERMAND_DEVICE_TOKEN", "dev-tok-1"
        ));
        String stringResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"mcp_portal:submit","tool_response":"{\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"state\\":\\"PENDING\\",\\"targetId\\":\\"srv-1\\"}}"}
            """.formatted(id1);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(stringResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();

        String structResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"mcp:opermand/files","tool_result":{"structuredContent":{"ok":true,"data":{"request":{"id":"%s","state":"PENDING","operationKey":"struct_op_key_0001"}}}}}
            """.formatted(id2);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(structResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();

        String contentTextResp = """
            {"session_id":"s-env","hook_event_name":"PostToolUse","tool_name":"call_mcp_tool","tool_input":{"server_name":"portal_srv","tool_name":"opermand.submit"},"response":{"content":[{"type":"text","text":"{\\"ok\\":true,\\"data\\":{\\"id\\":\\"%s\\",\\"state\\":\\"RUNNING\\"}}"}]}}
            """.formatted(id3);
        assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(contentTextResp.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();
        assertThat(spawned).hasSize(3);

        // Ignored responses: ok:false, terminal COMPLETED, invalid state, bad id, non-object array -> no new watch spawned
        for (String ignored : java.util.List.of(
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":false,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"PENDING\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"COMPLETED\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"" + "4".repeat(48) + "\",\"state\":\"BOGUS_STATE\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"ok\":true,\"data\":{\"id\":\"short\",\"state\":\"PENDING\"}}}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":[1,2,3]}",
            "{\"session_id\":\"s-env\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{}}"
        )) {
            assertThat(invokeWithRunner(watchEnv, new ByteArrayInputStream(ignored.getBytes(StandardCharsets.UTF_8)),
                new StubTransport(), recRunner, "--inbox", inboxFile.toString(), "--host", "codex").exitCode).isZero();
        }
        assertThat(spawned).hasSize(3);

        // 4. Custom non-standard hook event emits generic JSON notices payload & corrupt/live waiter slot PID handling
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", inboxFile.toString(), "--host", "codex", "--session", "s-custom",
            "--request-id", id1, "--receipt", "r-cust", "--claim", "c-cust"
        ).exitCode).isZero();
        InvocationResult customEvent = invoke(watchEnv,
            new ByteArrayInputStream("{\"session_id\":\"s-custom\",\"hook_event_name\":\"Notification\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--inbox", inboxFile.toString(), "--host", "codex");
        assertThat(customEvent.exitCode).isZero();
        assertThat(customEvent.out).contains("\"host\":\"codex\"", "\"event\":\"Notification\"", "\"notices\"");

        // Stale legacy waiter PID file (even containing a live parent PID) must NOT skip --wait;
        // live OS FileLock on wait-<hash>.lock skips duplicate concurrent waiters and recovers immediately on release.
        Path waitSlotInbox = tempDir.resolve("wait-slot-dir").resolve("inbox.jsonl");
        String hash = new Sha256Digester().digestUtf8("claude-code|s-wait-slot").hex().substring(0, 24);
        Path waitersDir = waitSlotInbox.getParent().resolve("waiters");
        Files.createDirectories(waitersDir);
        Path legacyPid = waitersDir.resolve("wait-" + hash + ".pid");
        long parentPid = ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(ProcessHandle.current().pid());
        Files.writeString(legacyPid, Long.toString(parentPid), StandardCharsets.UTF_8);

        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "record", "--inbox", waitSlotInbox.toString(), "--host", "claude-code", "--session", "s-wait-slot",
            "--request-id", "e".repeat(48), "--receipt", "r-wait", "--claim", "c-wait"
        ).exitCode).isZero();

        Path lockFile = waitersDir.resolve("wait-" + hash + ".lock");
        try (java.nio.channels.FileChannel heldCh = java.nio.channels.FileChannel.open(
                lockFile, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock heldLock = heldCh.tryLock()) {
            assertThat(heldLock).isNotNull();
            long skipStart = System.nanoTime();
            InvocationResult skippedWait = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "--inbox", waitSlotInbox.toString(), "--host", "claude-code", "--session", "s-wait-slot", "--wait", "--wait-timeout-ms", "5000");
            long skipElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - skipStart);
            assertThat(skippedWait.exitCode).isZero();
            assertThat(skipElapsedMs).isLessThan(1_000L);
        }
        // Once the OS lock is released, --wait ignores the stale legacy .pid file and delivers the pending notice (exit 2).
        InvocationResult afterReleaseWait = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", waitSlotInbox.toString(), "--host", "claude-code", "--session", "s-wait-slot", "--wait", "--wait-timeout-ms", "200");
        assertThat(afterReleaseWait.exitCode).isEqualTo(2);
        assertThat(afterReleaseWait.err).contains("\"pendingCount\":1");

        // 5. CLI/flag/subcommand error boundaries: --token forbidden, unknown flag, missing flag value,
        // --token-stdin in hook mode, --wait without session, relay unsupported host, autostart validation,
        // watch --route without config / unknown route, and default inbox env resolution order.
        InvocationResult tokenSpaceRejected = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--token", "leaked-token-secret-xyz");
        assertThat(tokenSpaceRejected.exitCode).isEqualTo(1);
        assertThat(tokenSpaceRejected.err)
            .contains("INVALID_REQUEST")
            .contains("Passing --token via process arguments is forbidden")
            .doesNotContain("leaked-token-secret-xyz");
        assertThat(tokenSpaceRejected.out).doesNotContain("leaked-token-secret-xyz");
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--no-such-flag"),
            "INVALID_REQUEST",
            "Unknown flag: --no-such-flag"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--origin"),
            "INVALID_REQUEST",
            "Missing value for --origin"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "--host", "codex", "--token-stdin", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "--token-stdin cannot be combined with hook mode stdin"
        );
        assertThat(invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "--host", "claude-code", "--wait", "--wait-timeout-ms", "10", "--inbox", inboxFile.toString()).exitCode).isZero();
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "relay", "--host", "codex", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "relay currently supports --host antigravity only"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "autostart", "badaction", "--platform", "linux", "--executable", fakeJar.toString()),
            "INVALID_REQUEST",
            "autostart requires action 'register' or 'unregister'"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "autostart", "register", "--platform", "solaris", "--executable", fakeJar.toString()),
            "INVALID_REQUEST",
            "Unsupported --platform"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "watch", id1, "--host", "codex", "--session", "s-r", "--route", "prod", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "--route requires --watch-config"
        );

        Path cfgFile = tempDir.resolve("routes-bound.json");
        Files.writeString(cfgFile, "{\"routes\":[{\"name\":\"prod\",\"origin\":\"https://prod.example.test\",\"tokenEnv\":\"OPERMAND_TEST_ROUTE_TOKEN\"}]}", StandardCharsets.UTF_8);
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "watch", id1, "--host", "codex", "--session", "s-r", "--watch-config", cfgFile.toString(), "--route", "unknown", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "Unknown watch route: unknown"
        );
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "watch", id1, "--host", "codex", "--session", "s-r", "--watch-config", cfgFile.toString(), "--route", "prod", "--inbox", inboxFile.toString()),
            "INVALID_REQUEST",
            "Missing authentication token for watch route: prod"
        );

        // Origin rejections: userinfo, query string, non-http scheme (and never echo credentials)
        InvocationResult badUserinfoOrigin = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "https://user:SECRET_PASS_99@portal.example.test");
        assertCliError(badUserinfoOrigin, "INVALID_REQUEST", "Origin must not contain userinfo, query, or fragment");
        assertThat(badUserinfoOrigin.err).doesNotContain("SECRET_PASS_99");
        InvocationResult badQueryOrigin = invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
            "doctor", "--inbox", inboxFile.toString(), "--origin", "https://portal.example.test?token=SECRET_Q_99");
        assertCliError(badQueryOrigin, "INVALID_REQUEST", "Origin must not contain userinfo, query, or fragment");
        assertThat(badQueryOrigin.err).doesNotContain("SECRET_Q_99");
        assertCliError(
            invoke(watchEnv, InputStream.nullInputStream(), new StubTransport(),
                "doctor", "--inbox", inboxFile.toString(), "--origin", "ftp://127.0.0.1:21"),
            "INVALID_REQUEST",
            "Origin must use https"
        );

        // Default inbox path fallback order: LOCALAPPDATA -> XDG_STATE_HOME -> HOME -> error when all absent
        assertThat(invoke(testEnv(Map.of("LOCALAPPDATA", tempDir.resolve("lad").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertThat(invoke(testEnv(Map.of("XDG_STATE_HOME", tempDir.resolve("xdg").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertThat(invoke(testEnv(Map.of("HOME", tempDir.resolve("home").toString())), InputStream.nullInputStream(), new StubTransport(),
            "doctor").out).contains("opermand-client");
        assertCliError(
            invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(), "doctor"),
            "INVALID_REQUEST",
            "Unable to determine default completion inbox location"
        );
    }

    private static StandardEnvironment testEnv(Map<String, Object> properties) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", properties));
        return env;
    }

    private static InvocationResult invoke(Environment env, InputStream in, UploadTransport transport, String... args) {
        return invokeWithRunner(env, in, transport, new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(), args);
    }

    private static InvocationResult invokeWithRunner(
        Environment env,
        InputStream in,
        UploadTransport transport,
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner runner,
        String... args
    ) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        ClientCommand cmd = new ClientCommand(
            env,
            JSON,
            FIXED_CLOCK,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            in,
            transport,
            new Sha256Digester(),
            runner
        );
        int code = cmd.run(args);
        return new InvocationResult(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0089")
    @Test
    @org.junit.jupiter.api.Tag("windows-only")
    @DisplayName("selectBackgroundJavaBinary rejects Windows NTFS junction ancestors and UNC/device paths without admin privileges")
    void selectBackgroundJavaBinaryRejectsWindowsJunctionAncestorAndUnsafePaths(@TempDir Path tempDir) throws Exception {
        Path outsideBin = tempDir.resolve("outside-bin");
        Files.createDirectories(outsideBin);
        Files.writeString(outsideBin.resolve("java.exe"), "bin", StandardCharsets.UTF_8);
        Files.writeString(outsideBin.resolve("javaw.exe"), "bin", StandardCharsets.UTF_8);

        Path juncBin = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createNtfsJunction(
            tempDir.resolve("junc-bin"),
            outsideBin
        );
        try {
            assertThat(ClientCommand.selectBackgroundJavaBinary(juncBin.resolve("java.exe"))).isNull();
            assertThat(ClientCommand.selectBackgroundJavaBinary(juncBin.resolve("javaw.exe"))).isNull();
        } finally {
            Files.deleteIfExists(juncBin);
        }

        // UNC, mixed-slash UNC, and reserved Windows device names must be rejected
        assertThat(ClientCommand.selectBackgroundJavaBinary(Path.of("\\\\127.0.0.1\\c$\\java.exe"))).isNull();
        assertThat(ClientCommand.selectBackgroundJavaBinary(tempDir.resolve("CON.exe"))).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0090")
    @Test
    @DisplayName("selectBackgroundJavaBinary rejects mixed-slash UNC and drive-relative paths even when getParent() is null")
    void selectBackgroundJavaBinaryRejectsUnsafeParentlessPaths() {
        for (String unsafe : java.util.List.of("\\\\host\\share", "//host/share", "\\/host/share", "/\\host\\share", "C:java.exe", "d:javaw.exe")) {
            Path parentless = (Path) java.lang.reflect.Proxy.newProxyInstance(
                Path.class.getClassLoader(),
                new Class<?>[] { Path.class },
                (_, method, _) -> switch (method.getName()) {
                    case "getParent" -> null;
                    case "toString" -> unsafe;
                    default -> throw new UnsupportedOperationException(method.getName());
                }
            );
            assertThat(ClientCommand.selectBackgroundJavaBinary(parentless)).as(unsafe).isNull();
            assertThat(ClientCommand.selectBackgroundJavaBinary(Path.of(unsafe))).as("real Path " + unsafe).isNull();
        }
        Path benignBare = Path.of("java");
        assertThat(ClientCommand.selectBackgroundJavaBinary(benignBare)).isEqualTo(benignBare);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0091")
    @Test
    @org.junit.jupiter.api.Tag("fs-links")
    @DisplayName("selectBackgroundJavaBinary rejects POSIX symlink ancestors and symlinked javaw")
    void selectBackgroundJavaBinaryRejectsPosixSymlinkAncestor(@TempDir Path tempDir) throws Exception {
        Path outsideBin = tempDir.resolve("outside-bin");
        Files.createDirectories(outsideBin);
        Files.writeString(outsideBin.resolve("java"), "bin", StandardCharsets.UTF_8);
        Path linkBin = tempDir.resolve("link-bin");
        Files.createSymbolicLink(linkBin, outsideBin);
        try {
            assertThat(ClientCommand.selectBackgroundJavaBinary(linkBin.resolve("java"))).isNull();
        } finally {
            Files.deleteIfExists(linkBin);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0092")
    @Test
    @DisplayName("ClientCommand uses monotonic nanoClock immune to wall-clock jumps and bounds daemon --stop timeout cleanly")
    void daemonWaitNextIsImmuneToWallClockJumpAndDaemonStopTimesOutCleanly(@TempDir Path tempDir) throws Exception {
        Path stateDir = tempDir.resolve("mono-state");
        Path inboxFile = stateDir.resolve("completion-inbox.jsonl");
        io.github.jaeseongs95.opermand.client.fs.SafeFilesystem fs =
            new io.github.jaeseongs95.opermand.client.fs.SafeFilesystem();
        java.util.concurrent.atomic.AtomicReference<Instant> wallNow =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-06T00:00:00Z"));
        Clock jumpingWallClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return wallNow.get(); }
        };
        java.util.concurrent.atomic.AtomicLong monoNanos = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);
        java.util.concurrent.atomic.AtomicInteger waitCalls = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.core.task.SimpleAsyncTaskExecutor exec =
            new org.springframework.core.task.SimpleAsyncTaskExecutor("mono-ipc-");
        exec.setVirtualThreads(true);

        try (exec;
             io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer mockSrv =
                 new io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer(stateDir, JSON, fs, exec, req -> {
                     String cmd = req.path("command").asString("");
                     if ("wait_next".equals(cmd)) {
                         int call = waitCalls.incrementAndGet();
                         if (call == 1) {
                             // Simulate a +120s NTP wall-clock jump forward during poll #1 while monotonic clock only advances 20ms
                             wallNow.set(wallNow.get().plusSeconds(120));
                             monoNanos.addAndGet(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20L));
                             return Map.of("ok", true, "currentSeq", 0L, "pending", java.util.List.of());
                         }
                         monoNanos.addAndGet(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20L));
                         return Map.of("ok", true, "currentSeq", 1L, "pending", java.util.List.of(Map.ofEntries(
                             Map.entry("receipt", "11111111-1111-4111-8111-111111111111"),
                             Map.entry("claim", "22222222-2222-4222-8222-222222222222"),
                             Map.entry("host", "claude-code"),
                             Map.entry("sessionId", "s-mono"),
                             Map.entry("requestId", "d".repeat(48)),
                             Map.entry("operationKey", "mono_clock_jump_op_0001"),
                             Map.entry("target", "srv-1"),
                             Map.entry("outcome", "COMPLETED"),
                             Map.entry("exitCode", 0),
                             Map.entry("terminal", true),
                             Map.entry("createdAt", "2026-12-06T00:00:01Z")
                         )));
                     }
                     if ("shutdown".equals(cmd)) {
                         // Deliberately stay alive without closing server to test daemon --stop timeout confirmation
                         return Map.of("ok", true, "stopping", true, "pid", ProcessHandle.current().pid());
                     }
                     return Map.of("ok", true);
                 })) {
            assertThat(mockSrv.transport()).isIn("unix", "loopback");
            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            ClientCommand waitCmd = new ClientCommand(
                testEnv(Map.of()),
                JSON,
                jumpingWallClock,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(),
                new StubTransport(),
                new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                    @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                    @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
                },
                new Sha256Digester(),
                new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
                _ -> {},
                50L,
                monoNanos::get
            );
            int waitExit = waitCmd.run(new String[]{
                "--host", "claude-code", "--session", "s-mono", "--wait", "--wait-timeout-ms", "500",
                "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()
            });
            assertThat(waitExit).isEqualTo(2);
            assertThat(waitCalls.get()).isEqualTo(2);
            assertThat(errBuf.toString(StandardCharsets.UTF_8)).contains("d".repeat(48));

            // Now test daemon --stop timeout when daemon ignores shutdown and stays reachable
            java.util.concurrent.atomic.AtomicLong fastStopNanos = new java.util.concurrent.atomic.AtomicLong(0L);
            ByteArrayOutputStream stopOut = new ByteArrayOutputStream();
            ByteArrayOutputStream stopErr = new ByteArrayOutputStream();
            ClientCommand stopCmd = new ClientCommand(
                testEnv(Map.of()),
                JSON,
                FIXED_CLOCK,
                new PrintStream(stopOut, true, StandardCharsets.UTF_8),
                new PrintStream(stopErr, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(),
                new StubTransport(),
                new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                    @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                    @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
                },
                new Sha256Digester(),
                new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
                _ -> fastStopNanos.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(6L)),
                50L,
                fastStopNanos::get
            );
            int stopExit = stopCmd.run(new String[]{
                "daemon", "--stop", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()
            });
            assertThat(stopExit).isEqualTo(1);
            JsonNode stopJson = JSON.readTree(stopOut.toString(StandardCharsets.UTF_8));
            assertThat(stopJson.path("ok").asBoolean()).isFalse();
            assertThat(stopJson.path("stopped").asBoolean()).isFalse();
            assertThat(stopJson.path("timedOut").asBoolean()).isTrue();

            // Interrupt during daemon --stop wait restores interrupt flag and returns timedOut=true
            ByteArrayOutputStream intOut = new ByteArrayOutputStream();
            ByteArrayOutputStream intErr = new ByteArrayOutputStream();
            ClientCommand intStopCmd = new ClientCommand(
                testEnv(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(intOut, true, StandardCharsets.UTF_8),
                new PrintStream(intErr, true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(), new StubTransport(),
                new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                    @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                    @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
                },
                new Sha256Digester(), new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
                _ -> { throw new InterruptedException("cancel-stop"); }, 50L, System::nanoTime
            );
            try {
                assertThat(intStopCmd.run(new String[]{
                    "daemon", "--stop", "--state-dir", stateDir.toString(), "--inbox", inboxFile.toString()
                })).isEqualTo(1);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                JsonNode intStopJson = JSON.readTree(intOut.toString(StandardCharsets.UTF_8));
                assertThat(intStopJson.path("ok").asBoolean()).isFalse();
                assertThat(intStopJson.path("timedOut").asBoolean()).isTrue();
            } finally {
                boolean _ = Thread.interrupted();
            }
        }

        // selectBackgroundJavaBinary rejects non-root directory and UNC root; daemon --stop with dead external PID & held->released lock succeeds
        assertThat(ClientCommand.selectBackgroundJavaBinary(tempDir)).isNull();
        Path lockStateDir = tempDir.resolve("lock-stop-state");
        fs.ensureOwnerDirectory(lockStateDir);
        Path lockFile = lockStateDir.resolve("daemon.lock");
        java.nio.channels.FileChannel lockCh = java.nio.channels.FileChannel.open(
            lockFile,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE
        );
        java.nio.channels.FileLock heldLock = lockCh.lock();
        java.util.concurrent.atomic.AtomicReference<io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer> srvRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        org.springframework.core.task.SimpleAsyncTaskExecutor exec2 =
            new org.springframework.core.task.SimpleAsyncTaskExecutor("lock-stop-ipc-");
        exec2.setVirtualThreads(true);
        try (exec2;
             io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer oneShotSrv =
                new io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer(lockStateDir, JSON, fs, exec2, req -> {
                    if ("shutdown".equals(req.path("command").asString(""))) {
                        exec2.execute(() -> {
                            try {
                                srvRef.get().close();
                            } catch (java.io.IOException ex) {
                                LOG.debug("Ignoring IPC server close error during shutdown test", ex);
                            }
                        });
                        return Map.of("ok", true, "stopping", true, "pid", 999_999_999L);
                    }
                    return Map.of("ok", true);
                })) {
            srvRef.set(oneShotSrv);
            java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
            ByteArrayOutputStream lockStopOut = new ByteArrayOutputStream();
            ClientCommand lockStopCmd = new ClientCommand(
                testEnv(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(lockStopOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(), new StubTransport(),
                new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                    @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                    @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
                },
                new Sha256Digester(), new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
                _ -> {
                    if (polls.incrementAndGet() >= 2 && lockCh.isOpen()) {
                        try {
                            heldLock.release();
                            lockCh.close();
                        } catch (java.io.IOException ex) {
                            LOG.debug("Ignoring daemon lock release error during stop test", ex);
                        }
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(10L));
                }, 50L, System::nanoTime
            );
            assertThat(lockStopCmd.run(new String[]{
                "daemon", "--stop", "--state-dir", lockStateDir.toString(), "--inbox", lockStateDir.resolve("inbox.jsonl").toString()
            })).isZero();
            assertThat(JSON.readTree(lockStopOut.toString(StandardCharsets.UTF_8)).path("stopped").asBoolean()).isTrue();
            assertThat(polls.get()).isGreaterThanOrEqualTo(2);
        } finally {
            if (lockCh.isOpen()) {
                lockCh.close();
            }
        }

        // call_mcp_tool with non-object tool_input and daemon --stop when lock file is absent
        Path noLockDir = tempDir.resolve("no-lock-state");
        fs.ensureOwnerDirectory(noLockDir);
        java.util.concurrent.atomic.AtomicReference<io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer> noLockSrvRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        org.springframework.core.task.SimpleAsyncTaskExecutor exec3 =
            new org.springframework.core.task.SimpleAsyncTaskExecutor("no-lock-ipc-");
        exec3.setVirtualThreads(true);
        try (exec3;
             io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer noLockSrv =
                new io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer(noLockDir, JSON, fs, exec3, req -> {
                    if ("shutdown".equals(req.path("command").asString(""))) {
                        exec3.execute(() -> {
                            try {
                                noLockSrvRef.get().close();
                            } catch (java.io.IOException ex) {
                                LOG.debug("Ignoring IPC server close error during missing-lock stop test", ex);
                            }
                        });
                        return Map.of("ok", true, "stopping", true, "pid", -1L);
                    }
                    return Map.of("ok", true);
                })) {
            noLockSrvRef.set(noLockSrv);
            assertThat(invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
                "daemon", "--stop", "--state-dir", noLockDir.toString(), "--inbox", noLockDir.resolve("inbox.jsonl").toString()
            ).exitCode).isZero();
        }

        String nonObjCallTool = "{\"conversationId\":\"c1\",\"hookEventName\":\"PostToolUse\",\"tool_name\":\"call_mcp_tool\",\"tool_input\":\"not-json-obj\"}";
        assertThat(invoke(testEnv(Map.of()), new ByteArrayInputStream(nonObjCallTool.getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--host", "antigravity", "--inbox", tempDir.resolve("nonobj-inbox.jsonl").toString()
        ).exitCode).isZero();

        // Additional cross-platform ClientCommand boundaries: resolveJavaExecutable(java.home), 8-arg constructor,
        // java.class.path JAR fallback, PostToolUse explicit --origin fallback / missing token / spawn failure / blank session,
        // daemon.lock-as-directory IOException, and call_mcp_tool with missing tool_input
        Path fakeHomeWin = tempDir.resolve("jdk-win");
        Files.createDirectories(fakeHomeWin.resolve("bin"));
        Path fakeWinJava = Files.writeString(fakeHomeWin.resolve("bin").resolve("java.exe"), "bin", StandardCharsets.UTF_8);
        Path fakeHomePosix = tempDir.resolve("jdk-posix");
        Files.createDirectories(fakeHomePosix.resolve("bin"));
        Path fakePosixJava = Files.writeString(fakeHomePosix.resolve("bin").resolve("java"), "bin", StandardCharsets.UTF_8);

        ClientCommand winHomeCmd = new ClientCommand(
            testEnv(Map.of("java.home", fakeHomeWin.toString())), JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(), new StubTransport(), new Sha256Digester()
        );
        assertThat(winHomeCmd.resolveJavaExecutable("  ")).isEqualTo(fakeWinJava.toAbsolutePath().normalize());
        ClientCommand posixHomeCmd = new ClientCommand(
            testEnv(Map.of("java.home", fakeHomePosix.toString())), JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(), new StubTransport(), new Sha256Digester()
        );
        assertThat(posixHomeCmd.resolveJavaExecutable(null)).isEqualTo(fakePosixJava.toAbsolutePath().normalize());
        ClientCommand emptyHomeCmd = new ClientCommand(
            testEnv(Map.of("java.home", "   ")), JSON, FIXED_CLOCK,
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(), new StubTransport(), new Sha256Digester()
        );
        assertThat(emptyHomeCmd.resolveJavaExecutable(null)).isNull();
        assertThat(ClientCommand.selectBackgroundJavaBinary(Path.of("\\\\127.0.0.1\\share"))).isNull();

        // PostToolUse with unmatched watchConfig + explicit --origin (with and without token), java.class.path .jar, and spawn failure
        Path cpJar = Files.writeString(tempDir.resolve("classpath-client.jar"), "jar", StandardCharsets.UTF_8);
        Path pinnedCfg = Files.writeString(tempDir.resolve("pinned-only.json"),
            "{\"routes\":[{\"name\":\"only\",\"origin\":\"https://only.test\",\"servers\":[\"only_srv\"]}]}", StandardCharsets.UTF_8);
        String unmatchedPending = "{\"session_id\":\"s-ov\",\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__other_ssh__submit\","
            + "\"tool_response\":{\"structuredContent\":{\"ok\":true,\"data\":{\"id\":\"" + "e".repeat(48) + "\",\"state\":\"pending\"}}}}";
        // Without token -> silently skips spawn
        assertThat(invoke(testEnv(Map.of("java.class.path", cpJar.toString())),
            new ByteArrayInputStream(unmatchedPending.getBytes(StandardCharsets.UTF_8)), new StubTransport(),
            "--host", "claude-code", "--inbox", tempDir.resolve("ov-inbox.jsonl").toString(),
            "--watch-config", pinnedCfg.toString(), "--origin", "https://override.test"
        ).exitCode).isZero();
        // With token + throwing runner -> emits WATCH_LAUNCH_FAILED without failing hook
        io.github.jaeseongs95.opermand.client.autostart.CommandRunner failingRunner = new io.github.jaeseongs95.opermand.client.autostart.CommandRunner() {
            @Override public CommandResult run(java.util.List<String> command) { return new CommandResult(0, "", ""); }
            @Override public long spawnDetached(java.util.List<String> command, Path workingDirectory) {
                throw new IllegalStateException("spawn boom");
            }
        };
        InvocationResult spawnFail = invokeWithRunner(
            testEnv(Map.of("java.class.path", cpJar.toString(), "OPERMAND_DEVICE_TOKEN", "dev-tok")),
            new ByteArrayInputStream(unmatchedPending.getBytes(StandardCharsets.UTF_8)), new StubTransport(), failingRunner,
            "--host", "claude-code", "--inbox", tempDir.resolve("ov-inbox2.jsonl").toString(),
            "--watch-config", pinnedCfg.toString(), "--origin", "https://override.test"
        );
        assertThat(spawnFail.exitCode).isZero();
        assertThat(spawnFail.err).contains("WATCH_LAUNCH_FAILED");
        // Missing tool_input on call_mcp_tool and blank session on PostToolUse
        assertThat(invoke(testEnv(Map.of()), new ByteArrayInputStream("{\"conversationId\":\"c1\",\"hookEventName\":\"PostToolUse\",\"tool_name\":\"call_mcp_tool\"}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--host", "antigravity", "--inbox", tempDir.resolve("null-ti.jsonl").toString()
        ).exitCode).isZero();
        assertThat(invoke(testEnv(Map.of("OPERMAND_DEVICE_TOKEN", "dev-tok")),
            new ByteArrayInputStream("{\"hook_event_name\":\"PostToolUse\",\"tool_name\":\"mcp__ssh__submit\",\"tool_response\":{\"structuredContent\":{\"ok\":true,\"data\":{\"id\":\"ffffffffffffffffffffffffffffffffffffffffffffffff\",\"state\":\"pending\"}}}}".getBytes(StandardCharsets.UTF_8)),
            new StubTransport(), "--host", "claude-code", "--inbox", tempDir.resolve("blank-sess.jsonl").toString(), "--origin", "https://override.test"
        ).exitCode).isZero();

        // daemon --stop when daemon.lock is a directory triggers IOException -> timedOut=true cleanly
        Path dirLockStop = tempDir.resolve("dir-lock-stop");
        fs.ensureOwnerDirectory(dirLockStop);
        Files.createDirectories(dirLockStop.resolve("daemon.lock"));
        java.util.concurrent.atomic.AtomicReference<io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer> dirLockSrvRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        org.springframework.core.task.SimpleAsyncTaskExecutor exec4 =
            new org.springframework.core.task.SimpleAsyncTaskExecutor("dir-lock-ipc-");
        exec4.setVirtualThreads(true);
        try (exec4;
             io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer dirLockSrv =
                new io.github.jaeseongs95.opermand.client.daemon.DaemonIpcServer(dirLockStop, JSON, fs, exec4, req -> {
                    if ("shutdown".equals(req.path("command").asString(""))) {
                        exec4.execute(() -> {
                            try {
                                dirLockSrvRef.get().close();
                            } catch (java.io.IOException ex) {
                                LOG.debug("Ignoring IPC server close error during directory-lock stop test", ex);
                            }
                        });
                        return Map.of("ok", true, "stopping", true, "pid", -1L);
                    }
                    return Map.of("ok", true);
                })) {
            dirLockSrvRef.set(dirLockSrv);
            java.util.concurrent.atomic.AtomicLong dirLockNanos = new java.util.concurrent.atomic.AtomicLong(0L);
            ByteArrayOutputStream dirLockOut = new ByteArrayOutputStream();
            ClientCommand dirLockCmd = new ClientCommand(
                testEnv(Map.of()), JSON, FIXED_CLOCK,
                new PrintStream(dirLockOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                InputStream.nullInputStream(), new StubTransport(),
                new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
                    @Override public ObservedOperation observeById(URI o, String a, String id, long w) { throw new AssertionError(); }
                    @Override public ObservedOperation observeByKey(URI o, String a, String k, long w) { throw new AssertionError(); }
                },
                new Sha256Digester(), new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
                _ -> dirLockNanos.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(6L)), 50L, dirLockNanos::get
            );
            assertThat(dirLockCmd.run(new String[]{
                "daemon", "--stop", "--state-dir", dirLockStop.toString(), "--inbox", dirLockStop.resolve("inbox.jsonl").toString()
            })).isEqualTo(1);
            JsonNode dirLockJson = JSON.readTree(dirLockOut.toString(StandardCharsets.UTF_8));
            assertThat(dirLockJson.path("ok").asBoolean()).isFalse();
            assertThat(dirLockJson.path("timedOut").asBoolean()).isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0093")
    @Test
    @DisplayName("isDaemonLockReleased and waiter slot reject NTFS junctions and symlinks fail-closed")
    void daemonLockProbeAndWaiterSlotRejectReparsePointsAndJunctions(@TempDir Path tempDir) throws Exception {
        // 1. Regular directory: absent lock -> true, held lock -> false, released lock -> true
        Path normalState = tempDir.resolve("normal-state");
        Files.createDirectories(normalState);
        assertThat(ClientCommand.isDaemonLockReleased(normalState)).isTrue();
        Path normalLock = normalState.resolve("daemon.lock");
        try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                normalLock, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = ch.tryLock()) {
            assertThat(lock).isNotNull();
            assertThat(ClientCommand.isDaemonLockReleased(normalState)).isFalse();
        }
        assertThat(ClientCommand.isDaemonLockReleased(normalState)).isTrue();

        // 2. Directory junction (Windows) or symlink (POSIX) in stateDir chain -> fail-closed false
        Path outsideTarget = tempDir.resolve("outside-target");
        Files.createDirectories(outsideTarget);
        Files.writeString(outsideTarget.resolve("daemon.lock"), "sentinel", StandardCharsets.UTF_8);

        Path linkedParent = tempDir.resolve("linked-state-parent");
        Path linkedWaitersParent = tempDir.resolve("waiter-host");
        Files.createDirectories(linkedWaitersParent);
        Path linkedWaiters = linkedWaitersParent.resolve("waiters");
        Path outsideWaiters = tempDir.resolve("outside-waiters");
        Files.createDirectories(outsideWaiters);

        io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(linkedParent, outsideTarget);
        io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(linkedWaiters, outsideWaiters);
        try {
            // Direct linked stateDir and nested child under linked ancestor must both fail closed (false)
            assertThat(ClientCommand.isDaemonLockReleased(linkedParent)).isFalse();
            assertThat(ClientCommand.isDaemonLockReleased(linkedParent.resolve("nested"))).isFalse();

            // --wait with junction/symlink waiters directory must fail closed without creating any lock file in outsideWaiters
            Path junctionInbox = linkedWaitersParent.resolve("inbox.jsonl");
            InvocationResult junctionWait = invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
                "--inbox", junctionInbox.toString(), "--host", "claude-code", "--session", "s-junc", "--wait", "--wait-timeout-ms", "100");
            assertThat(junctionWait.exitCode).isZero();
            try (var stream = Files.list(outsideWaiters)) {
                assertThat(stream.toList()).isEmpty();
            }
        } finally {
            Files.deleteIfExists(linkedWaiters);
            Files.deleteIfExists(linkedParent);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0094")
    @Test
    @DisplayName("CLI upload, autostart, and --token-file enforce safe paths, size caps, and script wrapper restrictions")
    void cliUploadAutostartAndTokenFileBoundaries(@TempDir Path tempDir) throws Exception {
        // Oversized --token-file (> 64 KiB) rejected
        Path bigToken = tempDir.resolve("oversized.tok");
        Files.writeString(bigToken, "a".repeat(65_537), StandardCharsets.UTF_8);
        InvocationResult bigTokRes = invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
            "--inbox", tempDir.resolve("inbox.jsonl").toString(), "--token-file", bigToken.toString(), "doctor");
        assertThat(bigTokRes.exitCode).isEqualTo(1);
        assertThat(bigTokRes.err).contains("maximum allowed size");

        // Mixed-slash UNC upload --file rejected
        InvocationResult uncUpload = invoke(testEnv(Map.of("OPERMAND_DEVICE_TOKEN", "tok")), InputStream.nullInputStream(), new StubTransport(),
            "upload", "--origin", "https://approve.example.test", "--file", "\\/server/share/file.txt", "--operation-key", "op-key-1234567890");
        assertThat(uncUpload.exitCode).isEqualTo(1);
        assertThat(uncUpload.err).contains("UNC");

        // Autostart rejects script wrapper executable (.cmd)
        Path cmdExe = tempDir.resolve("evil.cmd");
        Files.writeString(cmdExe, "@echo off", StandardCharsets.UTF_8);
        InvocationResult scriptAutostart = invoke(testEnv(Map.of()), InputStream.nullInputStream(), new StubTransport(),
            "autostart", "register", "--platform", "windows", "--executable", cmdExe.toString(),
            "--workdir", tempDir.toString(), "--home", tempDir.toString());
        assertThat(scriptAutostart.exitCode).isEqualTo(1);
        assertThat(scriptAutostart.err).contains("Script wrapper");
    }

    private static void acquireSimulatedWatcherLock(java.util.List<String> command, java.util.List<AutoCloseable> locks) {
        int idx = command.indexOf("--watcher-lock");
        if (idx >= 0 && idx + 1 < command.size()) {
            io.github.jaeseongs95.opermand.client.autostart.HookLauncher
                .tryAcquireWatcherAliveLock(Path.of(command.get(idx + 1)))
                .ifPresent(locks::add);
        }
    }

    private static void closeAll(java.util.List<AutoCloseable> locks) throws Exception {
        for (AutoCloseable lock : locks) {
            lock.close();
        }
        locks.clear();
    }

    private static void assertCliError(InvocationResult result, String expectedErrorCode, String expectedMessageFragment) {
        assertThat(result.exitCode).isEqualTo(1);
        assertThat(result.err)
            .contains("\"error\":\"" + expectedErrorCode + "\"")
            .contains(expectedMessageFragment);
    }

    private record InvocationResult(int exitCode, String out, String err) {
    }

    private static ClientCommand createWatchCommand(
        StandardEnvironment env,
        ByteArrayOutputStream outBuf,
        io.github.jaeseongs95.opermand.client.watch.OperationObserver observer
    ) {
        return new ClientCommand(
            env,
            JSON,
            FIXED_CLOCK,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            InputStream.nullInputStream(),
            new StubTransport(),
            observer,
            new Sha256Digester(),
            new io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner(),
            _ -> {}
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0095")
    @Test
    @DisplayName("Routes only lightweight non-waiting hook invocations through fast path and keeps subcommands and --wait on full runner")
    void fastHookPathClassificationAndExecution(@TempDir Path tempDir) {
        Path inboxFile = tempDir.resolve("fast-inbox.jsonl");
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--host", "claude-code", "--inbox", inboxFile.toString()})).isTrue();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--host", "claude-code", "--wait", "--inbox", inboxFile.toString()})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--host", "claude-code", "--token-stdin"})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--host", "claude-code", "--help"})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"doctor"})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"daemon", "status"})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--inbox", inboxFile.toString()})).isFalse();
        assertThat(ClientCommand.isFastHookInvocation(new String[] {"--host"})).isFalse();

        // Record a notice via standard runner, then consume via fast-path ClientCliRunner hook invocation.
        StandardEnvironment env = testEnv(Map.of());
        InvocationResult rec = invoke(env, InputStream.nullInputStream(), new StubTransport(),
            "--inbox", inboxFile.toString(),
            "record", "--host", "claude-code", "--session", "fast-cc-1", "--request-id", "req-fast-1",
            "--receipt", "r-fast-1", "--claim", "c-fast-1", "--outcome", "COMPLETED"
        );
        assertThat(rec.exitCode).isZero();

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        byte[] stdin = "{\"session_id\":\"fast-cc-1\",\"hook_event_name\":\"UserPromptSubmit\"}".getBytes(StandardCharsets.UTF_8);
        int code = new ClientCliRunner(
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            new ByteArrayInputStream(stdin)
        ).run(new String[] {"--host", "claude-code", "--inbox", inboxFile.toString()});
        assertThat(code).isZero();
        assertThat(outBuf.toString(StandardCharsets.UTF_8))
            .contains("\"hookEventName\":\"UserPromptSubmit\"", "r-fast-1", "c-fast-1");
        assertThat(errBuf.toString(StandardCharsets.UTF_8)).isBlank();
    }

    private static io.github.jaeseongs95.opermand.client.watch.OperationObserver createPendingThenFailedObserver(
        String opId,
        String opKey,
        java.util.concurrent.atomic.AtomicInteger polls
    ) {
        return new io.github.jaeseongs95.opermand.client.watch.OperationObserver() {
            @Override
            public ObservedOperation observeById(URI origin, String auth, String id, long waitMs) {
                assertThat(auth).isEqualTo("Bearer secret-device-token-never-in-argv");
                if (polls.getAndIncrement() == 0) {
                    return new ObservedOperation(opId, opKey, "prod", "pending", null, null, null, true);
                }
                return new ObservedOperation(opId, opKey, "prod", "failed", true, "NON_ZERO_EXIT", 2, false);
            }

            @Override
            public ObservedOperation observeByKey(URI origin, String auth, String key, long waitMs) {
                return observeById(origin, auth, opId, waitMs);
            }
        };
    }

    private static final class StubTransport implements UploadTransport {
        final ArtifactUuid fixedUuid = ArtifactUuid.parse("12345678-1234-4234-8234-123456789abc");
        Digest expectedDigest;
        long expectedSize;

        @Override
        public ArtifactUuid begin(URI adminOrigin, String auth, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
            return fixedUuid;
        }

        @Override
        public ChunkAck putChunk(URI adminOrigin, String auth, ArtifactUuid uuid, int sequence, byte[] bytes, Digest chunkSha256) {
            return new ChunkAck(uuid, 1, bytes.length);
        }

        @Override
        public ArtifactUuid complete(URI adminOrigin, String auth, ArtifactUuid uuid) {
            return uuid;
        }

        @Override
        public StagedStatus stat(URI adminOrigin, String auth, ArtifactUuid uuid) {
            return new StagedStatus(uuid, "READY", expectedSize, expectedSize, expectedDigest);
        }
    }
}
