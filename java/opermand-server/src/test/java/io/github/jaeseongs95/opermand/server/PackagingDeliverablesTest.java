package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies OS packaging deliverables (Debian, RPM, Linux installer, systemd, and Windows procrun installers)
 * for format integrity, non-root execution, strict permissions, and locale-independent Windows ACL SIDs.
 */
class PackagingDeliverablesTest {

    private static final List<String> REQUIRED_PACKAGING_FILES = List.of(
        "packaging/debian/control",
        "packaging/debian/postinst",
        "packaging/debian/prerm",
        "packaging/debian/postrm",
        "packaging/debian/opermand.service",
        "packaging/debian/build-deb.sh",
        "packaging/linux/install-server.sh",
        "packaging/rpm/opermand.spec",
        "packaging/rpm/build-rpm.sh",
        "packaging/windows/install-service.ps1",
        "packaging/windows/uninstall-service.ps1"
    );

    @Test
    @DisplayName("all 11 OS packaging deliverables exist, are non-empty valid UTF-8 without BOM, and use LF line endings")
    void allDeliverablesExistWithUtf8AndLfLineEndings() throws IOException {
        Path repoRoot = findRepoRoot();
        for (String relativePath : REQUIRED_PACKAGING_FILES) {
            Path file = repoRoot.resolve(relativePath);
            assertThat(Files.isRegularFile(file))
                .as("packaging deliverable exists: %s", relativePath)
                .isTrue();

            byte[] bytes = Files.readAllBytes(file);
            assertThat(bytes.length)
                .as("packaging deliverable is non-empty: %s", relativePath)
                .isGreaterThan(0);

            assertThat(hasUtf8Bom(bytes))
                .as("packaging deliverable has no UTF-8 BOM: %s", relativePath)
                .isFalse();

            String decoded = decodeStrictUtf8(bytes, relativePath);
            assertThat(decoded)
                .as("packaging deliverable uses LF line endings without CR: %s", relativePath)
                .doesNotContain("\r")
                .endsWith("\n");
        }
    }

    @Test
    @DisplayName("systemd unit runs non-root opermand user with native access and strict sandboxing")
    void systemdUnitEnforcesNonRootNativeAccessAndSandboxing() throws IOException {
        String unit = readRepoFile("packaging/debian/opermand.service");

        assertThat(unit).contains("User=opermand");
        assertThat(unit).contains("Group=opermand");
        assertThat(unit).contains("EnvironmentFile=/etc/opermand/opermand.env");
        assertThat(unit).contains("ExecStart=/usr/bin/java --enable-native-access=ALL-UNNAMED -jar /usr/lib/opermand/opermand.jar");
        assertThat(unit).contains("BRIDGE_DATA_DIR=/var/lib/opermand");
        assertThat(unit).contains("BRIDGE_MCP_PORT=39124");
        assertThat(unit).contains("BRIDGE_ADMIN_PORT=39125");
        assertThat(unit).contains("NoNewPrivileges=yes");
        assertThat(unit).contains("PrivateTmp=yes");
        assertThat(unit).contains("ProtectSystem=strict");
        assertThat(unit).contains("ReadWritePaths=/var/lib/opermand /usr/lib/opermand");
        assertThat(unit).contains("Restart=on-failure");
        assertThat(unit).contains("RestartPreventExitStatus=78");
        assertThat(unit).contains("UMask=0077");
    }

    @Test
    @DisplayName("Debian packaging metadata, lifecycle scripts, and builder enforce non-root permissions and purge semantics")
    void debianPackagingEnforcesPermissionsAndLifecycle() throws IOException {
        String control = readRepoFile("packaging/debian/control");
        assertThat(control).contains("Package: opermand");
        assertThat(control).contains("Architecture: all");
        assertThat(control).contains("openjdk-25-jre-headless");
        assertThat(control).contains("java25-runtime-headless");
        assertThat(control).doesNotContain("java21");
        assertThat(control).contains("unprivileged systemd service");

        String postinst = readRepoFile("packaging/debian/postinst");
        assertThat(postinst).startsWith("#!/bin/sh\n");
        assertThat(postinst).contains("adduser --system");
        assertThat(postinst).contains("opermand");
        assertThat(postinst).contains("refuse_symlink()");
        assertThat(postinst).contains("[ -L \"$1\" ]");
        assertThat(postinst).contains("install -d -m 0700 -o opermand -g opermand /var/lib/opermand");
        assertThat(postinst).contains("install -d -m 0750 -o root -g opermand /etc/opermand");
        assertThat(postinst).contains("chown -h opermand:opermand /usr/lib/opermand/opermand.jar");
        assertThat(postinst).contains("runuser -u opermand -- chmod 0640 /usr/lib/opermand/opermand.jar");
        assertThat(postinst).doesNotContain("\n                    chmod 0640 /usr/lib/opermand/opermand.jar");
        assertThat(postinst).doesNotContain("chown -R");
        assertThat(postinst).contains("chown -h root:root /etc/opermand/opermand.env");
        assertThat(postinst).contains("chmod 0600 /etc/opermand/opermand.env");
        assertThat(postinst).contains("systemctl daemon-reload");

        String prerm = readRepoFile("packaging/debian/prerm");
        assertThat(prerm).startsWith("#!/bin/sh\n");
        assertThat(prerm).contains("systemctl stop opermand.service");
        assertThat(prerm).contains("systemctl disable opermand.service");

        String postrm = readRepoFile("packaging/debian/postrm");
        assertThat(postrm).startsWith("#!/bin/sh\n");
        Matcher purgeCase = Pattern.compile("purge\\)(.*?);;", Pattern.DOTALL).matcher(postrm);
        assertThat(purgeCase.find()).as("postrm defines a purge) branch").isTrue();
        String purgeBlock = purgeCase.group(1);
        assertThat(purgeBlock).contains("/var/lib/opermand");
        assertThat(purgeBlock).contains("/etc/opermand/opermand.env");

        String nonPurgeCases = postrm.substring(purgeCase.end());
        assertThat(nonPurgeCases).doesNotContain("rm -rf /var/lib/opermand");
        assertThat(nonPurgeCases).doesNotContain("rm -f /etc/opermand");

        String buildDeb = readRepoFile("packaging/debian/build-deb.sh");
        assertThat(buildDeb).startsWith("#!/bin/sh\n");
        assertThat(buildDeb).contains("dpkg-deb --build");
        assertThat(buildDeb).contains("opermand-server.jar");
        assertThat(buildDeb).contains("opermand-server-*-exec.jar");
        assertThat(buildDeb).contains("chmod 0755 \"$STAGE_DIR\"");
        assertThat(buildDeb).contains("0755");
        assertThat(buildDeb).contains("0640");
        assertThat(buildDeb).contains("install -m 0640 \"$BUILT_JAR\" \"$STAGE_DIR/usr/lib/opermand/opermand.jar\"");
        assertThat(buildDeb).doesNotContain("install -m 0644 \"$BUILT_JAR\"");
    }

    @Test
    @DisplayName("RPM spec and builder enforce systemd scriptlets, ownership separation, and symlink checks")
    void rpmSpecAndBuilderEnforcePermissionsAndScriptlets() throws IOException {
        String spec = readRepoFile("packaging/rpm/opermand.spec");
        assertThat(spec).contains("Name:           opermand");
        assertThat(spec).contains("BuildArch:      noarch");
        assertThat(spec).contains("License:        AGPL-3.0-or-later");
        assertThat(spec).contains("java-25-openjdk-headless");
        assertThat(spec).doesNotContain("java-21");
        assertThat(spec).contains("useradd -r -g opermand -d /var/lib/opermand");
        assertThat(spec).contains("refuse_symlink()");
        assertThat(spec).contains("[ -L \"$1\" ]");
        assertThat(spec).contains("install -d -m 0700");
        assertThat(spec).contains("install -d -m 0750");
        assertThat(spec).contains("chown -h root:root /etc/opermand/opermand.env");
        assertThat(spec).contains("chmod 0600 %{buildroot}/etc/opermand/opermand.env");
        assertThat(spec).contains("%attr(0750,opermand,opermand) %dir /usr/lib/opermand");
        assertThat(spec).contains("%attr(0640,opermand,opermand) /usr/lib/opermand/opermand.jar");
        assertThat(spec).contains("%attr(0700,opermand,opermand) /var/lib/opermand");
        assertThat(spec).contains("%dir %attr(0750,root,opermand) /etc/opermand");
        assertThat(spec).contains("%config(noreplace) %attr(0600,root,root) /etc/opermand/opermand.env");
        assertThat(spec).contains("%systemd_post opermand.service");
        assertThat(spec).contains("%systemd_preun opermand.service");
        assertThat(spec).contains("%systemd_postun_with_restart opermand.service");

        String buildRpm = readRepoFile("packaging/rpm/build-rpm.sh");
        assertThat(buildRpm).startsWith("#!/bin/sh\n");
        assertThat(buildRpm).contains("rpmbuild -bb");
        assertThat(buildRpm).contains("opermand.spec");
        assertThat(buildRpm).contains("opermand.service");
    }

    @Test
    @DisplayName("Windows service installers validate canonical paths and harden ACLs using locale-independent SIDs only")
    void windowsInstallersUseProcrunSafePathsAndLocaleIndependentSidsOnly() throws IOException {
        String installPs1 = readRepoFile("packaging/windows/install-service.ps1");
        assertThat(installPs1).contains("prunsrv");
        assertThat(installPs1).contains("'--StartParams=--opermand.windows-service=true'");
        assertThat(installPs1).contains("'--JvmOptions=--enable-native-access=ALL-UNNAMED'");
        assertThat(installPs1).doesNotContain("--JvmOptions=\"");
        assertThat(installPs1).doesNotContain("if (Test-Path -LiteralPath $current)");
        assertThat(installPs1).contains("//IS//");
        assertThat(installPs1).contains("//US//");
        assertThat(installPs1).contains("NT AUTHORITY\\LocalService");
        assertThat(installPs1).contains("SetAccessRuleProtection");
        assertThat(installPs1).contains("-Dopermand.secret-env-file=");
        assertThat(installPs1).contains("-Dopermand.env.file=");
        assertThat(installPs1).contains("'--StopParams=0'");
        assertThat(installPs1).contains("ExpectedJarSha256");
        assertThat(installPs1).contains("ProgramData");
        assertThat(installPs1).contains("GetFullPath");
        assertThat(installPs1).contains("IsUnc");
        assertThat(installPs1).contains("ReparsePoint");
        assertThat(installPs1).contains("icacls.exe");
        assertThat(installPs1).contains("/inheritance:r");
        assertThat(installPs1).contains("*S-1-5-18:(OI)(CI)F");
        assertThat(installPs1).contains("*S-1-5-32-544:(OI)(CI)F");
        assertThat(installPs1).contains("*S-1-5-19");
        assertThat(installPs1).contains("*S-1-1-0");
        assertThat(installPs1).contains("*S-1-5-11");
        assertThat(installPs1).contains("*S-1-5-32-545");

        assertThat(installPs1)
            .doesNotContain("SYSTEM:")
            .doesNotContain("Administrators:")
            .doesNotContain("Users:")
            .doesNotContain("Everyone:")
            .contains("[#;\\x00-\\x1F\\x7F]");

        String uninstallPs1 = readRepoFile("packaging/windows/uninstall-service.ps1");
        assertThat(uninstallPs1).contains("//SS//");
        assertThat(uninstallPs1).contains("//DS//");
        assertThat(uninstallPs1).contains("GetFullPath");
        assertThat(uninstallPs1).contains("IsUnc");
        assertThat(uninstallPs1).contains("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]");
        assertThat(uninstallPs1).doesNotContain("if (Test-Path -LiteralPath $current)");
        assertThat(uninstallPs1).contains("Assert-SafePurgeTarget");
        assertThat(uninstallPs1).contains("Assert-NoNestedReparsePoints");
        assertThat(uninstallPs1).contains("[#;\\x00-\\x1F\\x7F]");

        String installSh = readRepoFile("packaging/linux/install-server.sh");
        assertThat(installSh).startsWith("#!/usr/bin/env bash\n");
        assertThat(installSh).contains("umask 077");
        assertThat(installSh).contains("refuse_symlink()");
        assertThat(installSh).contains("[[ -L \"$1\" ]]");
        assertThat(installSh).contains("[[ -d \"$INSTALL_JAR\" ]]");
        assertThat(installSh).contains("install -d -m 0750 -o root -g \"$SERVICE_GROUP\" \"$ENV_DIR\"");
        assertThat(installSh).contains("chown -h root:root \"$ENV_FILE\"");
        assertThat(installSh).contains("JAR_STAGE_DIR=$(mktemp -d /usr/lib/.opermand-stage.XXXXXX)");
        assertThat(installSh).contains("install -m 0640 -o \"$SERVICE_USER\" -g \"$SERVICE_GROUP\" -- \"$JAR_SRC\" \"$JAR_STAGE_DIR/opermand.jar\"");
        assertThat(installSh).contains("sha256sum -- \"$JAR_STAGE_DIR/opermand.jar\"");
        assertThat(installSh).contains("mv -fT -- \"$JAR_STAGE_DIR/opermand.jar\" \"$INSTALL_JAR\"");
        int stageIdx = installSh.indexOf("install -m 0640 -o \"$SERVICE_USER\" -g \"$SERVICE_GROUP\" -- \"$JAR_SRC\" \"$JAR_STAGE_DIR/opermand.jar\"");
        int shaIdx = installSh.indexOf("sha256sum -- \"$JAR_STAGE_DIR/opermand.jar\"");
        int mvIdx = installSh.indexOf("mv -fT -- \"$JAR_STAGE_DIR/opermand.jar\" \"$INSTALL_JAR\"");
        assertThat(stageIdx).isPositive();
        assertThat(shaIdx).isGreaterThan(stageIdx);
        assertThat(mvIdx).isGreaterThan(shaIdx);
        assertThat(installSh).doesNotContain("chown -R");
        assertThat(installSh).contains("SHA256_EXPECTED");
        assertThat(installSh).contains("JAVA_MAJOR");
        assertThat(installSh).doesNotContain("JDK 21+");

        String dockerfileJava = readRepoFile("docker/Dockerfile.java");
        assertThat(dockerfileJava).contains("eclipse-temurin:25-jdk-jammy@sha256:");
        assertThat(dockerfileJava).contains("eclipse-temurin:25-jre-jammy@sha256:");
        assertThat(dockerfileJava).contains("chmod +x ./gradlew");
        assertThat(dockerfileJava).contains("chmod 0700 /var/lib/opermand");
        assertThat(dockerfileJava).contains("--chown=0:0 --chmod=0444");
    }

    @Test
    @Tag("windows-only")
    @DisplayName("Windows service scripts pass PowerShell AST parsing and reject reserved device names, UNC paths, and dangling junctions")
    void windowsScriptsPassAstParseAndRejectUnsafePaths(@TempDir Path tempDir) throws Exception {
        Path repoRoot = findRepoRoot();
        Path installScript = repoRoot.resolve("packaging/windows/install-service.ps1").toAbsolutePath();
        Path uninstallScript = repoRoot.resolve("packaging/windows/uninstall-service.ps1").toAbsolutePath();

        String astCheck = """
            $ErrorActionPreference = 'Stop'
            foreach ($p in @('%s', '%s')) {
                $tokens = $null
                $errors = $null
                [void][System.Management.Automation.Language.Parser]::ParseFile($p, [ref]$tokens, [ref]$errors)
                if ($errors.Count -gt 0) {
                    throw "Parse errors in $($p): $($errors | ForEach-Object { $_.Message } | Out-String)"
                }
            }
            """.formatted(psLiteral(installScript.toString()), psLiteral(uninstallScript.toString()));
        CommandResult astResult = runPowershell(astCheck);
        assertThat(astResult.exitCode()).as("PowerShell AST check output: %s", astResult.output()).isZero();

        Path junctionTarget = Files.createDirectory(tempDir.resolve("target"));
        Path danglingJunction = TestAclAndLinkFixtures.createNtfsJunction(
            tempDir.resolve("dangling-junction"),
            junctionTarget
        );
        Files.delete(junctionTarget);

        String dummyJar = Files.writeString(tempDir.resolve("app.jar"), "stub", StandardCharsets.UTF_8).toString();
        String dummyPrunsrv = Files.writeString(tempDir.resolve("prunsrv.exe"), "stub", StandardCharsets.UTF_8).toString();
        String junctionChild = danglingJunction.resolve("prunsrv.exe").toString();

        CommandResult installReserved = runPowershell("& '%s' -PrunsrvPath 'C:\\temp\\CON\\prunsrv.exe' -JarPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyJar), psLiteral(tempDir.resolve("data").toString())));
        assertThat(installReserved.exitCode()).isNotZero();
        assertThat(installReserved.output()).contains("reserved Windows device name");

        CommandResult installReservedSpace = runPowershell("& '%s' -PrunsrvPath 'C:\\temp\\CON \\prunsrv.exe' -JarPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyJar), psLiteral(tempDir.resolve("data").toString())));
        assertThat(installReservedSpace.exitCode()).isNotZero();
        assertThat(installReservedSpace.output()).contains("reserved Windows device name");

        CommandResult installAds = runPowershell("& '%s' -PrunsrvPath '%s' -JarPath 'C:\\temp\\app.jar:stream' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyPrunsrv), psLiteral(tempDir.resolve("data").toString())));
        assertThat(installAds.exitCode()).isNotZero();
        assertThat(installAds.output()).contains("NTFS alternate data stream");

        CommandResult uninstallReserved = runPowershell("& '%s' -PrunsrvPath 'C:\\temp\\LPT1\\prunsrv.exe'"
            .formatted(psLiteral(uninstallScript.toString())));
        assertThat(uninstallReserved.exitCode()).isNotZero();
        assertThat(uninstallReserved.output()).contains("reserved Windows device name");

        CommandResult uninstallReservedSpace = runPowershell("& '%s' -PrunsrvPath 'C:\\temp\\LPT1 \\prunsrv.exe'"
            .formatted(psLiteral(uninstallScript.toString())));
        assertThat(uninstallReservedSpace.exitCode()).isNotZero();
        assertThat(uninstallReservedSpace.output()).contains("reserved Windows device name");

        CommandResult uninstallAds = runPowershell("& '%s' -PrunsrvPath 'C:\\temp\\prunsrv.exe:ads'"
            .formatted(psLiteral(uninstallScript.toString())));
        assertThat(uninstallAds.exitCode()).isNotZero();
        assertThat(uninstallAds.output()).contains("NTFS alternate data stream");

        CommandResult installJunction = runPowershell("& '%s' -PrunsrvPath '%s' -JarPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(junctionChild), psLiteral(dummyJar), psLiteral(tempDir.resolve("data2").toString())));
        assertThat(installJunction.exitCode()).isNotZero();
        assertThat(installJunction.output()).contains("Refusing reparse point");

        CommandResult uninstallJunction = runPowershell("& '%s' -PrunsrvPath '%s'"
            .formatted(psLiteral(uninstallScript.toString()), psLiteral(junctionChild)));
        assertThat(uninstallJunction.exitCode()).isNotZero();
        assertThat(uninstallJunction.output()).contains("Refusing reparse point");

        CommandResult installEnsureDirJunction = runPowershell("& '%s' -PrunsrvPath '%s' -JarPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyPrunsrv), psLiteral(dummyJar), psLiteral(danglingJunction.resolve("sub").toString())));
        assertThat(installEnsureDirJunction.exitCode()).isNotZero();
        assertThat(installEnsureDirJunction.output()).contains("Refusing reparse point");

        CommandResult installHashDelim = runPowershell("& '%s' -PrunsrvPath '%s' -JarPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyPrunsrv), psLiteral(dummyJar), psLiteral(tempDir.resolve("bad#dir").toString())));
        assertThat(installHashDelim.exitCode()).isNotZero();
        assertThat(installHashDelim.output()).contains("must not contain '#'");

        CommandResult installBadSha = runPowershell("& '%s' -PrunsrvPath '%s' -JarPath '%s' -InstallDir '%s' -DataRoot '%s' -ExpectedJarSha256 '%s'"
            .formatted(psLiteral(installScript.toString()), psLiteral(dummyPrunsrv), psLiteral(dummyJar),
                psLiteral(tempDir.resolve("inst-sha").toString()), psLiteral(tempDir.resolve("data-sha").toString()), "0".repeat(64)));
        assertThat(installBadSha.exitCode()).isNotZero();
        assertThat(installBadSha.output()).contains("SHA-256 verification failed");

        CommandResult uninstallDriveRoot = runPowershell("& '%s' -PrunsrvPath '%s' -PurgeData -DataRoot 'C:\\'"
            .formatted(psLiteral(uninstallScript.toString()), psLiteral(dummyPrunsrv)));
        assertThat(uninstallDriveRoot.exitCode()).isNotZero();
        assertThat(uninstallDriveRoot.output()).contains("drive root");

        CommandResult uninstallHashDelim = runPowershell("& '%s' -PrunsrvPath '%s' -DataRoot '%s'"
            .formatted(psLiteral(uninstallScript.toString()), psLiteral(dummyPrunsrv), psLiteral(tempDir.resolve("bad#dir").toString())));
        assertThat(uninstallHashDelim.exitCode()).isNotZero();
        assertThat(uninstallHashDelim.output()).contains("must not contain '#'");

        Path purgeRoot = Files.createDirectory(tempDir.resolve("purge-root"));
        Path realPurgeTarget = Files.createDirectory(tempDir.resolve("keep-me-intact"));
        Path sentinelFile = Files.writeString(realPurgeTarget.resolve("keep.txt"), "safe", StandardCharsets.UTF_8);
        TestAclAndLinkFixtures.createNtfsJunction(purgeRoot.resolve("nested-junc"), realPurgeTarget);

        CommandResult uninstallNestedJunction = runPowershell("& '%s' -PrunsrvPath '%s' -PurgeData -DataRoot '%s'"
            .formatted(psLiteral(uninstallScript.toString()), psLiteral(dummyPrunsrv), psLiteral(purgeRoot.toString())));
        assertThat(uninstallNestedJunction.exitCode()).isNotZero();
        assertThat(uninstallNestedJunction.output()).contains("Refusing reparse point");
        assertThat(Files.exists(sentinelFile)).isTrue();
    }

    private static String psLiteral(String value) {
        return value.replace("'", "''");
    }

    private static CommandResult runPowershell(String script) throws Exception {
        Process process = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
            .redirectErrorStream(true)
            .start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                outRef.set(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // Pipe closed during forced termination.
            }
        });
        try {
            process.getOutputStream().close();
            boolean finished = process.waitFor(20, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            drainer.join(2_000L);
            String output = outRef.get();
            assertThat(finished).as("PowerShell command timed out; output: %s", output).isTrue();
            return new CommandResult(process.exitValue(), output);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            drainer.interrupt();
            closeQuietly(process.getOutputStream());
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Best-effort test helper stream cleanup.
        }
    }

    private record CommandResult(int exitCode, String output) {
    }

    private static Path findRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("packaging/debian/control"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate repository root containing packaging/debian/control from "
            + Path.of("").toAbsolutePath().normalize());
    }

    private static String readRepoFile(String relativePath) throws IOException {
        return Files.readString(findRepoRoot().resolve(relativePath), StandardCharsets.UTF_8);
    }

    private static boolean hasUtf8Bom(byte[] bytes) {
        return bytes.length >= 3
            && (bytes[0] & 0xFF) == 0xEF
            && (bytes[1] & 0xFF) == 0xBB
            && (bytes[2] & 0xFF) == 0xBF;
    }

    private static String decodeStrictUtf8(byte[] bytes, String relativePath) {
        try {
            return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException e) {
            throw new AssertionError("Invalid UTF-8 in " + relativePath, e);
        }
    }
}
