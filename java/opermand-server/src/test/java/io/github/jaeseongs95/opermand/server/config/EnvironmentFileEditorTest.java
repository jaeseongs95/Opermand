package io.github.jaeseongs95.opermand.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.client.RestClient;

import io.github.jaeseongs95.opermand.app.i18n.PortalMessages;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.server.AdminWebConfiguration;
import io.github.jaeseongs95.opermand.server.McpWebConfiguration;
import io.github.jaeseongs95.opermand.server.PortalServerApplication;
import io.github.jaeseongs95.opermand.server.lifecycle.ExitCodeRestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartGate;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartOutcome;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRefusalReason;
import io.github.jaeseongs95.opermand.server.lifecycle.RestartRequester;
import io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard;
import io.github.jaeseongs95.opermand.server.lifecycle.SupervisorKind;
import io.github.jaeseongs95.opermand.web.admin.EnvironmentEditorPort;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Tests {@link EnvironmentFileEditor}
 * and {@link EnvironmentEditorConfiguration}.
 */
@VeridgerKind("UNIT")
class EnvironmentFileEditorTest {

    private static final PrivateStorages PRIVATE_STORAGES =
        new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-30T10:00:00Z"), ZoneOffset.UTC);
    private static final PortalMessages MESSAGES = new PortalMessages(PortalMessages.defaultMessageSource());

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4334")
    @Test
    @DisplayName("reads env without secrets, saves editable keys with owner-only backup and pending marker, and triggers restart")
    void readsSavesWithBackupAndRestarts(@TempDir Path root) throws IOException {
        Path envFile = root.resolve("opermand.env");
        Path backupDir = root.resolve("backups");
        Path dataDir = root.resolve("data");
        String initialEnv = """
            # Opermand env
            BRIDGE_ADMIN_TOKEN=super-secret-admin-token
            BRIDGE_MCP_TOKEN='super-secret-mcp-token'
            BRIDGE_MCP_PORT=39124
            BRIDGE_DISPLAY_NAME="Prod Bridge"
            BRIDGE_REQUEST_CAPACITY=100
            """;
        writePrivateEnvFile(envFile, initialEnv);

        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        AtomicInteger exitStatus = new AtomicInteger(-1);
        RestartRequester requester = new ExitCodeRestartRequester(
            new RestartGate(List.of()),
            SupervisorKind.SYSTEMD,
            exitStatus::set
        );
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, guard, requester);

        EnvironmentEditorPort.EnvironmentStateView state = editor.get();
        assertThat(state.editable()).isTrue();
        assertThat(state.revision()).hasSize(64);
        assertThat(state.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_ADMIN_TOKEN");
            assertThat(e.secret()).isTrue();
            assertThat(e.configured()).isTrue();
            assertThat(e.editable()).isFalse();
            assertThat(e.value()).isEmpty();
        });
        assertThat(state.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_MCP_PORT");
            assertThat(e.editable()).isFalse();
            assertThat(e.value()).isEmpty();
        });
        assertThat(state.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_DISPLAY_NAME");
            assertThat(e.editable()).isTrue();
            assertThat(e.value()).isEqualTo("Prod Bridge");
        });

        // Save valid editable change + unset BRIDGE_REQUEST_CAPACITY
        String savePayload = """
            {"expectedRevision":"%s","acknowledged":true,"changes":{"BRIDGE_DISPLAY_NAME":"Updated Bridge","BRIDGE_REQUEST_CAPACITY":null,"BRIDGE_UI_ENABLED":"true"}}
            """.formatted(state.revision());
        EnvironmentEditorPort.EnvironmentMutationView saved = editor.save(savePayload);
        assertThat(saved.saved()).isTrue();
        assertThat(saved.restartRequested()).isFalse();
        assertThat(saved.revision()).isNotEqualTo(state.revision());

        // Backup created with owner-only permissions and original content; pending marker points to it
        List<Path> backups;
        try (var stream = Files.list(backupDir)) {
            backups = stream.toList();
        }
        assertThat(backups).hasSize(1);
        Path firstBackup = backups.getFirst();
        assertThat(Files.readString(firstBackup, StandardCharsets.UTF_8)).isEqualTo(initialEnv);
        assertOwnerOnlyPermissions(firstBackup);
        assertThat(guard.hasPending()).isTrue();

        // Updated env preserves secrets and reflects new values
        String updatedContent = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(updatedContent)
            .contains("BRIDGE_ADMIN_TOKEN=super-secret-admin-token")
            .contains("BRIDGE_DISPLAY_NAME=\"Updated Bridge\"")
            .contains("BRIDGE_UI_ENABLED=true")
            .doesNotContain("BRIDGE_REQUEST_CAPACITY");

        // Second save before restart keeps original first backup in pending marker
        String secondSave = """
            {"expectedRevision":"%s","acknowledged":true,"changes":{"BRIDGE_HOST_KEY_MODE":"strict","BRIDGE_SOURCE_URL":"https://source.example/tree/v3.0.0"}}
            """.formatted(saved.revision());
        EnvironmentEditorPort.EnvironmentMutationView saved2 = editor.save(secondSave);
        assertThat(Files.readString(guard.markerPath(), StandardCharsets.UTF_8))
            .contains(firstBackup.getFileName().toString());

        // Restart with stale revision fails 409; current revision restarts with exit status 75
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + state.revision() + "\",\"acknowledged\":true}"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code()).isEqualTo("ENV_REVISION_CONFLICT");

        EnvironmentEditorPort.EnvironmentMutationView restarted = editor.restart(
            "{\"expectedRevision\":\"" + saved2.revision() + "\",\"acknowledged\":true}"
        );
        assertThat(restarted.restartRequested()).isTrue();
        assertThat(exitStatus.get()).isEqualTo(ExitCodeRestartRequester.RESTART_EXIT_STATUS);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4335")
    @Test
    @DisplayName("rejects disallowed, removed, terminal-only, invalid inputs, conflicts, and preserves original file on atomic move failure")
    void rejectsDisallowedKeysAndPreservesOriginalOnAtomicWriteFailure(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("opermand.env");
        Path backupDir = root.resolve("backups");
        Path dataDir = root.resolve("data");
        String original = "BRIDGE_DISPLAY_NAME=Alpha\nBRIDGE_TRANSFER_BUDGET_BYTES=536870912\n";
        writePrivateEnvFile(envFile, original);

        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, guard);
        String rev = editor.get().revision();

        // Removed key -> refused, file untouched
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_JEV_ENABLED\":\"true\"}}", "ENV_KEY_REMOVED");
        // Unknown key -> refused
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"UNKNOWN_KEY\":\"x\"}}", "ENV_KEY_DISALLOWED");
        // Terminal-only / secret key -> refused
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_MCP_PORT\":\"1234\"}}", "ENV_KEY_READ_ONLY");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_ADMIN_TOKEN\":\"new\"}}", "ENV_KEY_READ_ONLY");
        // Value validation failures
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"maybe\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_HOST_KEY_MODE\":\"broken\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_HOST_KEY_MODE\":\"insecure\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_REQUEST_CAPACITY\":\"0\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_MAX_BYTES\":\"999999999\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_SOURCE_URL\":\"http://insecure.example\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\nline\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Leak:${BRIDGE_MCP_TOKEN}\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TARGET_DISPLAY_NAME\":\"${undefined_var}\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"" + "x".repeat(8200) + "\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_REQUEST_CAPACITY\":\"not-a-number\"}}", "INVALID_OPERATION_INPUT");
        // Unacknowledged / empty changes / invalid JSON / malformed request shapes / stale revision
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":false,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Beta\"}}", "ENV_ACKNOWLEDGEMENT_REQUIRED");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "", "INVALID_JSON");
        assertRefused(editor, "{not-json", "INVALID_JSON");
        assertRefused(editor, "[]", "INVALID_JSON");
        assertRefused(editor, "{\"expectedRevision\":123,\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Beta\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":\"yes\",\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Beta\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":[]}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":123}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"extra\":1,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Beta\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\"}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"deadbeef\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Beta\"}}", "ENV_REVISION_CONFLICT");

        // Malformed restart payloads
        assertThatThrownBy(() -> editor.restart("")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("[]")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{bad")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":123,\"acknowledged\":true}")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":\"no\"}")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":false}")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"extra\":1}")).isInstanceOf(AdminApiException.class);
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev + "\"}")).isInstanceOf(AdminApiException.class);

        assertThat(Files.readString(envFile, StandardCharsets.UTF_8)).isEqualTo(original);

        // Missing env file & export lines + empty string formatting
        Path freshEnvFile = root.resolve("missing.env");
        EnvironmentFileEditor freshEditor = newEditor(freshEnvFile, backupDir, new StartupFailureGuard(root.resolve("data-fresh")));
        String freshRev = freshEditor.get().revision();
        EnvironmentEditorPort.EnvironmentMutationView freshSaved = freshEditor.save(
            "{\"expectedRevision\":\"" + freshRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"\",\"BRIDGE_SOURCE_URL\":\"\",\"BRIDGE_REQUEST_CAPACITY\":\"\"}}"
        );
        assertThat(freshSaved.saved()).isTrue();
        assertThat(EnvironmentFileEditor.parseEnv("export BRIDGE_DISPLAY_NAME=\"Quoted\"\ninvalid_line_without_equals\n"))
            .containsEntry("BRIDGE_DISPLAY_NAME", "Quoted")
            .hasSize(1);

        // Restart refusals: NO_SUPERVISOR & BUSY
        EnvironmentEditorPort.EnvironmentMutationView noSup = editor.restart("{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true}");
        assertThat(noSup.restartRequested()).isFalse();
        assertThat(noSup.message()).contains("supervisor");

        EnvironmentFileEditor busyEditor = newEditor(
            envFile,
            backupDir,
            guard,
            reason -> new RestartOutcome.Refused(RestartRefusalReason.BUSY, List.of("maintenance"))
        );
        String busyRev = busyEditor.get().revision();
        EnvironmentEditorPort.EnvironmentMutationView busy = busyEditor.restart("{\"expectedRevision\":\"" + busyRev + "\",\"acknowledged\":true}");
        assertThat(busy.restartRequested()).isFalse();
        assertThat(busy.message()).contains("maintenance");

        // atomic replace failure leaves original file intact and cleans up temp file
        EnvironmentFileEditor failingReplacerEditor = newEditorWithReplacer(
            envFile,
            backupDir,
            guard,
            (src, dst) -> {
                throw new IOException("simulated disk failure during rename");
            }
        );
        String failRev = failingReplacerEditor.get().revision();
        assertThat(guard.hasPending()).isFalse();
        assertThatThrownBy(() -> failingReplacerEditor.save(
            "{\"expectedRevision\":\"" + failRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"ShouldNotWrite\"}}"
        )).isInstanceOf(UncheckedIOException.class);
        assertThat(Files.readString(envFile, StandardCharsets.UTF_8)).isEqualTo(original);
        assertThat(guard.hasPending()).isFalse();
        try (var files = Files.list(root)) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).noneMatch(name -> name.contains(".tmp-"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4336")
    @Test
    @DisplayName("EnvironmentEditorConfiguration wires /api/environment when opermand.env.file is configured")
    void wiresEnvironmentAdminControllerWhenConfigured(@TempDir Path root) throws Exception {
        Path dataDir = root.resolve("data");
        Path profiles = Files.writeString(root.resolve("profiles.toml"), """
            [[profiles]]
            name = "stub_ro"
            host = "stub.internal"
            port = 22
            user = "ops"
            auth = "password"
            trustedHostKey = "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"
            readOnly = true
            """, StandardCharsets.UTF_8);
        Path envFile = root.resolve("bridge.env");
        writePrivateEnvFile(envFile, "BRIDGE_DISPLAY_NAME=LiveTest\n");

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("bridge.data.dir", dataDir.toString());
        props.put("bridge.config.path", profiles.toString());
        props.put("bridge.mcp.token", "mcp-env-test-token");
        props.put("bridge.admin.token", "adm-env-test-token");
        props.put("bridge.admin.origin", "https://admin.opermand.test");
        props.put("bridge.admin.auth.mode", "token");
        props.put("opermand.env.file", envFile.toString());
        props.put("spring.datasource.url", "jdbc:h2:mem:env_cfg_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");

        PortalServerApplication app = new PortalServerApplication();
        try (PortalServerApplication.RunningPortal portal = app.start(
            new String[0],
            props,
            Map.of(McpWebConfiguration.PORT_OVERRIDE_PROPERTY, 0),
            Map.of(AdminWebConfiguration.PORT_OVERRIDE_PROPERTY, 0, "opermand.env.file", envFile.toString()),
            new Class<?>[0],
            new Class<?>[]{EnvironmentEditorConfiguration.class}
        )) {
            RestClient client = RestClient.create("http://127.0.0.1:" + portal.adminPort());
            String body = client.get()
                .uri("/api/environment")
                .header("Authorization", "Bearer adm-env-test-token")
                .retrieve()
                .body(String.class);
            assertThat(body).contains("\"editable\":true").contains("\"BRIDGE_DISPLAY_NAME\"").contains("LiveTest");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4337")
    @Test
    @DisplayName("uses keyed HMAC revisions, rejects oversized or wide-permission env files")
    void enforcesHmacRevisionSizeCapAndOwnerOnlyPermissions(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("hmac.env");
        String content = "BRIDGE_DISPLAY_NAME=Alpha\nBRIDGE_ADMIN_TOKEN=token-value-123456\n";
        writePrivateEnvFile(envFile, content);

        EnvironmentFileEditor editor = newEditor(envFile, root.resolve("backups"), new StartupFailureGuard(root.resolve("data")));
        String unkeyedSha = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8))
        );
        String rev = editor.get().revision();
        assertThat(rev).hasSize(64).isNotEqualTo(unkeyedSha);

        Path bigEnv = root.resolve("big.env");
        writePrivateEnvFile(bigEnv, "BRIDGE_DISPLAY_NAME=" + "X".repeat(EnvironmentFileEditor.MAX_ENV_FILE_BYTES + 32) + "\n");
        EnvironmentFileEditor bigEditor = newEditor(bigEnv, root.resolve("backups"), new StartupFailureGuard(root.resolve("data-big")));
        assertThatThrownBy(bigEditor::get).isInstanceOf(UncheckedIOException.class);

        Path wideEnv = root.resolve("wide.env");
        writePrivateEnvFile(wideEnv, "BRIDGE_DISPLAY_NAME=Wide\n");
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.widenFileReadPermission(wideEnv);
        EnvironmentFileEditor wideEditor = newEditor(wideEnv, root.resolve("backups"), new StartupFailureGuard(root.resolve("data-wide")));
        assertThatThrownBy(wideEditor::get).isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4338")
    @Test
    @Tag("fs-links")
    @DisplayName("rejects symbolic-link env files")
    void rejectsSymlinkEnvFile(@TempDir Path root) throws Exception {
        Path realTarget = root.resolve("real.env");
        writePrivateEnvFile(realTarget, "BRIDGE_DISPLAY_NAME=Real\n");
        Path linkEnv = root.resolve("link.env");
        Files.createSymbolicLink(linkEnv, realTarget);

        EnvironmentFileEditor editor = newEditor(linkEnv, root.resolve("backups"), new StartupFailureGuard(root.resolve("data-sym")));
        assertThatThrownBy(editor::get).isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4339")
    @Test
    @DisplayName("Rejects control characters, max > budget combinations, oversized env files, and handles pre-existing backup collision suffixes")
    void exercisesValidationEdgesBackupCollisionAndOversizedEnv(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("opermand.env");
        Path backupDir = root.resolve("backups");
        Path dataDir = root.resolve("data");
        String initialEnv = "BRIDGE_DISPLAY_NAME=Alpha\nBRIDGE_TRANSFER_MAX_BYTES=1024\nBRIDGE_TRANSFER_BUDGET_BYTES=4096\n";
        writePrivateEnvFile(envFile, initialEnv);

        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, guard);
        String rev = editor.get().revision();

        // Control char (\u0007) & tab allowed -> \u0007 rejected, \t accepted
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"bad\\u0007bell\"}}", "INVALID_OPERATION_INPUT");
        // Max bytes > budget bytes rejected
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_MAX_BYTES\":\"8192\"}}", "INVALID_OPERATION_INPUT");
        // Duplicate backup filename collision increments suffix cleanly
        Files.createDirectories(backupDir);
        String shortRev = rev.substring(0, 12);
        Files.writeString(backupDir.resolve("backup-" + CLOCK.instant().toEpochMilli() + "-" + shortRev + ".env"), "preexisting", StandardCharsets.UTF_8);
        EnvironmentEditorPort.EnvironmentMutationView saved = editor.save(
            "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Tab\\tName\"}}"
        );
        assertThat(saved.saved()).isTrue();
        try (var stream = Files.list(backupDir)) {
            assertThat(stream.map(p -> p.getFileName().toString()).toList()).anyMatch(name -> name.endsWith("-1.env"));
        }

        // Oversized > 1 MiB env file rejected on read
        Path hugeEnv = root.resolve("huge.env");
        writePrivateEnvFile(hugeEnv, "# " + "A".repeat(1024 * 1024 + 16));
        EnvironmentFileEditor hugeEditor = newEditor(hugeEnv, backupDir, new StartupFailureGuard(root.resolve("data-huge")));
        assertThatThrownBy(hugeEditor::get).isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4340")
    @Test
    @DisplayName("Managed override mode reflects runtime Environment values, masks secrets, and validates against runtime effective combination")
    void managedOverrideModeReflectsRuntimeEnvironmentAndValidatesCrossFields(@TempDir Path root) throws IOException {
        Path overrideFile = root.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME);
        Path backupDir = root.resolve("env-backups");
        StandardEnvironment runtimeEnv = new StandardEnvironment();
        runtimeEnv.getPropertySources().addFirst(new MapPropertySource("runtimeTest", Map.of(
            "BRIDGE_DISPLAY_NAME", "Runtime Display",
            "BRIDGE_ADMIN_TOKEN", "runtime-super-secret-token-1234",
            "BRIDGE_TRANSFER_BUDGET_BYTES", "2048"
        )));

        EnvironmentFileEditor editor = newManagedEditor(overrideFile, backupDir, new StartupFailureGuard(root), runtimeEnv);

        EnvironmentEditorPort.EnvironmentStateView initial = editor.get();
        Map<String, EnvironmentEditorPort.EnvironmentEntryView> byKey = new LinkedHashMap<>();
        for (EnvironmentEditorPort.EnvironmentEntryView entry : initial.entries()) {
            byKey.put(entry.key(), entry);
        }
        assertThat(byKey.get("BRIDGE_DISPLAY_NAME").value()).isEqualTo("Runtime Display");
        assertThat(byKey.get("BRIDGE_DISPLAY_NAME").configured()).isTrue();
        assertThat(byKey.get("BRIDGE_ADMIN_TOKEN").configured()).isTrue();
        assertThat(byKey.get("BRIDGE_ADMIN_TOKEN").value()).isEmpty();

        // Cross-field validation checks against runtime BRIDGE_TRANSFER_BUDGET_BYTES=2048
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + initial.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_MAX_BYTES\":\"4096\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Save valid change writes owner-only override file containing only editable keys
        EnvironmentEditorPort.EnvironmentMutationView saved = editor.save(
            "{\"expectedRevision\":\"" + initial.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Updated Portal\",\"BRIDGE_TRANSFER_MAX_BYTES\":\"1024\"}}"
        );
        assertThat(saved.saved()).isTrue();
        assertOwnerOnlyPermissions(overrideFile);
        String disk = Files.readString(overrideFile, StandardCharsets.UTF_8);
        assertThat(disk).contains("BRIDGE_DISPLAY_NAME=\"Updated Portal\"").contains("BRIDGE_TRANSFER_MAX_BYTES=1024");
        assertThat(disk).doesNotContain("BRIDGE_ADMIN_TOKEN");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4341")
    @Test
    @DisplayName("POSIX single-quote escaping roundtrips cleanly across repeated save/load cycles without exponential corruption")
    void singleQuoteValuesRoundtripWithoutCorruption(@TempDir Path root) throws IOException {
        List<String> trickyValues = List.of(
            "Ops' Portal",
            "'",
            "'''",
            "'leading and trailing'",
            "a'\\''b",
            "  spaces 'and' \"quotes\" #hash \\slash  "
        );
        for (String original : trickyValues) {
            Map<String, String> encoded = Map.of("BRIDGE_DISPLAY_NAME", original);
            String formatted = EnvironmentFileEditor.formatEnv(encoded);
            for (int round = 0; round < 5; round++) {
                Map<String, String> parsed = EnvironmentFileEditor.parseEnv(formatted);
                assertThat(parsed.get("BRIDGE_DISPLAY_NAME")).as("round %d for [%s]", round, original).isEqualTo(original);
                formatted = EnvironmentFileEditor.formatEnv(parsed);
            }
        }

        Path envFile = root.resolve("quotes.env");
        Path backupDir = root.resolve("backups");
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, new StartupFailureGuard(root.resolve("data-quotes")));

        String rev = editor.get().revision();
        for (int round = 0; round < 3; round++) {
            var saved = editor.save(
                "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Ops' Portal\",\"BRIDGE_TARGET_DISPLAY_NAME\":\"It's 'OK'\"}}"
            );
            assertThat(saved.saved()).isTrue();
            var reloaded = editor.get();
            assertThat(reloaded.entries()).anySatisfy(e -> {
                assertThat(e.key()).isEqualTo("BRIDGE_DISPLAY_NAME");
                assertThat(e.value()).isEqualTo("Ops' Portal");
            });
            assertThat(reloaded.entries()).anySatisfy(e -> {
                assertThat(e.key()).isEqualTo("BRIDGE_TARGET_DISPLAY_NAME");
                assertThat(e.value()).isEqualTo("It's 'OK'");
            });
            rev = reloaded.revision();
        }
        String disk = Files.readString(envFile, StandardCharsets.UTF_8);
        assertThat(disk).contains("BRIDGE_DISPLAY_NAME=\"Ops' Portal\"");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4342")
    @Test
    @DisplayName("Managed override mode excludes startup opermandRuntimeOverrides source when a key is deleted so get() and cross-field validation reflect base environment immediately")
    void managedOverrideModeIgnoresStartupOverrideSourceForDeletedKeys(@TempDir Path root) throws IOException {
        Path overrideFile = root.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME);
        writePrivateEnvFile(overrideFile, """
            BRIDGE_DISPLAY_NAME='Override Display'
            BRIDGE_TRANSFER_BUDGET_BYTES=10000000
            BRIDGE_ADMIN_SESSION_MAX_SECONDS=86400
            """);

        StandardEnvironment runtimeEnv = new StandardEnvironment();
        runtimeEnv.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        runtimeEnv.getPropertySources().addLast(new org.springframework.core.env.SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            Map.of(
                "BRIDGE_DATA_DIR", root.toString(),
                "BRIDGE_TRANSFER_MAX_BYTES", "1024",
                "BRIDGE_TRANSFER_BUDGET_BYTES", "2048",
                "BRIDGE_ADMIN_SESSION_MAX_SECONDS", "1800"
            )
        ));

        RuntimeEnvOverrideLoader loader = new RuntimeEnvOverrideLoader(PRIVATE_STORAGES);
        loader.postProcessEnvironment(runtimeEnv, new org.springframework.boot.SpringApplication());
        assertThat(runtimeEnv.getPropertySources().contains(RuntimeEnvOverrideLoader.PROPERTY_SOURCE_NAME)).isTrue();
        assertThat(runtimeEnv.getProperty("BRIDGE_DISPLAY_NAME")).isEqualTo("Override Display");
        assertThat(runtimeEnv.getProperty("BRIDGE_TRANSFER_BUDGET_BYTES")).isEqualTo("10000000");

        EnvironmentFileEditor editor = newManagedEditor(overrideFile, root.resolve("env-backups"), new StartupFailureGuard(root.resolve("guard")), runtimeEnv);

        // Before deletion: override file values are reflected.
        var before = editor.get();
        assertThat(before.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_DISPLAY_NAME");
            assertThat(e.value()).isEqualTo("Override Display");
            assertThat(e.configured()).isTrue();
        });

        // Deleting BRIDGE_DISPLAY_NAME immediately reports unconfigured (not stale startup override).
        var afterDeleteDisplay = editor.save(
            "{\"expectedRevision\":\"" + before.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":null}}"
        );
        var stateAfterDeleteDisplay = editor.get();
        assertThat(stateAfterDeleteDisplay.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_DISPLAY_NAME");
            assertThat(e.value()).isEmpty();
            assertThat(e.configured()).isFalse();
        });

        // Deleting BRIDGE_TRANSFER_BUDGET_BYTES while setting MAX=4096 must fail against base env budget=2048 (not stale startup 10000000).
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + afterDeleteDisplay.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_BUDGET_BYTES\":null,\"BRIDGE_TRANSFER_MAX_BYTES\":\"4096\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Deleting BRIDGE_ADMIN_SESSION_MAX_SECONDS while setting IDLE=3600 must fail against base env max=1800 (not stale startup 86400).
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + afterDeleteDisplay.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":null,\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"3600\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Deleting BRIDGE_TRANSFER_BUDGET_BYTES alone succeeds and get() immediately shows base env value 2048.
        var afterDeleteBudget = editor.save(
            "{\"expectedRevision\":\"" + afterDeleteDisplay.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_BUDGET_BYTES\":null}}"
        );
        var stateAfterDeleteBudget = editor.get();
        assertThat(stateAfterDeleteBudget.entries()).anySatisfy(e -> {
            assertThat(e.key()).isEqualTo("BRIDGE_TRANSFER_BUDGET_BYTES");
            assertThat(e.value()).isEqualTo("2048");
            assertThat(e.configured()).isTrue();
        });

        // Subsequent save setting MAX=4096 still fails against base env budget=2048.
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + afterDeleteBudget.revision() + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_MAX_BYTES\":\"4096\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Step-up window & session timeout range/format validation and oversized .env read rejection
        String curRev = afterDeleteBudget.revision();
        for (String badChange : List.of(
            "{\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"-1\"}",
            "{\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"90000\"}",
            "{\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"not-a-num\"}",
            "{\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"10\"}",
            "{\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"99999999\"}",
            "{\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"not-a-num\"}",
            "{\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"10\"}",
            "{\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"99999999\"}",
            "{\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"not-a-num\"}"
        )) {
            assertRefused(
                editor,
                "{\"expectedRevision\":\"" + curRev + "\",\"acknowledged\":true,\"changes\":" + badChange + "}",
                "INVALID_OPERATION_INPUT"
            );
        }
        // Oversized .env (> MAX_ENV_FILE_BYTES) fails closed when read
        Path oversizedEnv = root.resolve("oversized.env");
        writePrivateEnvFile(oversizedEnv, "BRIDGE_DISPLAY_NAME=" + "A".repeat(300_000) + "\n");
        EnvironmentFileEditor oversizedEditor = newEditor(oversizedEnv, root.resolve("oversized-bak"), new StartupFailureGuard(root.resolve("oversized-data")));
        assertThatThrownBy(oversizedEditor::get).isInstanceOf(UncheckedIOException.class);

        // Integer.MAX_VALUE cap on capacities and 64 MiB cap on BRIDGE_TRANSFER_MAX_BYTES
        String boundRev = editor.get().revision();
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + boundRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_REQUEST_CAPACITY\":\"2147483648\"}}",
            "INVALID_OPERATION_INPUT"
        );
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + boundRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_MAX_CONCURRENCY\":\"2147483648\"}}",
            "INVALID_OPERATION_INPUT"
        );
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + boundRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_MAX_BYTES\":\"67108865\",\"BRIDGE_TRANSFER_BUDGET_BYTES\":\"134217728\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Systemd-compatible round-trip with apostrophes, double quotes, backslashes, spaces, and '#' via SecretEnvFileLoader
        Path rtEnv = root.resolve("roundtrip-special.env");
        writePrivateEnvFile(rtEnv, "BRIDGE_DISPLAY_NAME=Init\n");
        EnvironmentFileEditor rtEditor = newEditor(rtEnv, root.resolve("rt-bak"), new StartupFailureGuard(root.resolve("rt-data")));
        String rtRev = rtEditor.get().revision();
        EnvironmentEditorPort.EnvironmentMutationView savedSpecial = rtEditor.save(
            "{\"expectedRevision\":\"" + rtRev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_DISPLAY_NAME\":\"Ops' Portal #1 \\\"beta\\\" \\\\ node\"}}"
        );
        assertThat(savedSpecial.saved()).isTrue();
        Map<String, Object> reloaded = new SecretEnvFileLoader().parseFile(rtEnv);
        assertThat(reloaded.get("BRIDGE_DISPLAY_NAME")).isEqualTo("Ops' Portal #1 \"beta\" \\ node");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4343")
    @Test
    @Tag("windows-only")
    @DisplayName("rejects unprivileged Windows NTFS junctions on ancestor directories")
    void rejectsWindowsJunctionAncestor(@TempDir Path root) throws Exception {
        Path realDir = Files.createDirectories(root.resolve("real-env-dir"));
        writePrivateEnvFile(realDir.resolve("opermand.env"), "BRIDGE_DISPLAY_NAME=Real\n");
        Path junction = io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createNtfsJunction(
            root.resolve("junction-env-dir"),
            realDir
        );

        EnvironmentFileEditor editor = newEditor(junction.resolve("opermand.env"), root.resolve("backups-junc"), new StartupFailureGuard(root.resolve("data-junc")));
        assertThatThrownBy(editor::get).isInstanceOf(UncheckedIOException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4344")
    @Test
    @DisplayName("validates positive budget, empty timeout overrides, trailing JSON tokens, pre-existing pending marker preservation, and temp cleanup errors")
    void coversBudgetValidationEmptyTimeoutsTrailingTokensAndPreExistingPendingFailure(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("edges.env");
        Path backupDir = root.resolve("backups-edges");
        Path dataDir = root.resolve("data-edges");
        writePrivateEnvFile(envFile, "BRIDGE_DISPLAY_NAME=Init\nBRIDGE_TRANSFER_MAX_BYTES=1024\nBRIDGE_TRANSFER_BUDGET_BYTES=4096\n");

        StartupFailureGuard guard = new StartupFailureGuard(dataDir);
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, guard);
        String rev = editor.get().revision();

        // 1. containsDisallowedPlaceholder null check
        assertThat(EnvironmentFileEditor.containsDisallowedPlaceholder(null)).isFalse();

        // 2. BRIDGE_TRANSFER_BUDGET_BYTES rejects non-positive & non-numeric values; accepts valid positive values
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_BUDGET_BYTES\":\"0\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_TRANSFER_BUDGET_BYTES\":\"not-a-number\"}}", "INVALID_OPERATION_INPUT");
        var budgetSaved = editor.save(
            "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_TRANSFER_BUDGET_BYTES\":\"1048576\","
                + "\"BRIDGE_UI_ENABLED\":\"false\","
                + "\"BRIDGE_HOST_KEY_MODE\":\"tofu\","
                + "\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"\","
                + "\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"\","
                + "\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"\""
                + "}}"
        );
        assertThat(budgetSaved.saved()).isTrue();
        String rev2 = budgetSaved.revision();

        // 3. Valid non-empty step-up and idle <= max session timeouts
        var timeoutsSaved = editor.save(
            "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{"
                + "\"BRIDGE_STEP_UP_WINDOW_SECONDS\":\"300\","
                + "\"BRIDGE_ADMIN_SESSION_IDLE_SECONDS\":\"1800\","
                + "\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"3600\""
                + "}}"
        );
        assertThat(timeoutsSaved.saved()).isTrue();
        String rev3 = timeoutsSaved.revision();

        // 4. Setting only BRIDGE_ADMIN_SESSION_MAX_SECONDS to empty clears idle/max pairing cleanly
        var halfEmpty = editor.save(
            "{\"expectedRevision\":\"" + rev3 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_ADMIN_SESSION_MAX_SECONDS\":\"\"}}"
        );
        assertThat(halfEmpty.saved()).isTrue();
        String rev4 = halfEmpty.revision();

        // 5. Trailing, duplicate-key, wrong-key-name, and truncated JSON payloads rejected cleanly
        assertRefused(editor, null, "INVALID_JSON");
        assertRefused(editor, "{", "INVALID_JSON");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{", "INVALID_JSON");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"X\"}} {}", "INVALID_JSON");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"acknowledged\":false,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"X\"}}", "INVALID_JSON");
        assertRefused(editor, "{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"unknown\":{\"BRIDGE_DISPLAY_NAME\":\"X\"}}", "INVALID_OPERATION_INPUT");
        assertThatThrownBy(() -> editor.restart(null))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo("INVALID_JSON");
        assertThatThrownBy(() -> editor.restart("{"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo("INVALID_JSON");
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true} {}"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo("INVALID_JSON");
        assertThatThrownBy(() -> editor.restart("{\"expectedRevision\":\"" + rev4 + "\",\"wrong\":true}"))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo("INVALID_OPERATION_INPUT");

        // 6. Managed override mode with null springEnvironment falls back safely in runtimeBaseResolver()
        EnvironmentFileEditor nullSpringEnvManaged = newManagedEditor(envFile, backupDir, guard, null);
        assertThat(nullSpringEnvManaged.get().editable()).isTrue();

        // 7. When a pending marker ALREADY exists before save and atomic replacement fails (with temp cleanup also failing),
        //    the pre-existing pending marker is preserved rather than cleared.
        assertThat(guard.hasPending()).isTrue();
        String markerBefore = Files.readString(guard.markerPath(), StandardCharsets.UTF_8);
        EnvironmentFileEditor failingWithExistingPending = newEditorWithReplacer(
            envFile,
            backupDir,
            guard,
            (src, dst) -> {
                Files.delete(src);
                Files.createDirectories(src.resolve("keep-temp-dir-non-empty"));
                throw new IOException("simulated replace failure");
            }
        );
        String failRev = failingWithExistingPending.get().revision();
        assertThatThrownBy(() -> failingWithExistingPending.save(
            "{\"expectedRevision\":\"" + failRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Nope\"}}"
        ))
            .isInstanceOf(UncheckedIOException.class)
            .satisfies(ex -> {
                assertThat(ex.getSuppressed()).hasSize(1);
                assertThat(ex.getSuppressed()[0]).isInstanceOf(IOException.class);
            });
        assertThat(guard.hasPending()).isTrue();
        assertThat(Files.readString(guard.markerPath(), StandardCharsets.UTF_8)).isEqualTo(markerBefore);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4345")
    @Test
    @DisplayName("OAuth policy combination validation rejects inconsistent TTLs and empty removeOnEmpty values fall back cleanly")
    void oauthPolicyValidationRejectsInvalidTtlCombinationAndFallsBackOnEmptyRemoveOnEmpty(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("oauth-combo.env");
        Path backupDir = root.resolve("backups");
        StartupFailureGuard guard = new StartupFailureGuard(root.resolve("pending.json"));
        writePrivateEnvFile(envFile, "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS=\n");

        StandardEnvironment runtimeEnv = new StandardEnvironment();
        runtimeEnv.getPropertySources().addFirst(new MapPropertySource("test-oauth", Map.of(
            "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", ""
        )));
        EnvironmentFileEditor editor = newManagedEditor(envFile, backupDir, guard, runtimeEnv);

        String rev = editor.get().revision();
        assertRefused(
            editor,
            "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"86400\",\"BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS\":\"300\"}}",
            "INVALID_OPERATION_INPUT"
        );

        // Empty removeOnEmpty=false key (BRIDGE_OAUTH_DCR_REDIRECT_HOSTS) overrides base env with empty list,
        // while empty removeOnEmpty=true key (BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS) falls back to base runtime env.
        writePrivateEnvFile(envFile, "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS=\nBRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS=\n");
        StandardEnvironment populatedRuntime = new StandardEnvironment();
        populatedRuntime.getPropertySources().addFirst(new MapPropertySource("test-oauth-nonempty", Map.of(
            "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS", "claude.ai",
            "BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS", "7200"
        )));
        EnvironmentFileEditor fallbackEditor = newManagedEditor(envFile, backupDir, guard, populatedRuntime);
        var holder = new io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings.RuntimePolicyHolder(
            io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy.defaults()
        );
        fallbackEditor.setOAuthPolicyHolder(holder);
        String rev2 = fallbackEditor.get().revision();
        var saved = fallbackEditor.save(
            "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"900\"}}"
        );
        assertThat(saved.saved()).isTrue();
        assertThat(holder.current().accessTokenTtl()).isEqualTo(java.time.Duration.ofSeconds(900));
        assertThat(holder.current().refreshTokenTtl()).isEqualTo(java.time.Duration.ofSeconds(7200));
        assertThat(holder.current().dcrRedirectHosts()).isEmpty();

        // Runtime policy save rejects access TTL exceeding effective refresh TTL from base runtime env
        String rev3 = fallbackEditor.get().revision();
        assertRefused(
            fallbackEditor,
            "{\"expectedRevision\":\"" + rev3 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS\":\"14400\"}}",
            "INVALID_OPERATION_INPUT"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4346")
    @Test
    @DisplayName("Submitting empty string for BRIDGE_UI_ENABLED, BRIDGE_HOST_KEY_MODE, or BRIDGE_OAUTH_DCR_ENABLED removes the override cleanly")
    void emptyStringRevertsBoolAndHostKeyModeToDefault(@TempDir Path root) throws IOException {
        Path envFile = root.resolve(RuntimeEnvOverrideLoader.OVERRIDE_FILE_NAME);
        Path backupDir = root.resolve("backups-revert");
        StartupFailureGuard guard = new StartupFailureGuard(root.resolve("guard-revert"));
        writePrivateEnvFile(
            envFile,
            "BRIDGE_UI_ENABLED=true\nBRIDGE_HOST_KEY_MODE=tofu\nBRIDGE_OAUTH_DCR_ENABLED=true\nBRIDGE_DISPLAY_NAME=KeepMe\n"
        );

        StandardEnvironment runtimeEnv = new StandardEnvironment();
        EnvironmentFileEditor editor = newManagedEditor(envFile, backupDir, guard, runtimeEnv);
        String rev = editor.get().revision();

        EnvironmentEditorPort.EnvironmentMutationView saved = editor.save("""
            {"expectedRevision":"%s","acknowledged":true,"changes":{"BRIDGE_UI_ENABLED":"","BRIDGE_HOST_KEY_MODE":"","BRIDGE_OAUTH_DCR_ENABLED":""}}
            """.formatted(rev));
        assertThat(saved.saved()).isTrue();
        assertThat(Files.readString(envFile, StandardCharsets.UTF_8))
            .isEqualTo("BRIDGE_DISPLAY_NAME=KeepMe\n");

        // Invalid non-empty values remain strictly rejected.
        String nextRev = editor.get().revision();
        assertRefused(editor, "{\"expectedRevision\":\"" + nextRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_UI_ENABLED\":\"maybe\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + nextRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_HOST_KEY_MODE\":\"broken\"}}", "INVALID_OPERATION_INPUT");
        assertRefused(editor, "{\"expectedRevision\":\"" + nextRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_DCR_ENABLED\":\"yes\"}}", "INVALID_OPERATION_INPUT");

        // RuntimeEnvOverrideLoader ignores empty scalar keys including BRIDGE_HOST_KEY_MODE=.
        writePrivateEnvFile(envFile, "BRIDGE_HOST_KEY_MODE=\nBRIDGE_UI_ENABLED=\nBRIDGE_OAUTH_DCR_ENABLED=\n");
        StandardEnvironment loadedEnv = new StandardEnvironment();
        new RuntimeEnvOverrideLoader(PRIVATE_STORAGES).loadInto(loadedEnv, envFile);
        assertThat(loadedEnv.getProperty("BRIDGE_HOST_KEY_MODE")).isNull();
        assertThat(loadedEnv.getProperty("BRIDGE_UI_ENABLED")).isNull();
        assertThat(loadedEnv.getProperty("BRIDGE_OAUTH_DCR_ENABLED")).isNull();
    }

    private static EnvironmentFileEditor newEditor(Path envFile, Path backupDir, StartupFailureGuard guard) {
        return newEditor(envFile, backupDir, guard, reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()));
    }

    private static EnvironmentFileEditor newEditor(Path envFile, Path backupDir, StartupFailureGuard guard, RestartRequester requester) {
        return new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), PRIVATE_STORAGES),
            new EnvironmentFileEditor.LifecycleHooks(guard, requester, CLOCK, MESSAGES)
        );
    }

    private static EnvironmentFileEditor newManagedEditor(
        Path envFile,
        Path backupDir,
        StartupFailureGuard guard,
        StandardEnvironment runtimeEnv
    ) {
        return new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), PRIVATE_STORAGES),
            new EnvironmentFileEditor.LifecycleHooks(
                guard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                CLOCK,
                MESSAGES
            ),
            EnvironmentFileEditor.RuntimeOptions.managed(runtimeEnv)
        );
    }

    private static EnvironmentFileEditor newEditorWithReplacer(
        Path envFile,
        Path backupDir,
        StartupFailureGuard guard,
        EnvironmentFileEditor.FileReplacer replacer
    ) {
        return new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile, backupDir, SettingsKeys.loadDefault(), PRIVATE_STORAGES),
            new EnvironmentFileEditor.LifecycleHooks(
                guard,
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                CLOCK,
                MESSAGES
            ),
            replacer
        );
    }

    private static void writePrivateEnvFile(Path file, String text) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            PRIVATE_STORAGES.createFolder(parent);
        }
        Files.deleteIfExists(file);
        try (FileChannel channel = PRIVATE_STORAGES.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                if (channel.write(buf) <= 0) {
                    throw new IOException("File channel write made no progress");
                }
            }
        }
    }

    private static void assertRefused(EnvironmentFileEditor editor, String json, String expectedCode) {
        assertThatThrownBy(() -> editor.save(json))
            .isInstanceOf(AdminApiException.class)
            .extracting(ex -> ((AdminApiException) ex).code())
            .isEqualTo(expectedCode);
    }

    private static void assertOwnerOnlyPermissions(Path path) throws IOException {
        var store = Files.getFileStore(path);
        if (store.supportsFileAttributeView("posix")) {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(path);
            assertThat(perms).containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        } else if (store.supportsFileAttributeView("acl")) {
            AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
            List<AclEntry> entries = acl.getAcl();
            assertThat(entries).hasSize(1);
            assertThat(entries.getFirst().principal()).isEqualTo(acl.getOwner());
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4347")
    @Test
    @DisplayName("Prunes old env backups to MAX_RETAINED_BACKUPS while preserving active pending rollback backup, and rejects control chars in persistControl")
    void prunesOldEnvBackupsPreservingPendingMarkerAndRejectsControlCharsInPersistControl(@TempDir Path root) throws IOException {
        Path envFile = root.resolve("opermand.env");
        Path backupDir = root.resolve("env-backups");
        StartupFailureGuard guard = new StartupFailureGuard(root.resolve("guard-data"));
        writePrivateEnvFile(envFile, "BRIDGE_DISPLAY_NAME=Initial\n");

        EnvironmentFileEditor editor = newEditor(envFile, backupDir, guard);

        int totalSaves = EnvironmentFileEditor.MAX_RETAINED_BACKUPS + 6;
        Path pinnedBackup = null;
        for (int i = 0; i < totalSaves; i++) {
            String rev = editor.get().revision();
            var saved = editor.save(
                "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Display-" + i + "\"}}"
            );
            assertThat(saved.saved()).isTrue();
            if (i == 0) {
                pinnedBackup = guard.pendingBackupPath().orElseThrow();
            }
        }

        assertThat(pinnedBackup).isNotNull();
        assertThat(Files.isRegularFile(pinnedBackup)).isTrue();
        try (var stream = Files.list(backupDir)) {
            List<Path> backups = stream
                .filter(p -> p.getFileName().toString().startsWith("backup-") && p.getFileName().toString().endsWith(".env"))
                .toList();
            assertThat(backups).hasSizeLessThanOrEqualTo(EnvironmentFileEditor.MAX_RETAINED_BACKUPS);
            assertThat(backups).contains(pinnedBackup);
        }

        // Snapshot constructor now rejects disallowed control characters before persistControl is even reached.
        assertThatThrownBy(() -> new io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings.Snapshot(
            true,
            false,
            false,
            "https://mcp.example/mcp\nINJECTED=1",
            "https://admin.example/oauth/authorize",
            ""
        ))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control, format, or invalid Unicode");

        var oversizedControl = new io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings.Snapshot(
            true,
            false,
            false,
            "https://mcp.example/" + "a".repeat(8200),
            "https://admin.example/oauth/authorize",
            ""
        );
        assertThatThrownBy(() -> editor.persistControl(oversizedControl))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cannot be stored");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4348")
    @Test
    @DisplayName("Backup pruning ignores non-backup files and directories, parses legacy names, tolerates external or corrupt pending markers, and never fails a committed save")
    void backupPruningHandlesNonMatchingEntriesLegacyNamesCorruptMarkersAndCleanupFailures(@TempDir Path root) throws IOException {
        Path envFile = root.resolve("opermand.env");
        Path backupDir = root.resolve("env-backups");
        Path dataDir = root.resolve("guard-data");
        writePrivateEnvFile(envFile, "BRIDGE_DISPLAY_NAME=Initial\n");
        PRIVATE_STORAGES.createFolder(backupDir);

        // Non-matching entries and a directory matching backup-*.env must remain untouched during pruning
        Path nonMatchingPrefix = Files.writeString(backupDir.resolve("notes.txt"), "keep-notes", StandardCharsets.UTF_8);
        Path nonMatchingSuffix = Files.writeString(backupDir.resolve("backup-readme.txt"), "keep-readme", StandardCharsets.UTF_8);
        Path dirEntry = Files.createDirectories(backupDir.resolve("backup-9999999999999-dir.env"));

        // Legacy and malformed backup-*.env filenames must sort deterministically and be pruned without error
        List<Path> legacyBackups = List.of(
            Files.writeString(backupDir.resolve("backup-notanumber-abcdef123456.env"), "legacy1", StandardCharsets.UTF_8),
            Files.writeString(backupDir.resolve("backup--abcdef123456.env"), "legacy2", StandardCharsets.UTF_8),
            Files.writeString(backupDir.resolve("backup-nodash.env"), "legacy3", StandardCharsets.UTF_8),
            Files.writeString(backupDir.resolve("backup-1700000000000-abcdef-.env"), "legacy4", StandardCharsets.UTF_8),
            Files.writeString(backupDir.resolve("backup-1700000000000-abcdef-badnum.env"), "legacy5", StandardCharsets.UTF_8),
            Files.writeString(backupDir.resolve("backup-1700000000000-abcdef-2.env"), "legacy6", StandardCharsets.UTF_8)
        );

        // 1. Pre-existing pending marker pointing to a backup outside backupDir is not counted against backupDir retention
        StartupFailureGuard externalGuard = new StartupFailureGuard(dataDir);
        Path externalBackup = Files.writeString(root.resolve("external-backup.env"), "BRIDGE_DISPLAY_NAME=Ext\n", StandardCharsets.UTF_8);
        externalGuard.writePending(envFile, externalBackup);
        EnvironmentFileEditor editor = newEditor(envFile, backupDir, externalGuard);

        // Hold the deterministically oldest legacy backup open during save so delete failure is exercised on platforms with mandatory locks
        Path oldestLegacy = legacyBackups.get(1);
        Files.setLastModifiedTime(oldestLegacy, java.nio.file.attribute.FileTime.from(Instant.parse("2020-01-01T00:00:00Z")));
        try (FileChannel openOldest = FileChannel.open(oldestLegacy, StandardOpenOption.READ)) {
            assertThat(openOldest.isOpen()).isTrue();
            String rev = editor.get().revision();
            var saved = editor.save(
                "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Pruned-1\"}}"
            );
            assertThat(saved.saved()).isTrue();
        }

        assertThat(nonMatchingPrefix).isRegularFile();
        assertThat(nonMatchingSuffix).isRegularFile();
        assertThat(dirEntry).isDirectory();
        assertThat(Files.exists(backupDir.resolve("backup-1700000000000-abcdef-2.env"))).isTrue();

        // 2. Corrupted pending marker (pendingBackupPath empty) still allows save and backup pruning to proceed cleanly
        Files.writeString(externalGuard.markerPath(), "corrupted-marker-without-fields\n", StandardCharsets.UTF_8);
        String rev2 = editor.get().revision();
        assertThat(editor.save(
            "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Pruned-2\"}}"
        ).saved()).isTrue();

        // 3. Best-effort pruning failure after atomic env replacement must not fail the already-committed save
        Path vanishBackupDir = root.resolve("vanish-backups");
        Path vanishEnvFile = root.resolve("vanish.env");
        writePrivateEnvFile(vanishEnvFile, "BRIDGE_DISPLAY_NAME=BeforeVanish\n");
        StartupFailureGuard vanishGuard = new StartupFailureGuard(root.resolve("vanish-guard"));
        EnvironmentFileEditor vanishEditor = newEditorWithReplacer(
            vanishEnvFile,
            vanishBackupDir,
            vanishGuard,
            (src, dst) -> {
                Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                try (var stream = Files.list(vanishBackupDir)) {
                    for (Path entry : stream.toList()) {
                        Files.deleteIfExists(entry);
                    }
                }
                Files.deleteIfExists(vanishBackupDir);
                Files.writeString(vanishBackupDir, "not-a-directory", StandardCharsets.UTF_8);
            }
        );
        String vanishRev = vanishEditor.get().revision();
        assertThat(vanishEditor.save(
            "{\"expectedRevision\":\"" + vanishRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"AfterVanish\"}}"
        ).saved()).isTrue();
        assertThat(Files.readString(vanishEnvFile, StandardCharsets.UTF_8)).contains("BRIDGE_DISPLAY_NAME=AfterVanish");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4349")
    @Test
    @DisplayName("Cross-field session timeout validation skips pairing when either session idle or max default is absent or empty")
    void sessionTimeoutCombinationSkipsWhenIdleOrMaxIsAbsentOrEmpty(@TempDir Path root) throws IOException {
        SettingsKeys base = SettingsKeys.loadDefault();
        List<Map<String, String>> defaultVariants = List.of(
            defaultsWithout(base.defaults(), "BRIDGE_ADMIN_SESSION_IDLE_SECONDS"),
            defaultsWithEmpty(base.defaults(), "BRIDGE_ADMIN_SESSION_IDLE_SECONDS"),
            defaultsWithout(base.defaults(), "BRIDGE_ADMIN_SESSION_MAX_SECONDS"),
            defaultsWithEmpty(base.defaults(), "BRIDGE_ADMIN_SESSION_MAX_SECONDS")
        );

        for (int i = 0; i < defaultVariants.size(); i++) {
            Path envFile = root.resolve("session-variant-" + i + ".env");
            writePrivateEnvFile(envFile, "BRIDGE_DISPLAY_NAME=Init\n");
            SettingsKeys customKeys = new SettingsKeys(
                base.keyPrefix(),
                base.adminAuthModes(),
                base.allowedKeys(),
                base.removedKeys(),
                defaultVariants.get(i)
            );
            EnvironmentFileEditor editor = new EnvironmentFileEditor(
                new EnvironmentFileEditor.StorageLocations(envFile, root.resolve("bak-" + i), customKeys, PRIVATE_STORAGES),
                new EnvironmentFileEditor.LifecycleHooks(
                    new StartupFailureGuard(root.resolve("guard-" + i)),
                    reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                    CLOCK,
                    MESSAGES
                )
            );
            String rev = editor.get().revision();
            var saved = editor.save(
                "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Variant-" + i + "\"}}"
            );
            assertThat(saved.saved()).as("variant %d", i).isTrue();
        }
    }

    private static Map<String, String> defaultsWithout(Map<String, String> original, String keyToRemove) {
        Map<String, String> copy = new LinkedHashMap<>(original);
        copy.remove(keyToRemove);
        return copy;
    }

    private static Map<String, String> defaultsWithEmpty(Map<String, String> original, String key) {
        Map<String, String> copy = new LinkedHashMap<>(original);
        copy.put(key, "");
        return copy;
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4350")
    @Test
    @DisplayName("Failed saves and partial backup writes leave zero orphaned plaintext secret backups and protect link/junction backup entries")
    void failedSavesPartialBackupWriteAndJunctionDefenses(@TempDir Path root) throws Exception {
        // 1. Repeated save failures (writeEnvAtomically failure & writePending failure) leave ZERO orphaned plaintext backups
        Path envFile1 = root.resolve("repeat-fail.env");
        Path backupDir1 = root.resolve("repeat-fail-backups");
        Path guardDir1 = root.resolve("repeat-fail-guard");
        writePrivateEnvFile(envFile1, "BRIDGE_ADMIN_TOKEN=plaintext-secret-must-not-leak\nBRIDGE_DISPLAY_NAME=Init\n");

        StartupFailureGuard guard1 = new StartupFailureGuard(guardDir1);
        EnvironmentFileEditor replaceFailEditor = newEditorWithReplacer(
            envFile1,
            backupDir1,
            guard1,
            (src, dst) -> {
                throw new IOException("simulated atomic replace failure");
            }
        );
        String rev1 = replaceFailEditor.get().revision();
        for (int i = 0; i < EnvironmentFileEditor.MAX_RETAINED_BACKUPS + 3; i++) {
            assertThatThrownBy(() -> replaceFailEditor.save(
                "{\"expectedRevision\":\"" + rev1 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Fail\"}}"
            )).isInstanceOf(UncheckedIOException.class);
        }
        assertThat(guard1.hasPending()).isFalse();
        try (var stream = Files.list(backupDir1)) {
            assertThat(stream.toList()).isEmpty();
        }

        // writePending failure (marker path occupied by directory) also deletes unused backup immediately
        Path guardDirPendingFail = Files.createDirectories(root.resolve("pending-fail-guard"));
        Files.createDirectories(guardDirPendingFail.resolve("environment-change.pending"));
        EnvironmentFileEditor pendingFailEditor = newEditor(envFile1, backupDir1, new StartupFailureGuard(guardDirPendingFail));
        String pendingFailRev = pendingFailEditor.get().revision();
        assertThatThrownBy(() -> pendingFailEditor.save(
            "{\"expectedRevision\":\"" + pendingFailRev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"PendingFail\"}}"
        )).isInstanceOf(UncheckedIOException.class);
        try (var stream = Files.list(backupDir1)) {
            assertThat(stream.toList()).isEmpty();
        }

        // 2. Partial write IOException inside writeOwnerOnlyBackup cleans up the truncated plaintext secret file
        Path envFile2 = root.resolve("partial-write.env");
        Path backupDir2 = root.resolve("partial-write-backups");
        writePrivateEnvFile(envFile2, "BRIDGE_ADMIN_TOKEN=partial-write-secret-0123456789abcdef\nBRIDGE_DISPLAY_NAME=Init\n");
        PrivateStorages partialFailStorages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage())) {
            @Override
            public FileChannel open(Path file, Set<? extends java.nio.file.OpenOption> options) throws IOException {
                FileChannel real = super.open(file, options);
                if (file.getFileName() != null && file.getFileName().toString().startsWith("backup-")) {
                    return new PartialWriteFailingChannel(real);
                }
                return real;
            }
        };
        EnvironmentFileEditor partialFailEditor = new EnvironmentFileEditor(
            new EnvironmentFileEditor.StorageLocations(envFile2, backupDir2, SettingsKeys.loadDefault(), partialFailStorages),
            new EnvironmentFileEditor.LifecycleHooks(
                new StartupFailureGuard(root.resolve("partial-guard")),
                reason -> new RestartOutcome.Refused(RestartRefusalReason.NO_SUPERVISOR, List.of()),
                CLOCK,
                MESSAGES
            )
        );
        String rev2 = partialFailEditor.get().revision();
        assertThatThrownBy(() -> partialFailEditor.save(
            "{\"expectedRevision\":\"" + rev2 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Partial\"}}"
        )).isInstanceOf(UncheckedIOException.class);
        try (var stream = Files.list(backupDir2)) {
            assertThat(stream.toList()).isEmpty();
        }

        // 3. Symlink / NTFS junction entry inside backupDir is never followed or deleted, while regular backups prune to cap
        Path envFile3 = root.resolve("link-entry.env");
        Path backupDir3 = root.resolve("link-entry-backups");
        PRIVATE_STORAGES.createFolder(backupDir3);
        writePrivateEnvFile(envFile3, "BRIDGE_DISPLAY_NAME=Init\n");
        Path outsideCanaryDir = Files.createDirectories(root.resolve("outside-backup-canary"));
        Path canary = Files.writeString(outsideCanaryDir.resolve("canary.txt"), "do-not-touch", StandardCharsets.UTF_8);
        Path linkEntry = backupDir3.resolve("backup-1000000000000-abcdef123456.env");
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(linkEntry, outsideCanaryDir);

        EnvironmentFileEditor linkEntryEditor = newEditor(envFile3, backupDir3, new StartupFailureGuard(root.resolve("link-entry-guard")));
        for (int i = 0; i < EnvironmentFileEditor.MAX_RETAINED_BACKUPS + 2; i++) {
            String r = linkEntryEditor.get().revision();
            assertThat(linkEntryEditor.save(
                "{\"expectedRevision\":\"" + r + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Save-" + i + "\"}}"
            ).saved()).isTrue();
        }
        try (var stream = Files.list(backupDir3)) {
            List<Path> regularBackups = stream
                .filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                .toList();
            assertThat(regularBackups).hasSizeLessThanOrEqualTo(EnvironmentFileEditor.MAX_RETAINED_BACKUPS);
        }
        assertThat(Files.readString(canary, StandardCharsets.UTF_8)).isEqualTo("do-not-touch");

        // 4. Symlink / NTFS junction backupDir itself fails closed without writing into link target
        Path envFile4 = root.resolve("link-dir.env");
        writePrivateEnvFile(envFile4, "BRIDGE_DISPLAY_NAME=Init\n");
        Path outsideBackupTarget = Files.createDirectories(root.resolve("outside-backup-target"));
        Path linkedBackupDir = root.resolve("linked-backup-dir");
        io.github.jaeseongs95.opermand.server.TestAclAndLinkFixtures.createDirectoryLink(linkedBackupDir, outsideBackupTarget);

        EnvironmentFileEditor linkedDirEditor = newEditor(envFile4, linkedBackupDir, new StartupFailureGuard(root.resolve("link-dir-guard")));
        String rev4 = linkedDirEditor.get().revision();
        assertThatThrownBy(() -> linkedDirEditor.save(
            "{\"expectedRevision\":\"" + rev4 + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Blocked\"}}"
        )).isInstanceOf(UncheckedIOException.class);
        try (var stream = Files.list(outsideBackupTarget)) {
            assertThat(stream.toList()).isEmpty();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4351")
    @Test
    @DisplayName("rejects malformed UTF-8 bytes fail-closed instead of substituting replacement characters")
    void rejectsMalformedUtf8Bytes(@TempDir Path root) throws Exception {
        byte[] badBytes = new byte[] {'B', 'R', 'I', 'D', 'G', 'E', '_', 'D', 'I', 'S', 'P', 'L', 'A', 'Y', '_', 'N', 'A', 'M', 'E', '=', (byte) 0xC3, (byte) 0x28, '\n'};
        assertThatThrownBy(() -> EnvironmentFileEditor.decodeUtf8Strict(badBytes))
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.charset.CharacterCodingException.class);

        Path envFile = root.resolve("malformed.env");
        try (FileChannel ch = PRIVATE_STORAGES.open(envFile, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(badBytes);
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new IOException("File channel write made no progress");
                }
            }
        }
        EnvironmentFileEditor editor = newEditor(envFile, root.resolve("backups-bad-utf8"), new StartupFailureGuard(root.resolve("data-bad-utf8")));
        assertThatThrownBy(editor::get)
            .isInstanceOf(UncheckedIOException.class)
            .hasCauseInstanceOf(java.nio.charset.CharacterCodingException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4352")
    @Test
    @DisplayName("rejects serialized environment output exceeding MAX_ENV_FILE_BYTES before writing to disk")
    void rejectsSerializedOutputExceedingMaxBytes(@TempDir Path root) throws Exception {
        Path envFile = root.resolve("expanding.env");
        StringBuilder seed = new StringBuilder();
        for (int i = 0; seed.length() < EnvironmentFileEditor.MAX_ENV_FILE_BYTES - 1024; i++) {
            seed.append("CUSTOM_KEY_").append(i).append('=').repeat("a", 200).append('\n');
        }
        try (FileChannel ch = PRIVATE_STORAGES.open(envFile, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(seed.toString().getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new IOException("File channel write made no progress");
                }
            }
        }
        EnvironmentFileEditor editor = newEditor(envFile, root.resolve("backups-expand"), new StartupFailureGuard(root.resolve("data-expand")));
        String rev = editor.get().revision();
        String expanded = "\\\\".repeat(2048);
        String body = "{\"expectedRevision\":\"" + rev + "\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"" + expanded + "\"}}";
        assertThatThrownBy(() -> editor.save(body))
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> assertThat(((AdminApiException) ex).status()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST));
    }

    private static final class PartialWriteFailingChannel extends FileChannel {
        private static final int MAX_BYTES_BEFORE_ERROR = 24;
        private final FileChannel delegate;
        private int written;

        PartialWriteFailingChannel(FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override public int read(ByteBuffer dst) throws IOException { return delegate.read(dst); }
        @Override public long read(ByteBuffer[] dsts, int offset, int length) throws IOException { return delegate.read(dsts, offset, length); }
        @Override public int read(ByteBuffer dst, long position) throws IOException { return delegate.read(dst, position); }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (written >= MAX_BYTES_BEFORE_ERROR) {
                throw new IOException("simulated disk full mid-backup");
            }
            int remaining = MAX_BYTES_BEFORE_ERROR - written;
            int toWrite = Math.min(remaining, src.remaining());
            ByteBuffer slice = src.slice(src.position(), toWrite);
            int n = delegate.write(slice);
            src.position(src.position() + n);
            written += n;
            return n;
        }

        @Override public long write(ByteBuffer[] srcs, int offset, int length) throws IOException { return delegate.write(srcs, offset, length); }
        @Override public int write(ByteBuffer src, long position) throws IOException { return delegate.write(src, position); }
        @Override public long position() throws IOException { return delegate.position(); }
        @Override public FileChannel position(long newPosition) throws IOException { delegate.position(newPosition); return this; }
        @Override public long size() throws IOException { return delegate.size(); }
        @Override public FileChannel truncate(long size) throws IOException { delegate.truncate(size); return this; }
        @Override public void force(boolean metaData) throws IOException { delegate.force(metaData); }
        @Override public long transferTo(long position, long count, java.nio.channels.WritableByteChannel target) throws IOException { return delegate.transferTo(position, count, target); }
        @Override public long transferFrom(java.nio.channels.ReadableByteChannel src, long position, long count) throws IOException { return delegate.transferFrom(src, position, count); }
        @Override public java.nio.MappedByteBuffer map(MapMode mode, long position, long size) throws IOException { return delegate.map(mode, position, size); }
        @Override public java.nio.channels.FileLock lock(long position, long size, boolean shared) throws IOException { return delegate.lock(position, size, shared); }
        @Override public java.nio.channels.FileLock tryLock(long position, long size, boolean shared) throws IOException { return delegate.tryLock(position, size, shared); }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
        }
    }
}
