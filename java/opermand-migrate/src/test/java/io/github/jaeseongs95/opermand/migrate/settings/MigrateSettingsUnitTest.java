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
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class MigrateSettingsUnitTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3587")
    @Test
    @DisplayName("EnvText rejects oversized inputs and control characters inside values while handling single and mismatched quotes")
    void envTextBoundaries() {
        EnvText envText = new EnvText(new SettingsContract());

        byte[] tooBig = new byte[EnvText.MAX_BYTES + 1];
        EnvText.Parsed oversized = envText.parse(tooBig);
        assertThat(oversized.problems()).anyMatch(p -> p.contains("larger than"));

        EnvText.Parsed withCr = envText.parse("BRIDGE_CONFIG_PATH=abc\rdef\n".getBytes(StandardCharsets.UTF_8));
        assertThat(withCr.problems()).anyMatch(p -> p.contains("control or hidden character"));

        EnvText.Parsed withNul = envText.parse("BRIDGE_CONFIG_PATH=abc\0def\n".getBytes(StandardCharsets.UTF_8));
        assertThat(withNul.problems()).anyMatch(p -> p.contains("control or hidden character"));

        for (int cp : new int[] {0x202E, 0x200B, 0x3164, 0x2800, 0x2028, 0x2029, 0x0085, 0x001B, 0xFE0F, 0xE0000, 0xFFFC}) {
            String line = "BRIDGE_CONFIG_PATH=abc" + Character.toString(cp) + "def\n";
            EnvText.Parsed hidden = envText.parse(line.getBytes(StandardCharsets.UTF_8));
            assertThat(hidden.problems())
                .as("EnvText rejects U+%04X", cp)
                .anyMatch(p -> p.contains("control or hidden character"));
        }
        // Leading/trailing U+2028 and U+2029 must be rejected before .strip() removes them.
        for (int cp : new int[] {0x2028, 0x2029}) {
            String sep = Character.toString(cp);
            assertThat(envText.parse(("BRIDGE_CONFIG_PATH=" + sep + "foo\n").getBytes(StandardCharsets.UTF_8)).problems())
                .as("leading U+%04X", cp)
                .anyMatch(p -> p.contains("control or hidden character"));
            assertThat(envText.parse(("BRIDGE_CONFIG_PATH=foo" + sep + "\n").getBytes(StandardCharsets.UTF_8)).problems())
                .as("trailing U+%04X", cp)
                .anyMatch(p -> p.contains("control or hidden character"));
        }

        EnvText.Parsed quotes = envText.parse(
            "BRIDGE_CONFIG_PATH='quoted-single'\nBRIDGE_MCP_PORT=8\nBRIDGE_ADMIN_AUTH_MODE=\"mismatched'\n".getBytes(StandardCharsets.UTF_8));
        assertThat(quotes.problems()).isEmpty();
        assertThat(quotes.entries().get("BRIDGE_CONFIG_PATH").value()).isEqualTo("quoted-single");
        assertThat(quotes.entries().get("BRIDGE_MCP_PORT").value()).isEqualTo("8");
        assertThat(quotes.entries().get("BRIDGE_ADMIN_AUTH_MODE").value()).isEqualTo("\"mismatched'");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3588")
    @Test
    @DisplayName("SettingsPlanner handles invalid config path syntax and SettingsWriter enforces valid plans and probe states")
    void plannerAndWriterBoundaries(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("legacy.env");
        Files.writeString(envFile, "BRIDGE_CONFIG_PATH=bad<path>|invalid?\n", StandardCharsets.UTF_8);

        SettingsPlan plan = new SettingsPlanner().plan(envFile, tempDir.resolve("out.env"), tempDir.resolve("data"));
        assertThat(plan.hasProblems()).isFalse();
        assertThat(plan.notes()).anyMatch(n -> n.contains("not a path") || n.contains("names no regular file"));

        Path hiddenProfileEnv = tempDir.resolve("hidden-profile.env");
        Files.writeString(hiddenProfileEnv, "BRIDGE_CONFIG_PATH=C:/cfg/pro" + Character.toString(0x202E) + "file.toml\n", StandardCharsets.UTF_8);
        SettingsPlan hiddenProfilePlan = new SettingsPlanner().plan(hiddenProfileEnv, tempDir.resolve("hidden-profile-out.env"), tempDir.resolve("data"));
        assertThat(hiddenProfilePlan.hasProblems()).isTrue();
        assertThat(hiddenProfilePlan.problems()).anyMatch(p -> "SETTINGS_ENTRY".equals(p.code()) && p.message().contains("control or hidden character"));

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

        // Near-64 KiB legacy input expands slightly over 65,536 bytes when header + BRIDGE_DATA_DIR are added;
        // reruns and dry-run probe must stay idempotent instead of failing with BoundedFileTooLargeException.
        Path nearMaxEnv = tempDir.resolve("near-max.env");
        String padding = "BRIDGE_TARGETS=" + "a".repeat(65_480) + "\n";
        Files.writeString(nearMaxEnv, padding + "BRIDGE_MCP_PORT=39125\n", StandardCharsets.UTF_8);
        Path nearMaxOut = tempDir.resolve("near-max-out.env");
        SettingsPlan nearMaxPlan = new SettingsPlanner().plan(nearMaxEnv, nearMaxOut, tempDir.resolve("data"));
        assertThat(nearMaxPlan.hasProblems()).isFalse();
        assertThat(nearMaxPlan.text().getBytes(StandardCharsets.UTF_8).length).isGreaterThan(EnvText.MAX_BYTES);
        assertThat(writer.write(nearMaxPlan)).isEqualTo(SettingsWriter.Result.WRITTEN);
        assertThat(writer.probe(nearMaxPlan)).isEqualTo(SettingsWriter.Result.ALREADY_THERE);
        assertThat(writer.write(nearMaxPlan)).isEqualTo(SettingsWriter.Result.ALREADY_THERE);

        // Hand-expanded >64 KiB existing file is left untouched without error.
        Path expandedOut = tempDir.resolve("expanded-out.env");
        Files.writeString(expandedOut, "# " + "b".repeat(70_000) + "\n", StandardCharsets.UTF_8);
        SettingsPlan expandedPlan = new SettingsPlanner().plan(envFile, expandedOut, tempDir.resolve("data"));
        assertThat(writer.probe(expandedPlan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);
        assertThat(writer.write(expandedPlan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);

        Files.writeString(plan.out(), "# edited by operator\n", StandardCharsets.UTF_8);
        assertThat(writer.probe(plan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);
        assertThat(writer.write(plan)).isEqualTo(SettingsWriter.Result.LEFT_AS_IT_IS);

        for (String badDir : List.of(
            "\\\\127.0.0.1\\nonexistent-share\\data",
            "//127.0.0.1/nonexistent-share/data",
            "bad\ndata", "bad\rdata", "bad\0data",
            "bad" + Character.toString(0x202E) + "data",
            "bad" + Character.toString(0x200B) + "data",
            "bad" + Character.toString(0x3164) + "data",
            "bad" + Character.toString(0x2800) + "data",
            "bad" + Character.toString(0x2028) + "data",
            "bad" + Character.toString(0x0085) + "data",
            "bad" + Character.toString(0x001B) + "data",
            "bad" + Character.toString(0xFE0F) + "data",
            "bad" + Character.toString(0xE0000) + "data",
            "bad" + Character.toString(0xFFFC) + "data"
        )) {
            Path injectedPath = (Path) java.lang.reflect.Proxy.newProxyInstance(
                Path.class.getClassLoader(),
                new Class<?>[] {Path.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "toAbsolutePath" -> proxy;
                    case "toString" -> badDir;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> null;
                });
            SettingsPlan injectedDirPlan = new SettingsPlanner().plan(envFile, tempDir.resolve("bad-out.env"), injectedPath);
            assertThat(injectedDirPlan.hasProblems()).as("--target %s", badDir).isTrue();
            assertThat(injectedDirPlan.problems()).anyMatch(p -> "SETTINGS_TARGET".equals(p.code()));
        }

        // BRIDGE_CONFIG_PATH pointing to an existing directory reports non-regular profile file
        Path profileDir = Files.createDirectories(tempDir.resolve("profile-dir"));
        Path dirProfileEnv = tempDir.resolve("dir-profile.env");
        Files.writeString(dirProfileEnv, "BRIDGE_CONFIG_PATH=" + profileDir.toString().replace('\\', '/') + "\n", StandardCharsets.UTF_8);
        SettingsPlan dirProfilePlan = new SettingsPlanner().plan(dirProfileEnv, tempDir.resolve("dir-profile-out.env"), tempDir.resolve("data"));
        assertThat(dirProfilePlan.hasProblems()).isFalse();
        assertThat(dirProfilePlan.notes()).anyMatch(n -> n.contains("names no regular file here"));

        // Passing an existing directory (even one named "exceeds maximum") surfaces a read problem, not a size-limit error
        Path dirAsEnv = Files.createDirectories(tempDir.resolve("dir exceeds maximum"));
        SettingsPlan unreadableEnvPlan = new SettingsPlanner().plan(dirAsEnv, tempDir.resolve("unreadable-out.env"), tempDir.resolve("data"));
        assertThat(unreadableEnvPlan.hasProblems()).isTrue();
        assertThat(unreadableEnvPlan.problems()).anyMatch(p -> "SETTINGS_FILE".equals(p.code()) && p.message().contains("cannot be read"));
        assertThat(unreadableEnvPlan.problems()).noneMatch(p -> p.message().contains("is larger than"));

        // Oversized 2.x env file triggers typed BoundedFileTooLargeException handling
        Path oversizedEnv = tempDir.resolve("oversized.env");
        Files.write(oversizedEnv, new byte[EnvText.MAX_BYTES + 1]);
        SettingsPlan oversizedPlan = new SettingsPlanner().plan(oversizedEnv, tempDir.resolve("oversized-out.env"), tempDir.resolve("data"));
        assertThat(oversizedPlan.hasProblems()).isTrue();
        assertThat(oversizedPlan.problems()).anyMatch(p -> "SETTINGS_FILE".equals(p.code()) && p.message().contains("is larger than"));

        // Direct SettingsPlanner.plan rejects hidden envFile/out (without NPE on null root) and unsafe out paths.
        Path hiddenRootlessEnv = syntheticRootlessPath("env" + Character.toString(0x202E) + ".env");
        SettingsPlan hiddenEnvPlan = new SettingsPlanner().plan(hiddenRootlessEnv, tempDir.resolve("h-out.env"), tempDir.resolve("data"));
        assertThat(hiddenEnvPlan.hasProblems()).isTrue();
        assertThat(hiddenEnvPlan.problems()).anyMatch(p -> "SETTINGS_FILE".equals(p.code()) && p.message().contains("control or hidden character"));

        Path hiddenOut = syntheticRootlessPath("out" + Character.toString(0x200B) + ".env");
        SettingsPlan hiddenOutPlan = new SettingsPlanner().plan(envFile, hiddenOut, tempDir.resolve("data"));
        assertThat(hiddenOutPlan.hasProblems()).isTrue();
        assertThat(hiddenOutPlan.problems()).anyMatch(p -> "SETTINGS_OUT".equals(p.code()));

        Path uncOut = syntheticRootlessPath("\\\\127.0.0.1\\nonexistent-share\\out.env");
        SettingsPlan uncOutPlan = new SettingsPlanner().plan(envFile, uncOut, tempDir.resolve("data"));
        assertThat(uncOutPlan.hasProblems()).isTrue();
        assertThat(uncOutPlan.problems()).anyMatch(p -> "SETTINGS_OUT".equals(p.code()) && p.message().contains("local path"));

        // Outer whitespace and matching enclosing quotes on dataDir cannot round-trip verbatim through EnvText.
        for (String nonRoundTripDir : List.of("C:/data/trailing ", " C:/data/leading", "'C:/data/wrapped'", "\"C:/data/wrapped\"")) {
            Path syntheticDir = syntheticRootlessPath(nonRoundTripDir);
            SettingsPlan rtPlan = new SettingsPlanner().plan(envFile, tempDir.resolve("rt-out.env"), syntheticDir);
            assertThat(rtPlan.hasProblems()).as("dataDir [%s]", nonRoundTripDir).isTrue();
            assertThat(rtPlan.problems()).anyMatch(p -> "SETTINGS_TARGET".equals(p.code()) && p.message().contains("whitespace or enclosing matching quotes"));
        }
    }

    private static Path syntheticRootlessPath(String value) {
        return (Path) java.lang.reflect.Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[] {Path.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "toAbsolutePath" -> proxy;
                case "toString" -> value;
                case "equals" -> args != null && args.length == 1 && proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> null;
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3589")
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

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3590")
    @Test
    @DisplayName("SettingsWriter.probe and OwnerOnlyFile.createNew reject linked parent directories before existence checks")
    void settingsWriterProbeAndOwnerOnlyFileRejectLinkedParentsBeforeExistenceChecks(@TempDir Path tempDir) throws Exception {
        Path externalDir = Files.createDirectories(tempDir.resolve("external-target"));
        Files.writeString(externalDir.resolve("existing.env"), "EXISTING=1\n", StandardCharsets.UTF_8);
        Path linkedDir = io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(
            tempDir.resolve("linked-out"), externalDir
        );
        try {
            SettingsWriter writer = new SettingsWriter();
            SettingsPlan missingUnderLink = new SettingsPlan(linkedDir.resolve("missing.env"), "KEY=val\n", List.of(), List.of(), List.of());
            assertThatThrownBy(() -> writer.probe(missingUnderLink))
                .isInstanceOf(java.io.IOException.class);

            SettingsPlan existingUnderLink = new SettingsPlan(linkedDir.resolve("existing.env"), "KEY=val\n", List.of(), List.of(), List.of());
            assertThatThrownBy(() -> writer.probe(existingUnderLink))
                .isInstanceOf(java.io.IOException.class);

            OwnerOnlyFile ownerOnlyFile = new OwnerOnlyFile();
            assertThatThrownBy(() -> ownerOnlyFile.createNew(linkedDir.resolve("existing.env"), "KEY=val\n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(java.io.IOException.class)
                .isNotInstanceOf(FileAlreadyExistsException.class);
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3591")
    @Test
    @DisplayName("SettingsPlanner rejects linked directories for BRIDGE_CONFIG_PATH and environment files uniformly without existence oracle")
    void settingsPlannerRejectsLinkedDirectoriesUniformly(@TempDir Path tempDir) throws Exception {
        Path externalDir = Files.createDirectories(tempDir.resolve("external-cfg"));
        Files.writeString(externalDir.resolve("profiles.toml"), "[profiles.ops]\nhost = \"example\"\n", StandardCharsets.UTF_8);
        Files.writeString(externalDir.resolve("existing.env"), "BRIDGE_MCP_PORT=8080\n", StandardCharsets.UTF_8);
        Path linkedDir = io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(
            tempDir.resolve("linked-cfg"), externalDir
        );
        try {
            SettingsPlanner planner = new SettingsPlanner();

            // 1. BRIDGE_CONFIG_PATH through a directory link/junction must be refused rather than accepted as regular TOML
            Path envWithLinkedProfile = tempDir.resolve("profile-via-link.env");
            Files.writeString(
                envWithLinkedProfile,
                "BRIDGE_CONFIG_PATH=" + linkedDir.resolve("profiles.toml").toString().replace('\\', '/') + "\n",
                StandardCharsets.UTF_8
            );
            SettingsPlan linkedProfilePlan = planner.plan(envWithLinkedProfile, tempDir.resolve("out-profile.env"), tempDir.resolve("data"));
            assertThat(linkedProfilePlan.hasProblems()).isFalse();
            assertThat(linkedProfilePlan.notes())
                .anyMatch(n -> n.contains("names no regular file here"))
                .noneMatch(n -> n.contains("used where it is"));

            // 2. Environment file behind a directory link/junction must fail with the identical message whether present or absent
            SettingsPlan existingEnvPlan = planner.plan(linkedDir.resolve("existing.env"), tempDir.resolve("out-existing.env"), tempDir.resolve("data"));
            SettingsPlan missingEnvPlan = planner.plan(linkedDir.resolve("missing.env"), tempDir.resolve("out-missing.env"), tempDir.resolve("data"));
            assertThat(existingEnvPlan.hasProblems()).isTrue();
            assertThat(missingEnvPlan.hasProblems()).isTrue();
            assertThat(existingEnvPlan.problems()).hasSize(1);
            assertThat(missingEnvPlan.problems()).hasSize(1);
            assertThat(existingEnvPlan.problems().getFirst()).isEqualTo(missingEnvPlan.problems().getFirst());
            assertThat(existingEnvPlan.problems().getFirst().code()).isEqualTo("SETTINGS_FILE");
            assertThat(existingEnvPlan.problems().getFirst().message()).contains("cannot be read: IOException");
        } finally {
            Files.deleteIfExists(linkedDir);
        }
    }
}
