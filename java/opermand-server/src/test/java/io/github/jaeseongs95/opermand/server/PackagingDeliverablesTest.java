package io.github.jaeseongs95.opermand.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies OS packaging deliverables (Debian, RPM, systemd, and Windows procrun installers)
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
        "packaging/rpm/opermand.spec",
        "packaging/rpm/build-rpm.sh",
        "packaging/windows/install-service.ps1",
        "packaging/windows/uninstall-service.ps1"
    );

    @Test
    @DisplayName("all 10 OS packaging deliverables exist, are non-empty valid UTF-8 without BOM, and use LF line endings")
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
        assertThat(unit).contains("ReadWritePaths=/var/lib/opermand");
        assertThat(unit).contains("UMask=0077");
    }

    @Test
    @DisplayName("Debian packaging metadata, lifecycle scripts, and builder enforce non-root permissions and purge semantics")
    void debianPackagingEnforcesPermissionsAndLifecycle() throws IOException {
        String control = readRepoFile("packaging/debian/control");
        assertThat(control).contains("Package: opermand");
        assertThat(control).contains("Architecture: all");
        assertThat(control).contains("openjdk-25-jre-headless");
        assertThat(control).contains("java21-runtime-headless");
        assertThat(control).contains("unprivileged systemd service");

        String postinst = readRepoFile("packaging/debian/postinst");
        assertThat(postinst).startsWith("#!/bin/sh\n");
        assertThat(postinst).contains("adduser --system");
        assertThat(postinst).contains("opermand");
        assertThat(postinst).contains("install -d -m 0700 -o opermand -g opermand /var/lib/opermand /etc/opermand");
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
        assertThat(buildDeb).contains("0755");
        assertThat(buildDeb).contains("0644");
    }

    @Test
    @DisplayName("RPM spec and builder enforce systemd scriptlets, non-root account, and 0700/0600 permissions")
    void rpmSpecAndBuilderEnforcePermissionsAndScriptlets() throws IOException {
        String spec = readRepoFile("packaging/rpm/opermand.spec");
        assertThat(spec).contains("Name:           opermand");
        assertThat(spec).contains("BuildArch:      noarch");
        assertThat(spec).contains("License:        AGPL-3.0-or-later");
        assertThat(spec).contains("useradd -r -g opermand -d /var/lib/opermand");
        assertThat(spec).contains("install -d -m 0700");
        assertThat(spec).contains("chmod 0600 %{buildroot}/etc/opermand/opermand.env");
        assertThat(spec).contains("%attr(0700,opermand,opermand) /var/lib/opermand");
        assertThat(spec).contains("%attr(0700,opermand,opermand) /etc/opermand");
        assertThat(spec).contains("%config(noreplace) %attr(0600,opermand,opermand) /etc/opermand/opermand.env");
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
        assertThat(installPs1).contains("--JvmOptions=\"--enable-native-access=ALL-UNNAMED\"");
        assertThat(installPs1).contains("//IS//");
        assertThat(installPs1).contains("ProgramData");
        assertThat(installPs1).contains("GetFullPath");
        assertThat(installPs1).contains("IsUnc");
        assertThat(installPs1).contains("ReparsePoint");
        assertThat(installPs1).contains("icacls.exe");
        assertThat(installPs1).contains("/inheritance:r");
        assertThat(installPs1).contains("*S-1-5-18:(OI)(CI)F");
        assertThat(installPs1).contains("*S-1-5-32-544:(OI)(CI)F");
        assertThat(installPs1).contains("*S-1-1-0");
        assertThat(installPs1).contains("*S-1-5-11");
        assertThat(installPs1).contains("*S-1-5-32-545");

        assertThat(installPs1)
            .doesNotContain("SYSTEM:")
            .doesNotContain("Administrators:")
            .doesNotContain("Users:")
            .doesNotContain("Everyone:");

        String uninstallPs1 = readRepoFile("packaging/windows/uninstall-service.ps1");
        assertThat(uninstallPs1).contains("//SS//");
        assertThat(uninstallPs1).contains("//DS//");
        assertThat(uninstallPs1).contains("GetFullPath");
        assertThat(uninstallPs1).contains("IsUnc");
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
