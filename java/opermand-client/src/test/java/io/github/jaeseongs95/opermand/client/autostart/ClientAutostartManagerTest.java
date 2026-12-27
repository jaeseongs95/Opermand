package io.github.jaeseongs95.opermand.client.autostart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("CLI")
class ClientAutostartManagerTest {

    @VeridgerCase("SSH_PORTAL-TC-CLI-0048")
    @Test
    @DisplayName("Windows HKCU Run enforces 260-char ceiling and invokes reg.exe add/delete")
    void windowsRunRespects260CharCeiling(@TempDir Path tempDir) {
        RecordingRunner runner = new RecordingRunner();
        ClientAutostartManager manager = new ClientAutostartManager(runner);
        Path exe = tempDir.resolve("bin with space").resolve("node.exe").toAbsolutePath();
        AutostartConfig shortConfig = new AutostartConfig(
            "opermand-watch",
            exe,
            List.of("watch.mjs"),
            tempDir.toAbsolutePath(),
            tempDir.toAbsolutePath()
        );

        String cmd = manager.buildWindowsRunCommand(shortConfig);
        assertThat(cmd).startsWith("\"" + exe + "\" watch.mjs");
        assertThat(cmd.length()).isLessThanOrEqualTo(ClientAutostartManager.WINDOWS_RUN_COMMAND_MAX_CHARS);

        ClientAutostartManager.Registration reg = manager.register(ClientPlatform.WINDOWS, shortConfig);
        assertThat(reg.platform()).isEqualTo(ClientPlatform.WINDOWS);
        assertThat(runner.commands).hasSize(1);
        assertThat(runner.commands.getFirst().getFirst()).endsWith("\\System32\\reg.exe");
        assertThat(runner.commands.getFirst()).contains("add", ClientAutostartManager.WINDOWS_RUN_KEY, "/v", "opermand-watch");

        manager.unregister(ClientPlatform.WINDOWS, shortConfig);
        assertThat(runner.commands).hasSize(2);
        assertThat(runner.commands.get(1).getFirst()).endsWith("\\System32\\reg.exe");
        assertThat(runner.commands.get(1)).contains("delete", ClientAutostartManager.WINDOWS_RUN_KEY, "/v", "opermand-watch");

        AutostartConfig overLimit = new AutostartConfig(
            "opermand-watch",
            exe,
            List.of("--arg=" + "x".repeat(260)),
            tempDir.toAbsolutePath(),
            tempDir.toAbsolutePath()
        );
        assertThatThrownBy(() -> manager.register(ClientPlatform.WINDOWS, overLimit))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("260");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0049")
    @Test
    @DisplayName("Linux systemd --user installs WantedBy=default.target unit and cleans up on unregister")
    void linuxSystemdUserRegistersWantedByDefaultTarget(@TempDir Path tempDir) throws Exception {
        RecordingRunner runner = new RecordingRunner();
        ClientAutostartManager manager = new ClientAutostartManager(runner);
        Path home = tempDir.resolve("home").toAbsolutePath();
        Path exe = tempDir.resolve("bin/node").toAbsolutePath();
        AutostartConfig config = new AutostartConfig(
            "opermand-watch",
            exe,
            List.of("opermand-client.jar", "watch"),
            home,
            tempDir.resolve("work dir").toAbsolutePath()
        );

        ClientAutostartManager.Registration reg = manager.register(ClientPlatform.LINUX, config);
        Path unitPath = manager.systemdUserUnitPath(config);
        assertThat(unitPath).isEqualTo(Path.of(reg.location()));
        assertThat(Files.isRegularFile(unitPath)).isTrue();
        String content = Files.readString(unitPath, StandardCharsets.UTF_8);
        assertThat(content).contains("WantedBy=default.target", "NoNewPrivileges=yes", "Type=simple");
        assertThat(runner.commands).hasSize(2);
        assertThat(runner.commands.get(0)).containsExactly("systemctl", "--user", "daemon-reload");
        assertThat(runner.commands.get(1)).containsExactly("systemctl", "--user", "enable", "--now", "--", "opermand-watch.service");

        manager.unregister(ClientPlatform.LINUX, config);
        assertThat(Files.exists(unitPath)).isFalse();
        assertThat(runner.commands).hasSize(4);
        assertThat(runner.commands.get(2)).containsExactly("systemctl", "--user", "disable", "--now", "--", "opermand-watch.service");
        assertThat(runner.commands.get(3)).containsExactly("systemctl", "--user", "daemon-reload");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0050")
    @Test
    @DisplayName("AutostartConfig and command runner reject malformed entry names, relative paths, and non-zero command exits")
    void configAndFailureValidation(@TempDir Path tempDir) {
        Path abs = tempDir.toAbsolutePath();
        assertThatThrownBy(() -> new AutostartConfig("../bad", abs, List.of(), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", Path.of("relative"), List.of(), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of(), Path.of("rel-home"), abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\narg"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);

        ClientAutostartManager failingManager = new ClientAutostartManager(new RecordingRunner(1));
        AutostartConfig config = new AutostartConfig("good", abs, List.of("ok"), abs, abs);
        assertThatThrownBy(() -> failingManager.unregister(ClientPlatform.WINDOWS, config))
            .isInstanceOf(IllegalStateException.class);

        AutostartConfig quoted = new AutostartConfig("good", abs, List.of("bad\"quote"), abs, abs);
        assertThatThrownBy(() -> failingManager.buildWindowsRunCommand(quoted)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> failingManager.renderSystemdUserUnit(quoted)).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0051")
    @Test
    @DisplayName("AutostartConfig rejects dotted traversal names, relative working directories, CR and NUL arguments, and manager wraps Linux IO errors")
    void autostartAdditionalBoundariesAndIoErrors(@TempDir Path tempDir) throws Exception {
        Path abs = tempDir.toAbsolutePath();
        assertThatThrownBy(() -> new AutostartConfig("bad..name", abs, List.of(), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of(), abs, Path.of("rel-work")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\rarg"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\0arg"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);

        RecordingRunner runner = new RecordingRunner();
        ClientAutostartManager manager = new ClientAutostartManager(runner);
        AutostartConfig pctConfig = new AutostartConfig("good", abs.resolve("bin/node"), List.of("--fmt=%s"), abs, abs);
        assertThat(manager.renderSystemdUserUnit(pctConfig)).contains("\"--fmt=%%s\"");

        Path blockedHome = tempDir.resolve("blocked-home").toAbsolutePath();
        Files.createDirectories(blockedHome);
        Files.writeString(blockedHome.resolve(".config"), "blocking file", StandardCharsets.UTF_8);
        AutostartConfig writeFailConfig = new AutostartConfig("good", abs.resolve("bin/node"), List.of(), blockedHome, abs);
        assertThatThrownBy(() -> manager.register(ClientPlatform.LINUX, writeFailConfig))
            .isInstanceOf(UncheckedIOException.class)
            .hasMessageContaining("Failed writing systemd --user unit");

        Path deleteHome = tempDir.resolve("delete-home").toAbsolutePath();
        AutostartConfig deleteFailConfig = new AutostartConfig("good", abs.resolve("bin/node"), List.of(), deleteHome, abs);
        Path unitDir = manager.systemdUserUnitPath(deleteFailConfig);
        Files.createDirectories(unitDir);
        Files.writeString(unitDir.resolve("nonempty"), "x", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> manager.unregister(ClientPlatform.LINUX, deleteFailConfig))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Expected regular file");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0052")
    @Test
    @DisplayName("Autostart quotes trailing Windows backslashes, escapes systemd syntax tokens, and uses SystemRoot for reg.exe")
    void quotesBackslashesSystemdSyntaxAndResolvesSystemRoot(@TempDir Path tempDir) {
        RecordingRunner runner = new RecordingRunner();
        ClientAutostartManager manager = new ClientAutostartManager(runner, "D:\\WinCustom\\");
        assertThat(manager.resolveWindowsRegExe()).isEqualTo("D:\\WinCustom\\System32\\reg.exe");

        Path exe = tempDir.resolve("bin dir").resolve("node.exe").toAbsolutePath();
        Path workDir = tempDir.resolve("Program Files").toAbsolutePath();
        AutostartConfig cfg = new AutostartConfig(
            "opermand-watch",
            exe,
            List.of("dir with space\\", "arg$val;semi'q\\tail%1"),
            tempDir.toAbsolutePath(),
            workDir
        );

        String winCmd = manager.buildWindowsRunCommand(cfg);
        assertThat(winCmd).contains("\"dir with space\\\\\"");

        String unit = manager.renderSystemdUserUnit(cfg);
        assertThat(unit).contains("\"arg$$val;semi\\'q\\\\tail%%1\"");
        assertThat(unit).doesNotContain("\\;");
        // Standalone semicolon argument is double-quoted with literal ';' (no backslash prefix)
        AutostartConfig semiCfg = new AutostartConfig("opermand-watch", exe, List.of("foo;bar"), tempDir.toAbsolutePath(), workDir);
        assertThat(manager.renderSystemdUserUnit(semiCfg)).contains("\"foo;bar\"").doesNotContain("\\;");
        // WorkingDirectory must NOT be double-quoted and must only escape % -> %%
        assertThat(unit).contains("WorkingDirectory=" + workDir + "\n");
        assertThat(unit).doesNotContain("WorkingDirectory=\"");

        // WorkingDirectory with % and shell characters escapes % -> %% without ExecStart quoting
        Path specialWorkDir = tempDir.resolve("app 100% dir's;home").toAbsolutePath();
        AutostartConfig specialCfg = new AutostartConfig(
            "opermand-watch",
            exe,
            List.of("", "--flag", ""),
            tempDir.toAbsolutePath(),
            specialWorkDir
        );
        String specialUnit = manager.renderSystemdUserUnit(specialCfg);
        assertThat(specialUnit).contains("WorkingDirectory=" + specialWorkDir.toString().replace("%", "%%") + "\n");
        assertThat(specialUnit).doesNotContain("WorkingDirectory=\"");
        // Empty arguments are preserved as explicit "" tokens in both Windows Run and systemd ExecStart;
        // leading '-' tokens are quoted in systemd ExecStart so directive/prefix parsing cannot misread them.
        assertThat(specialUnit).contains("ExecStart=\"" + exe.toString().replace("\\", "\\\\") + "\" \"\" \"--flag\" \"\"\n");
        assertThat(manager.buildWindowsRunCommand(specialCfg)).contains("\"" + exe + "\" \"\" --flag \"\"");

        // AutostartConfig rejects UNC, mixed-slash UNC, extended device paths, ADS, and reserved device names
        for (Path bad : List.of(
            Path.of("\\\\127.0.0.1\\share\\app.exe"),
            io.github.jaeseongs95.opermand.client.TestClientFsLinks.syntheticPath("//127.0.0.1/share/app.exe"),
            Path.of("\\/127.0.0.1/share/app.exe"),
            io.github.jaeseongs95.opermand.client.TestClientFsLinks.syntheticPath("\\\\?\\C:\\app.exe"),
            tempDir.resolve("CON").toAbsolutePath(),
            io.github.jaeseongs95.opermand.client.TestClientFsLinks.syntheticPath(tempDir.toAbsolutePath() + "\\app.exe:ads")
        )) {
            assertThatThrownBy(() -> new AutostartConfig("good", bad, List.of(), tempDir.toAbsolutePath(), tempDir.toAbsolutePath()))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new AutostartConfig("good", exe, List.of(), tempDir.toAbsolutePath(), bad))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0053")
    @Test
    @DisplayName("resolveWindowsRegExe normalizes blank/root/slash SystemRoot values and rejects control chars, UNC, traversal, and non-rooted paths")
    void resolveWindowsRegExeValidatesSystemRootBoundariesAndRejectsUnsafePaths() {
        RecordingRunner runner = new RecordingRunner();

        // Blank SystemRoot falls back to default C:\Windows; drive root avoids double backslash; forward slashes normalize
        assertThat(new ClientAutostartManager(runner, "   ").resolveWindowsRegExe()).isEqualTo("C:\\Windows\\System32\\reg.exe");
        assertThat(new ClientAutostartManager(runner, "D:\\").resolveWindowsRegExe()).isEqualTo("D:\\System32\\reg.exe");
        assertThat(new ClientAutostartManager(runner, "D:/WinCustom//").resolveWindowsRegExe()).isEqualTo("D:\\WinCustom\\System32\\reg.exe");

        // Control characters (including C1 ISO control U+0085 NEL) rejected fail-closed
        for (String badControl : List.of("C:\\Win\0dow", "C:\\Win\rdow", "C:\\Win\ndow", "C:\\Win\u0085dow")) {
            ClientAutostartManager mgr = new ClientAutostartManager(runner, badControl);
            assertThatThrownBy(mgr::resolveWindowsRegExe)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("control characters");
        }

        // UNC and relative traversal paths rejected fail-closed
        for (String badTraversal : List.of("\\\\attacker\\share", "//attacker/share", "C:\\..\\Windows", "C:\\Windows\\..", "..")) {
            ClientAutostartManager mgr = new ClientAutostartManager(runner, badTraversal);
            assertThatThrownBy(mgr::resolveWindowsRegExe)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UNC or relative traversal");
        }

        // Non-rooted or malformed Windows drive paths rejected fail-closed
        for (String badRoot : List.of("C:", "1:\\Windows", "C;\\Windows", "C:Windows")) {
            ClientAutostartManager mgr = new ClientAutostartManager(runner, badRoot);
            assertThatThrownBy(mgr::resolveWindowsRegExe)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rooted Windows path");
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0054")
    @Test
    @DisplayName("AutostartConfig rejects null arguments and control characters across executable, home, workdir, and arguments")
    void autostartConfigRejectsNullArgsAndControlCharsInPaths(@TempDir Path tempDir) {
        Path abs = tempDir.toAbsolutePath();

        List<String> argsWithNull = new ArrayList<>();
        argsWithNull.add("--ok");
        argsWithNull.add(null);
        assertThatThrownBy(() -> new AutostartConfig("good", abs, argsWithNull, abs, abs))
            .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\u007Fdel"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\u0007bel"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of("bad\u0085nel"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");

        Path controlPath = absoluteSyntheticPath("/tmp/dir\nwith-newline");
        Path delPath = absoluteSyntheticPath("/tmp/dir\u007Fwith-del");
        assertThatThrownBy(() -> new AutostartConfig("good", controlPath, List.of(), abs, abs))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("executablePath")
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of(), controlPath, abs))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("userHomeDir")
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of(), abs, delPath))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("workingDirectory")
            .hasMessageContaining("control characters");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0055")
    @Test
    @DisplayName("renderSystemdUserUnit rejects WorkingDirectory with trailing backslash, outer whitespace, systemd prefix chars, empty, or control chars")
    void renderSystemdUserUnitRejectsLineContinuationAndUnsafeWorkingDirectories(@TempDir Path tempDir) {
        RecordingRunner runner = new RecordingRunner();
        ClientAutostartManager manager = new ClientAutostartManager(runner);
        Path exe = tempDir.resolve("bin/opermand").toAbsolutePath();
        Path home = tempDir.toAbsolutePath();

        // Trailing backslash would trigger systemd.syntax(7) line continuation and merge ExecStart= into WorkingDirectory=
        Path trailingBackslashDir = absoluteSyntheticPath("/opt/opermand\\");
        AutostartConfig trailingBackslashCfg = new AutostartConfig("opermand-watch", exe, List.of("--daemon"), home, trailingBackslashDir);
        assertThatThrownBy(() -> manager.renderSystemdUserUnit(trailingBackslashCfg))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("backslash");

        // Leading or trailing whitespace is rejected by both AutostartConfig and formatSystemdWorkingDirectory
        Path leadingSpaceDir = absoluteSyntheticPath(" /opt/opermand");
        assertThatThrownBy(() -> new AutostartConfig("opermand-watch", exe, List.of(), home, leadingSpaceDir))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("whitespace");
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(leadingSpaceDir))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("whitespace");

        Path trailingSpaceDir = absoluteSyntheticPath("/opt/opermand ");
        assertThatThrownBy(() -> new AutostartConfig("opermand-watch", exe, List.of(), home, trailingSpaceDir))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("whitespace");
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(trailingSpaceDir))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("whitespace");

        // Systemd WorkingDirectory directive prefixes ('-' optional dir, '~' home dir) must be rejected
        assertThatThrownBy(() -> new AutostartConfig("opermand-watch", exe, List.of(), home, absoluteSyntheticPath("-/opt/opermand")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("dash");
        AutostartConfig tildeCfg = new AutostartConfig("opermand-watch", exe, List.of(), home, absoluteSyntheticPath("~/opermand"));
        assertThatThrownBy(() -> manager.renderSystemdUserUnit(tildeCfg))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("systemd prefix");
        for (String prefixed : List.of("-/opt/opermand", "~/opermand")) {
            assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath(prefixed)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("systemd prefix");
        }

        // Direct boundary checks on formatSystemdWorkingDirectory
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("empty");
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("/opt/\u0007dir")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("/opt/\u007Fdir")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("/opt/app\u0085ExecStart=/bin/evil")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control characters");
        assertThat(ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("/opt/app 100% dir")))
            .isEqualTo("/opt/app 100%% dir");
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0056")
    @Test
    @DisplayName("Enforces autostart hardening: leading-dash entry names, Unicode format/line-sep chars, ADS/non-ASCII SystemRoot, systemd quoting, and symlinked unit dir refusal")
    void autostartHardeningBoundaries(@TempDir Path tempDir) throws Exception {
        Path abs = tempDir.toAbsolutePath();
        for (String badEntry : List.of("-foo", "bad\u2028name", "bad\u2029name", "bad\u200Bname")) {
            assertThatThrownBy(() -> new AutostartConfig(badEntry, abs, List.of(), abs, abs))
                .as("AutostartConfig entry %s", badEntry)
                .isInstanceOf(IllegalArgumentException.class);
        }
        for (String badArg : List.of("a\u2028b", "a\u2029b", "a\u200Bb")) {
            assertThatThrownBy(() -> new AutostartConfig("good", abs, List.of(badArg), abs, abs))
                .as("AutostartConfig arg %s", badArg)
                .isInstanceOf(IllegalArgumentException.class);
        }

        RecordingRunner runner = new RecordingRunner();
        assertThatThrownBy(() -> new ClientAutostartManager(runner, "가:\\Windows").resolveWindowsRegExe())
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClientAutostartManager(runner, "C:\\Windows:ads").resolveWindowsRegExe())
            .isInstanceOf(IllegalArgumentException.class);
        for (String trailingRoot : List.of("C:\\Windows.", "D:\\WinCustom.\\sub", "D:\\WinCustom \\sub")) {
            assertThatThrownBy(() -> new ClientAutostartManager(runner, trailingRoot).resolveWindowsRegExe())
                .as("resolveWindowsRegExe(%s)", trailingRoot)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dot or whitespace");
        }

        for (String badWd : List.of(
            "/opt/a\u2028b", "/opt/a\u2029b", "/opt/a\u200Bb", "/opt/a\"b",
            "+/opt/a", "@/opt/a", ":/opt/a", "!/opt/a"
        )) {
            assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath(badWd)))
                .as("formatSystemdWorkingDirectory(%s)", badWd)
                .isInstanceOf(IllegalArgumentException.class);
        }

        ClientAutostartManager manager = new ClientAutostartManager(runner);
        Path exe = tempDir.resolve("bin/node").toAbsolutePath();
        AutostartConfig quotedArgsCfg = new AutostartConfig(
            "opermand-watch", exe, List.of("+evil", "@spoof", ":colon", "!bang", "-dash"), abs, abs
        );
        String rendered = manager.renderSystemdUserUnit(quotedArgsCfg);
        assertThat(rendered).contains("\"+evil\" \"@spoof\" \":colon\" \"!bang\" \"-dash\"");

        // Symlinked/junctioned ~/.config/systemd/user must fail closed before invoking systemctl or deleting victim unit
        Path fakeHome = Files.createDirectories(tempDir.resolve("sym-home"));
        Path victimDir = Files.createDirectories(tempDir.resolve("victim-units"));
        Path victimUnit = Files.writeString(victimDir.resolve("opermand-watch.service"), "keep", StandardCharsets.UTF_8);
        Path systemdParent = Files.createDirectories(fakeHome.resolve(".config").resolve("systemd"));
        Path linkUnitDir = io.github.jaeseongs95.opermand.client.TestClientFsLinks.createDirectoryLink(
            systemdParent.resolve("user"), victimDir
        );
        try {
            AutostartConfig symCfg = new AutostartConfig("opermand-watch", exe, List.of(), fakeHome, abs);
            assertThatThrownBy(() -> manager.unregister(ClientPlatform.LINUX, symCfg))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.exists(victimUnit)).isTrue();
            assertThat(runner.commands).isEmpty();
        } finally {
            Files.deleteIfExists(linkUnitDir);
        }
    }

    private static Path absoluteSyntheticPath(String rawPath) {
        return (Path) java.lang.reflect.Proxy.newProxyInstance(
            Path.class.getClassLoader(),
            new Class<?>[]{Path.class},
            (_, method, _) -> switch (method.getName()) {
                case "toString" -> rawPath;
                case "isAbsolute" -> true;
                case "getNameCount" -> 0;
                case "getRoot" -> null;
                default -> throw new AssertionError("Unexpected Path method: " + method.getName());
            }
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-CLI-0122")
    @Test
    @DisplayName("AutostartConfig and formatSystemdWorkingDirectory reject supplementary-plane FORMAT code point U+E0001")
    void rejectsSupplementaryFormatCodePoint(@TempDir Path tempDir) {
        String tag = "\uDB40\uDC01"; // U+E0001 LANGUAGE TAG (Character.FORMAT)
        Path exe = tempDir.resolve("bin/opermand").toAbsolutePath();
        Path abs = tempDir.toAbsolutePath();
        assertThatThrownBy(() -> new AutostartConfig("opermand-watch", exe, List.of("a" + tag + "b"), abs, abs))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ClientAutostartManager.formatSystemdWorkingDirectory(absoluteSyntheticPath("/opt/a" + tag + "b")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class RecordingRunner implements CommandRunner {

        private final List<List<String>> commands = new ArrayList<>();
        private final int exitCode;

        private RecordingRunner() {
            this(0);
        }

        private RecordingRunner(int exitCode) {
            this.exitCode = exitCode;
        }

        @Override
        public CommandResult run(List<String> command) {
            commands.add(List.copyOf(command));
            return new CommandResult(exitCode, "", "");
        }

        @Override
        public long spawnDetached(List<String> command, Path workingDirectory) {
            commands.add(List.copyOf(command));
            return 1001L;
        }
    }
}
