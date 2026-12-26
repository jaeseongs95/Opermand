package io.github.jaeseongs95.opermand.migrate.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class OptionsParserAndCommandTest {

    private final OptionsParser parser = new OptionsParser();

    @VeridgerCase("SSH_PORTAL-TC-CLI-0045")
    @Test
    @DisplayName("OptionsParser validates positional arguments, unknown options, required options, flags, budgets, and env-file pairs")
    void optionsParserValidation(@TempDir Path tempDir) throws Exception {
        Path src = tempDir.resolve("src");
        Path dst = tempDir.resolve("dst");
        Path envIn = tempDir.resolve("legacy.env");
        Path envOut = tempDir.resolve("v3.env");
        Files.createDirectories(src);
        Files.writeString(envIn, "BRIDGE_PORT=8080\n", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> parser.parse(new String[] {"positional"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("unexpected argument");
        assertThatThrownBy(() -> parser.parse(new String[] {"--bogus=1"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("unknown option");
        assertThatThrownBy(() -> parser.parse(new String[] {"--target=" + dst}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("--source is required");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("--target is required");

        assertThatThrownBy(() -> parser.parse(new String[] {"--source=", "--target=" + dst}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("exactly one value");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--source=" + src, "--target=" + dst}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("exactly one value");

        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + envIn}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("go together");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-out=" + envOut}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("go together");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + envIn, "--env-out=" + envIn}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("never changed");

        // Same file via non-identical path text (hard link)
        Path hardLink = tempDir.resolve("legacy-link.env");
        Files.createLink(hardLink, envIn);
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + envIn, "--env-out=" + hardLink}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("never changed");

        // Explicit flag values and invalid flag value
        MigrateOptions dryTrue = parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--dry-run=true", "--unknown-budget=5"});
        assertThat(dryTrue.dryRun()).isTrue();
        assertThat(dryTrue.unknownBudget()).isEqualTo(5);
        assertThat(dryTrue.storeExists()).isFalse();
        assertThat(dryTrue.springDefaults()).containsKey("spring.datasource.url");

        MigrateOptions dryFalse = parser.parse(new String[] {"--source=" + src, "--spring.datasource.url=jdbc:h2:mem:custom", "--dry-run=false"});
        assertThat(dryFalse.dryRun()).isFalse();
        assertThat(dryFalse.customDatabase()).isTrue();
        assertThat(dryFalse.storeExists()).isTrue();
        assertThat(dryFalse.springDefaults()).doesNotContainKey("spring.datasource.url");

        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--dry-run=maybe"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("flag");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--dry-run=true", "--dry-run=false"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("flag");

        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--unknown-budget=0"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("at least 1");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--unknown-budget=abc"}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("at least 1")
            .hasCauseInstanceOf(NumberFormatException.class);
        assertThat(new UsageException("io compare failed", new java.io.IOException("boom")).getCause())
            .isInstanceOf(java.io.IOException.class);

        Path semiTarget = tempDir.resolve("bad;INIT=RUNSCRIPT");
        assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + semiTarget}))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("delimiter");
        assertThatThrownBy(() -> new MigrateOptions(src, semiTarget, false, 10, false, null, null))
            .isInstanceOf(IllegalArgumentException.class);

        // --spring.* option names and values reject hidden/control characters via UsageException.
        for (String hidden : java.util.List.of(
            "val" + Character.toString(0x202E),
            "val" + Character.toString(0x200B),
            "val\u0007",
            "val\uD800"
        )) {
            assertThatThrownBy(() -> parser.parse(new String[] {
                "--source=" + src,
                "--target=" + dst,
                "--spring.custom.value=" + hidden
            }))
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("control or hidden character");
        }
        assertThatThrownBy(() -> parser.parse(new String[] {
            "--source=" + src,
            "--target=" + dst,
            "--spring.bad" + Character.toString(0x200B) + "=ok"
        }))
            .isInstanceOf(UsageException.class)
            .hasMessageContaining("control or hidden character");

        // UNC, mixed-slash UNC, Win32 device, drive-relative, and reserved device names must be rejected before OS I/O
        for (String unsafePath : java.util.List.of(
            "\\\\127.0.0.1\\nonexistent-share\\data",
            "//127.0.0.1/nonexistent-share/data",
            "\\/127.0.0.1/nonexistent-share/data",
            "/\\127.0.0.1/nonexistent-share/data",
            "\\\\.\\pipe\\opermand",
            "C:relative\\path",
            "NUL",
            "CON "
        )) {
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + unsafePath, "--target=" + dst}))
                .as("--source=%s", unsafePath)
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("local path");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + unsafePath}))
                .as("--target=%s", unsafePath)
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("local path");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + unsafePath, "--env-out=" + envOut}))
                .as("--env-file=%s", unsafePath)
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("local path");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + envIn, "--env-out=" + unsafePath}))
                .as("--env-out=%s", unsafePath)
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("local path");
        }

        // Hidden/control characters and lone surrogates are rejected across all path flags (including --target without --env-file).
        for (String hiddenPath : java.util.List.of(
            src + Character.toString(0x202E),
            src + Character.toString(0x200B),
            src + Character.toString(0x2028),
            src + "\uD800"
        )) {
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + hiddenPath, "--target=" + dst}))
                .as("--source hidden")
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("control or hidden character");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + hiddenPath}))
                .as("--target hidden")
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("control or hidden character");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + hiddenPath, "--env-out=" + envOut}))
                .as("--env-file hidden")
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("control or hidden character");
            assertThatThrownBy(() -> parser.parse(new String[] {"--source=" + src, "--target=" + dst, "--env-file=" + envIn, "--env-out=" + hiddenPath}))
                .as("--env-out hidden")
                .isInstanceOf(UsageException.class)
                .hasMessageContaining("control or hidden character");
        }

        // mklink argument validator rejects cmd/batch metacharacters and control characters.
        for (String badMklink : java.util.List.of(
            "amp&link", "pipe|link", "caret^link", "lt<link", "gt>link",
            "pct%link", "bang!link", "quote\"link", "lp(link", "rp)link",
            "semi;link", "comma,link", "eq=link", "del\u007Flink"
        )) {
            assertThatThrownBy(() -> io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createNtfsJunction(tempDir.resolve(badMklink), src))
                .as("mklink rejects %s", badMklink)
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0046")
    @Test
    @DisplayName("MigrateCommand reports error exit code when source path is not a directory")
    void migrateCommandNonDirectorySource(@TempDir Path tempDir) throws Exception {
        Path notADir = tempDir.resolve("regular-file.txt");
        Files.writeString(notADir, "hello", StandardCharsets.UTF_8);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit = new MigrateCommand(new PrintStream(buffer, true, StandardCharsets.UTF_8))
            .run(new String[] {"--source=" + notADir, "--target=" + tempDir.resolve("dst")});
        assertThat(exit).isEqualTo(1);
        assertThat(buffer.toString(StandardCharsets.UTF_8)).contains("not a folder");

        // History present + custom datasource without --target + env-file -> history error prevents settings write
        Path srcWithOps = tempDir.resolve("src-ops");
        Files.createDirectories(srcWithOps);
        Files.writeString(srcWithOps.resolve("operations.sqlite"), "placeholder", StandardCharsets.UTF_8);
        Path envIn = tempDir.resolve("in.env");
        Files.writeString(envIn, "BRIDGE_MCP_PORT=39124\n", StandardCharsets.UTF_8);
        Path envOut = tempDir.resolve("out.env");
        ByteArrayOutputStream buf2 = new ByteArrayOutputStream();
        int exit2 = new MigrateCommand(new PrintStream(buf2, true, StandardCharsets.UTF_8))
            .run(new String[] {
                "--source=" + srcWithOps,
                "--spring.datasource.url=jdbc:h2:mem:no_target",
                "--env-file=" + envIn,
                "--env-out=" + envOut
            });
        assertThat(exit2).isEqualTo(1);
        assertThat(Files.exists(envOut)).isFalse();
        assertThat(buf2.toString(StandardCharsets.UTF_8)).contains("not written");

        // Two distinct existing files pass sameFile check, whereas same existing file via unnormalized alias fails
        Path existingOut = tempDir.resolve("existing-out.env");
        Files.writeString(existingOut, "BRIDGE_MCP_PORT=39124\n", StandardCharsets.UTF_8);
        MigrateOptions distinctExisting = new OptionsParser().parse(new String[] {
            "--source=" + srcWithOps,
            "--target=" + tempDir.resolve("t-distinct"),
            "--env-file=" + envIn,
            "--env-out=" + existingOut
        });
        assertThat(distinctExisting.envFile()).isEqualTo(envIn.toAbsolutePath());
        assertThat(distinctExisting.envOut()).isEqualTo(existingOut.toAbsolutePath());
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0047")
    @Test
    @DisplayName("MigrateCommand refuses a linked target ancestor (NTFS junction on Windows, symlink on POSIX) without creating directories inside external target")
    void migrateCommandRefusesLinkedTargetAncestorWithoutSideEffects(@TempDir Path tempDir) throws Exception {
        Path srcWithOps = Files.createDirectories(tempDir.resolve("src-ops-link"));
        Files.writeString(srcWithOps.resolve("operations.sqlite"), "placeholder", StandardCharsets.UTF_8);
        Path externalTarget = Files.createDirectories(tempDir.resolve("external-target"));
        Path linkedParent = createDirectoryLink(tempDir.resolve("linked-target"), externalTarget);
        try {
            Path targetInsideLink = linkedParent.resolve("new-child-dir");
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            int exit = new MigrateCommand(new PrintStream(buffer, true, StandardCharsets.UTF_8))
                .run(new String[] {"--source=" + srcWithOps, "--target=" + targetInsideLink});
            assertThat(exit).isEqualTo(1);
            assertThat(Files.exists(externalTarget.resolve("new-child-dir"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            Files.deleteIfExists(linkedParent);
        }
    }

    private static Path createDirectoryLink(Path link, Path target) throws Exception {
        return io.github.jaeseongs95.opermand.migrate.TestMigrateFsLinks.createDirectoryLink(link, target);
    }
}
