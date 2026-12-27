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
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Verifies OS packaging deliverables (Debian, RPM, Linux installer, systemd, and Windows procrun installers)
 * for format integrity, non-root execution, strict permissions, and locale-independent Windows ACL SIDs.
 */
@VeridgerKind("CLI")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0105")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0106")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0107")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0108")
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0109")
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
        assertThat(installPs1).contains("DiscretionaryAcl");
        assertThat(installPs1).contains("FILE_FLAG_OPEN_REPARSE_POINT");
        assertThat(installPs1).contains("GetFinalPathNameByHandleW");
        assertThat(installPs1).contains("GetFileInformationByHandle");
        assertThat(installPs1).contains("SetSecurityInfo");
        assertThat(installPs1).contains("nNumberOfLinks");
        assertThat(installPs1).contains("CreateEnvFileIfAbsent");
        assertThat(installPs1).contains("-Dopermand.secret-env-file=");
        assertThat(installPs1).contains("-Dopermand.env.file=");
        assertThat(installPs1).contains("'--StopParams=0'");
        assertThat(installPs1).contains("ExpectedJarSha256");
        assertThat(installPs1).contains("ProgramData");
        assertThat(installPs1).contains("GetFullPath");
        assertThat(installPs1).contains("IsUnc");
        assertThat(installPs1).contains("ReparsePoint");
        assertThat(installPs1).contains("S-1-5-18");
        assertThat(installPs1).contains("S-1-5-32-544");
        assertThat(installPs1).contains("S-1-5-19");

        assertThat(installPs1)
            .doesNotContain("takeown.exe")
            .doesNotContain("icacls.exe")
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
        assertThat(uninstallPs1).contains("FILE_FLAG_OPEN_REPARSE_POINT");
        assertThat(uninstallPs1).contains("GetFinalPathNameByHandleW");
        assertThat(uninstallPs1).contains("GetFileInformationByHandle");
        assertThat(uninstallPs1).contains("SetFileInformationByHandle");
        assertThat(uninstallPs1).contains("FileDispositionInfo");
        assertThat(uninstallPs1).contains("Remove-SafeDirectoryTree");
        assertThat(uninstallPs1).doesNotContain("Remove-Item -LiteralPath $resolvedDataRoot -Recurse -Force");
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

    @VeridgerCase("SSH_PORTAL-TC-CLI-0110")
    @Test
    @Tag("windows-only")
    @DisplayName("Windows service scripts pass PowerShell AST parsing and reject reserved device names, UNC paths, and dangling junctions")
    void windowsScriptsPassAstParseAndRejectUnsafePaths(@TempDir Path tempDir) throws Exception {
        Path repoRoot = findRepoRoot();
        Path installScript = repoRoot.resolve("packaging/windows/install-service.ps1").toAbsolutePath();
        Path uninstallScript = repoRoot.resolve("packaging/windows/uninstall-service.ps1").toAbsolutePath();

        Path junctionTarget = Files.createDirectory(tempDir.resolve("target"));
        Path danglingJunction = TestAclAndLinkFixtures.createNtfsJunction(
            tempDir.resolve("dangling-junction"),
            junctionTarget
        );
        Files.delete(junctionTarget);

        String dummyJar = Files.writeString(tempDir.resolve("app.jar"), "stub", StandardCharsets.UTF_8).toString();
        String dummyPrunsrv = Files.writeString(tempDir.resolve("prunsrv.exe"), "stub", StandardCharsets.UTF_8).toString();
        String junctionChild = danglingJunction.resolve("prunsrv.exe").toString();

        Path purgeRoot = Files.createDirectory(tempDir.resolve("purge-root"));
        Path realPurgeTarget = Files.createDirectory(tempDir.resolve("keep-me-intact"));
        Path sentinelFile = Files.writeString(realPurgeTarget.resolve("keep.txt"), "safe", StandardCharsets.UTF_8);
        TestAclAndLinkFixtures.createNtfsJunction(purgeRoot.resolve("nested-junc"), realPurgeTarget);

        Path safePurgeRoot = Files.createDirectory(tempDir.resolve("safe-purge-root"));
        Path safePurgeSub = Files.createDirectory(safePurgeRoot.resolve("nested"));
        Path safeReadOnly = Files.writeString(safePurgeSub.resolve("readonly.txt"), "ro", StandardCharsets.UTF_8);
        java.nio.file.attribute.DosFileAttributeView dosView = Files.getFileAttributeView(
            safeReadOnly,
            java.nio.file.attribute.DosFileAttributeView.class
        );
        if (dosView != null) {
            dosView.setReadOnly(true);
        }

        Path hlTarget = Files.writeString(tempDir.resolve("hl-target.env"), "x", StandardCharsets.UTF_8);
        Path hlAlias = tempDir.resolve("hl-alias.env");
        Files.createLink(hlAlias, hlTarget);

        Path liveJunctionTarget = Files.createDirectory(tempDir.resolve("live-junc-target"));
        Path liveJunction = TestAclAndLinkFixtures.createNtfsJunction(
            tempDir.resolve("live-junc"),
            liveJunctionTarget
        );

        String batchScript = """
            $ErrorActionPreference = 'Stop'
            $results = New-Object System.Collections.Generic.List[string]
            function Invoke-NegCase([string]$Name, [scriptblock]$Action) {
                $global:LASTEXITCODE = 0
                try {
                    & $Action | Out-Null
                    $code = if ($LASTEXITCODE -ne 0) { $LASTEXITCODE } else { 0 }
                    $msg = ''
                } catch {
                    $code = 1
                    $msg = $_.Exception.Message
                }
                $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($msg))
                $results.Add("$Name|$code|$b64")
            }
            $install = '%s'
            $uninstall = '%s'
            $dummyJar = '%s'
            $dummyPrunsrv = '%s'
            $junctionChild = '%s'
            $ensureDirJunc = '%s'
            $badHashDir = '%s'
            $instSha = '%s'
            $dataSha = '%s'
            $data1 = '%s'
            $data2 = '%s'
            $purgeRoot = '%s'
            $safePurgeRoot = '%s'
            $hlTarget = '%s'
            $liveJunction = '%s'
            foreach ($p in @($install, $uninstall)) {
                $tokens = $null
                $errors = $null
                [void][System.Management.Automation.Language.Parser]::ParseFile($p, [ref]$tokens, [ref]$errors)
                if ($errors.Count -gt 0) {
                    throw "Parse errors in $($p): $($errors | ForEach-Object { $_.Message } | Out-String)"
                }
            }
            $results.Add('ast|0|')
            Invoke-NegCase 'installReserved' { & $install -PrunsrvPath 'C:\\temp\\CON\\prunsrv.exe' -JarPath $dummyJar -DataRoot $data1 }
            Invoke-NegCase 'installReservedSpace' { & $install -PrunsrvPath 'C:\\temp\\CON \\prunsrv.exe' -JarPath $dummyJar -DataRoot $data1 }
            Invoke-NegCase 'installAds' { & $install -PrunsrvPath $dummyPrunsrv -JarPath 'C:\\temp\\app.jar:stream' -DataRoot $data1 }
            Invoke-NegCase 'uninstallReserved' { & $uninstall -PrunsrvPath 'C:\\temp\\LPT1\\prunsrv.exe' }
            Invoke-NegCase 'uninstallReservedSpace' { & $uninstall -PrunsrvPath 'C:\\temp\\LPT1 \\prunsrv.exe' }
            Invoke-NegCase 'uninstallAds' { & $uninstall -PrunsrvPath 'C:\\temp\\prunsrv.exe:ads' }
            Invoke-NegCase 'installJunction' { & $install -PrunsrvPath $junctionChild -JarPath $dummyJar -DataRoot $data2 }
            Invoke-NegCase 'uninstallJunction' { & $uninstall -PrunsrvPath $junctionChild }
            Invoke-NegCase 'installEnsureDirJunction' { & $install -PrunsrvPath $dummyPrunsrv -JarPath $dummyJar -DataRoot $ensureDirJunc }
            Invoke-NegCase 'installHashDelim' { & $install -PrunsrvPath $dummyPrunsrv -JarPath $dummyJar -DataRoot $badHashDir }
            Invoke-NegCase 'installBadSha' { & $install -PrunsrvPath $dummyPrunsrv -JarPath $dummyJar -InstallDir $instSha -DataRoot $dataSha -ExpectedJarSha256 '%s' }
            Invoke-NegCase 'uninstallDriveRoot' { & $uninstall -PrunsrvPath $dummyPrunsrv -PurgeData -DataRoot 'C:\\' }
            Invoke-NegCase 'uninstallHashDelim' { & $uninstall -PrunsrvPath $dummyPrunsrv -DataRoot $badHashDir }
            Invoke-NegCase 'uninstallNestedJunction' { & $uninstall -PrunsrvPath $dummyPrunsrv -PurgeData -DataRoot $purgeRoot }
            & $uninstall -ServiceName 'OpermandNonExistentTestSvc' -PrunsrvPath $dummyPrunsrv -PurgeData -DataRoot $safePurgeRoot | Out-Null
            $results.Add('safePurge|0|')
            $installSrc = [System.IO.File]::ReadAllText($install, [System.Text.Encoding]::UTF8)
            $startMarker = "Add-Type -Language CSharp -TypeDefinition @'`n"
            $csStart = $installSrc.IndexOf($startMarker)
            if ($csStart -lt 0) {
                $startMarker = "Add-Type -Language CSharp -TypeDefinition @'`r`n"
                $csStart = $installSrc.IndexOf($startMarker)
            }
            $csEnd = $installSrc.IndexOf("`n'@", $csStart + $startMarker.Length)
            if ($csStart -lt 0 -or $csEnd -lt 0) {
                throw 'Could not extract Opermand.ServiceFs source from install-service.ps1'
            }
            $csCode = $installSrc.Substring($csStart + $startMarker.Length, $csEnd - ($csStart + $startMarker.Length))
            if (-not ('Opermand.ServiceFs' -as [type])) {
                Add-Type -Language CSharp -TypeDefinition $csCode
            }
            Invoke-NegCase 'pinnedHardlink' { [Opermand.ServiceFs]::AssertPinnedEntry($hlTarget, $false) }
            Invoke-NegCase 'pinnedJunction' { [Opermand.ServiceFs]::AssertPinnedEntry($liveJunction, $true) }
            $atomicDir = Join-Path (Split-Path -Parent $hlTarget) 'atomic-env-test'
            New-Item -ItemType Directory -Path $atomicDir -Force | Out-Null
            $atomicEnv = Join-Path $atomicDir 'opermand.env'
            $meSid = [System.Security.Principal.WindowsIdentity]::GetCurrent().User
            $fsSec = [System.Security.AccessControl.FileSecurity]::new()
            $fsSec.SetAccessRuleProtection($true, $false)
            $fsSec.AddAccessRule([System.Security.AccessControl.FileSystemAccessRule]::new(
                $meSid,
                [System.Security.AccessControl.FileSystemRights]::FullControl,
                [System.Security.AccessControl.AccessControlType]::Allow
            ))
            $rawSd = [System.Security.AccessControl.RawSecurityDescriptor]::new($fsSec.GetSecurityDescriptorBinaryForm(), 0)
            $daclBytes = [byte[]]::new($rawSd.DiscretionaryAcl.BinaryLength)
            $rawSd.DiscretionaryAcl.GetBinaryForm($daclBytes, 0)
            $payload1 = [Text.Encoding]::UTF8.GetBytes("BRIDGE_MCP_PORT=39124`r`n")
            $payload2 = [Text.Encoding]::UTF8.GetBytes("OVERWRITE=bad`r`n")
            $created1 = [Opermand.ServiceFs]::CreateEnvFileIfAbsent($atomicEnv, $payload1, $daclBytes, $null)
            $created2 = [Opermand.ServiceFs]::CreateEnvFileIfAbsent($atomicEnv, $payload2, $daclBytes, $null)
            if (-not $created1 -or $created2) {
                throw "Unexpected CreateEnvFileIfAbsent flags: created1=$created1 created2=$created2"
            }
            $readBack = [System.IO.File]::ReadAllText($atomicEnv, [Text.Encoding]::UTF8)
            if ($readBack -ne "BRIDGE_MCP_PORT=39124`r`n") {
                throw "Unexpected atomic env content: $readBack"
            }
            $aclAfterCreate = [System.IO.File]::GetAccessControl($atomicEnv)
            if (-not $aclAfterCreate.AreAccessRulesProtected) {
                throw 'CreateEnvFileIfAbsent did not apply protected DACL atomically on open handle'
            }
            [Opermand.ServiceFs]::ApplyPinnedSecurity($atomicEnv, $false, $daclBytes, $null)
            $aclAfterReapply = [System.IO.File]::GetAccessControl($atomicEnv)
            if (-not $aclAfterReapply.AreAccessRulesProtected) {
                throw 'ApplyPinnedSecurity did not preserve protected DACL'
            }
            & $uninstall -ServiceName 'OpermandNonExistentTestSvc' -PrunsrvPath $dummyPrunsrv -PurgeData -DataRoot $atomicDir | Out-Null
            if (Test-Path -LiteralPath $atomicDir) {
                throw 'uninstall-service.ps1 -PurgeData did not purge protected owner-only env directory'
            }
            $results.Add('atomicEnvLifecycle|0|')
            $results | ForEach-Object { Write-Output $_ }
            """.formatted(
            psLiteral(installScript.toString()),
            psLiteral(uninstallScript.toString()),
            psLiteral(dummyJar),
            psLiteral(dummyPrunsrv),
            psLiteral(junctionChild),
            psLiteral(danglingJunction.resolve("sub").toString()),
            psLiteral(tempDir.resolve("bad#dir").toString()),
            psLiteral(tempDir.resolve("inst-sha").toString()),
            psLiteral(tempDir.resolve("data-sha").toString()),
            psLiteral(tempDir.resolve("data").toString()),
            psLiteral(tempDir.resolve("data2").toString()),
            psLiteral(purgeRoot.toString()),
            psLiteral(safePurgeRoot.toString()),
            psLiteral(hlTarget.toString()),
            psLiteral(liveJunction.toString()),
            "0".repeat(64)
        );
        Path batchFile = Files.writeString(tempDir.resolve("verify-packaging.ps1"), batchScript, StandardCharsets.UTF_8);
        CommandResult batchResult = runPowershellFile(batchFile);
        assertThat(batchResult.exitCode()).as("Batched PowerShell check output: %s", batchResult.output()).isZero();
        java.util.Map<String, CommandResult> cases = new java.util.LinkedHashMap<>();
        for (String line : batchResult.output().lines().map(String::trim).filter(l -> !l.isEmpty()).toList()) {
            String[] parts = line.split("\\|", 3);
            if (parts.length == 3) {
                String decoded = parts[2].isEmpty()
                    ? ""
                    : new String(java.util.Base64.getDecoder().decode(parts[2]), StandardCharsets.UTF_8);
                cases.put(parts[0], new CommandResult(Integer.parseInt(parts[1]), decoded));
            }
        }
        assertThat(cases.get("ast").exitCode()).isZero();
        assertNegCase(cases, "installReserved", "reserved Windows device name");
        assertNegCase(cases, "installReservedSpace", "reserved Windows device name");
        assertNegCase(cases, "installAds", "NTFS alternate data stream");
        assertNegCase(cases, "uninstallReserved", "reserved Windows device name");
        assertNegCase(cases, "uninstallReservedSpace", "reserved Windows device name");
        assertNegCase(cases, "uninstallAds", "NTFS alternate data stream");
        assertNegCase(cases, "installJunction", "Refusing reparse point");
        assertNegCase(cases, "uninstallJunction", "Refusing reparse point");
        assertNegCase(cases, "installEnsureDirJunction", "Refusing reparse point");
        assertNegCase(cases, "installHashDelim", "must not contain '#'");
        assertNegCase(cases, "installBadSha", "SHA-256 verification failed");
        assertNegCase(cases, "uninstallDriveRoot", "drive root");
        assertNegCase(cases, "uninstallHashDelim", "must not contain '#'");
        assertNegCase(cases, "uninstallNestedJunction", "Refusing reparse point");
        assertThat(cases.get("safePurge").exitCode()).isZero();
        assertThat(Files.exists(safePurgeRoot)).isFalse();
        assertNegCase(cases, "pinnedHardlink", "Refusing hardlinked file");
        assertNegCase(cases, "pinnedJunction", "Refusing reparse point");
        assertThat(cases.get("atomicEnvLifecycle")).isNotNull();
        assertThat(cases.get("atomicEnvLifecycle").exitCode()).isZero();
        assertThat(Files.exists(sentinelFile)).isTrue();
    }

    private static void assertNegCase(java.util.Map<String, CommandResult> cases, String name, String expectedFragment) {
        CommandResult result = cases.get(name);
        assertThat(result).as("missing PowerShell case %s", name).isNotNull();
        assertThat(result.exitCode()).as("case %s expected non-zero exit, out=%s", name, result.output()).isNotZero();
        assertThat(result.output()).as("case %s output", name).contains(expectedFragment);
    }

    private static String psLiteral(String value) {
        return value.replace("'", "''");
    }

    private static CommandResult runPowershellFile(Path scriptFile) throws Exception {
        return runPowershellArgs("-NoProfile", "-NonInteractive", "-File", scriptFile.toAbsolutePath().toString());
    }

    private static CommandResult runPowershellArgs(String... psArgs) throws Exception {
        String psExe = io.github.jaeseongs95.opermand.testing.TestFsLinks
            .resolveWindowsSystemExecutable("System32", "WindowsPowerShell", "v1.0", "powershell.exe")
            .toString();
        List<String> cmd = new java.util.ArrayList<>(psArgs.length + 1);
        cmd.add(psExe);
        cmd.addAll(List.of(psArgs));
        Process process = new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start();
        AtomicReference<String> outRef = new AtomicReference<>("");
        Thread drainer = Thread.ofVirtual().start(() -> {
            try (InputStream in = process.getInputStream()) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                boolean truncated = false;
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    int rem = (64 * 1024) - buf.size();
                    if (rem > 0) {
                        int copy = Math.min(rem, n);
                        buf.write(chunk, 0, copy);
                        if (copy < n) {
                            truncated = true;
                        }
                    } else {
                        truncated = true;
                    }
                }
                String text = buf.toString(StandardCharsets.UTF_8);
                outRef.set(truncated ? text + "\n<truncated>" : text);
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
        Path start = Path.of("").toAbsolutePath().normalize();
        Path current = start;
        while (current != null) {
            if (Files.isRegularFile(current.resolve("packaging/debian/control"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate repository root containing packaging/debian/control from " + start);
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
