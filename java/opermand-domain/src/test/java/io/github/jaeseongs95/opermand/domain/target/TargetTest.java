package io.github.jaeseongs95.opermand.domain.target;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class TargetTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3824")
    @Test
    @DisplayName("S2-VA-06 a Target takes all twelve settings of 2.x: id, name, two profiles, credential revision, switch, platform, Windows runtime, two capacities, desktop")
    void allSettings() {
        WindowsRuntime runtime = new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\")), Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe")));
        Target windows = TargetFixtures.windows("win", runtime, new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://vault/rdp-win"), new DesktopGeometry(1920, 1080)));
        assertThat(windows.os()).isEqualTo(TargetOs.WINDOWS);
        assertThat(windows.capabilities().commandShell()).isEqualTo(CommandShell.WINDOWS_POWERSHELL_5_1);
        assertThat(windows.capabilities().pythonSource()).isTrue();
        Target linux = TargetFixtures.withCapacities(TargetFixtures.linux("alpha"), 7, 3);
        assertThat(linux.queueCapacity()).isEqualTo(new CapacityOverride.Explicit(new Capacity(7)));
        assertThat(linux.queueCapacity().orElse(new Capacity(1))).isEqualTo(new Capacity(7));
        assertThat(linux.maxConcurrency().orElse(new Capacity(1))).isEqualTo(new Capacity(3));
        assertThat(linux.capabilities().commandShell()).isEqualTo(CommandShell.POSIX);
        assertThat(TargetFixtures.linux("beta").queueCapacity().orElse(new Capacity(9))).as("an unset capacity inherits the default").isEqualTo(new Capacity(9));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3825")
    @Test
    @DisplayName("S2-VA-06 the read and the write profile must differ, and the aliases are short lowercase names")
    void profileRules() {
        Target base = TargetFixtures.linux("alpha");
        assertThatThrownBy(() -> new Target(base.id(), base.displayName(), base.readProfile(), base.readProfile(), base.credentialRevision(), base.enabled(), base.os(),
            base.windows(), base.queueCapacity(), base.maxConcurrency(), base.desktop())).isInstanceOf(IllegalArgumentException.class);
        for (String bad : new String[] {"Read", "1read", "_read", "read.profile", "a".repeat(33)}) {
            assertThatThrownBy(() -> new Target(base.id(), base.displayName(), new ProfileAlias(bad), base.writeProfile(), base.credentialRevision(), base.enabled(), base.os(),
                base.windows(), base.queueCapacity(), base.maxConcurrency(), base.desktop())).as("read profile %s", bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new Target(base.id(), base.displayName(), base.readProfile(), base.writeProfile(), new ProfileAlias("Rev1"), base.enabled(), base.os(),
            base.windows(), base.queueCapacity(), base.maxConcurrency(), base.desktop())).isInstanceOf(IllegalArgumentException.class);
        assertThat(new ProfileAlias("Mixed_Case.profile+1-x").value()).as("the broader profile name of a policy rule").isEqualTo("Mixed_Case.profile+1-x");
        assertThatThrownBy(() -> new ProfileAlias("-x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProfileAlias("a".repeat(81))).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3826")
    @Test
    @DisplayName("S2-VA-06 Windows runtime settings are only for a Windows target; a Python executable has a python name")
    void windowsSettingsOnLinux() {
        Target base = TargetFixtures.linux("alpha");
        WindowsRuntime runtime = new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\work")), Setting.unset());
        assertThatThrownBy(() -> new Target(base.id(), base.displayName(), base.readProfile(), base.writeProfile(), base.credentialRevision(), base.enabled(), base.os(), runtime,
            base.queueCapacity(), base.maxConcurrency(), base.desktop())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Windows");
        assertThat(new WindowsPythonExecutable("C:\\python3.exe").value()).isEqualTo("C:\\python3.exe");
        assertThat(new WindowsPythonExecutable("C:/Tools/Python3.12.2.EXE").value()).isEqualTo("C:/Tools/Python3.12.2.EXE");
        for (String bad : new String[] {"C:\\", "C:\\tools\\perl.exe", "C:\\python.bat", "python.exe", "C:\\a\\..\\python.exe"}) {
            assertThatThrownBy(() -> new WindowsPythonExecutable(bad)).as("executable %s", bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(new WindowsDirectory("C:/").value()).isEqualTo("C:/");
        assertThatThrownBy(() -> new WindowsDirectory("C:\\" + "a".repeat(600))).isInstanceOf(IllegalArgumentException.class);
        Target withoutPython = TargetFixtures.windows("win", WindowsRuntime.none(), new DesktopSettings.NoDesktop());
        assertThat(withoutPython.capabilities().pythonSource()).as("a Windows target needs a configured Python for source requests").isFalse();
        assertThat(withoutPython.sourceRuntime()).isEqualTo(Setting.unset());
        Target withWinPython = TargetFixtures.windows("win2",
            new WindowsRuntime(Setting.unset(), Setting.given(new WindowsPythonExecutable("C:\\Python312\\python.exe"))),
            new DesktopSettings.NoDesktop());
        assertThat(withWinPython.sourceRuntime()).isEqualTo(Setting.given(new SourceRuntime.WindowsPython(new WindowsPythonExecutable("C:\\Python312\\python.exe"))));
        assertThat(base.sourceRuntime()).isEqualTo(Setting.given(new SourceRuntime.Posix(PosixPythonExecutable.DEFAULT)));
        PosixPythonExecutable customPosix = new PosixPythonExecutable("/opt/venv/bin/python3.12");
        Target linuxWithPosixPython = new Target(base.id(), base.displayName(), base.readProfile(), base.writeProfile(), base.credentialRevision(), base.enabled(), base.os(),
            base.windows(), Setting.given(customPosix), base.queueCapacity(), base.maxConcurrency(), base.desktop());
        assertThat(linuxWithPosixPython.sourceRuntime()).isEqualTo(Setting.given(new SourceRuntime.Posix(customPosix)));
        assertThatThrownBy(() -> new Target(withWinPython.id(), withWinPython.displayName(), withWinPython.readProfile(), withWinPython.writeProfile(),
            withWinPython.credentialRevision(), withWinPython.enabled(), withWinPython.os(), withWinPython.windows(), Setting.given(customPosix),
            withWinPython.queueCapacity(), withWinPython.maxConcurrency(), withWinPython.desktop()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("POSIX");
        assertThat(new PosixPythonExecutable("/usr/bin/python").value()).isEqualTo("/usr/bin/python");
        assertThat(new PosixPythonExecutable("/opt/py/bin/python3.12.1").value()).isEqualTo("/opt/py/bin/python3.12.1");
        String tooLongPosix = "/" + "a/".repeat(260) + "python3";
        for (String badPosix : new String[] {"", "python3", "/usr/bin/perl", "/usr/bin/python3/", "/usr//bin/python3", "/usr/./bin/python3",
            "/usr/bin/../bin/python3", "/opt/py/python 3", "/usr/bin/python3\n", tooLongPosix}) {
            assertThatThrownBy(() -> new PosixPythonExecutable(badPosix)).as("posix executable %s", badPosix).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3827")
    @Test
    @DisplayName("S2-VA-06 the desktop backend must fit the platform: Xvnc on Linux, RDP on Windows, a port from 1 to 65535, a geometry within limits")
    void desktopRules() {
        DesktopGeometry standard = DesktopGeometry.standard();
        assertThat(standard).isEqualTo(new DesktopGeometry(1280, 720));
        assertThat(TargetFixtures.linux("a").desktop()).isEqualTo(new DesktopSettings.NoDesktop());
        Target base = TargetFixtures.linux("alpha");
        assertThat(new Target(base.id(), base.displayName(), base.readProfile(), base.writeProfile(), base.credentialRevision(), base.enabled(), base.os(), base.windows(),
            base.queueCapacity(), base.maxConcurrency(), new DesktopSettings.ManagedXvnc(Toggle.ON, standard)).desktop()).isInstanceOf(DesktopSettings.ManagedXvnc.class);
        assertThatThrownBy(() -> new Target(base.id(), base.displayName(), base.readProfile(), base.writeProfile(), base.credentialRevision(), base.enabled(), base.os(),
            base.windows(), base.queueCapacity(), base.maxConcurrency(), new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://vault/a"), standard)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TargetFixtures.windows("win", WindowsRuntime.none(), new DesktopSettings.ManagedXvnc(Toggle.ON, standard))).isInstanceOf(IllegalArgumentException.class);
        assertThat(TargetFixtures.windows("win", WindowsRuntime.none(), new DesktopSettings.AttachedRfb(Toggle.OFF, 5900, standard)).desktop()).isNotNull();
        assertThatThrownBy(() -> new DesktopSettings.AttachedRfb(Toggle.ON, 0, standard)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DesktopSettings.AttachedRfb(Toggle.ON, 65536, standard)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new DesktopGeometry(320, 320).width()).isEqualTo(320);
        assertThat(new DesktopGeometry(4096, 1024).height()).isEqualTo(1024);
        for (int[] bad : new int[][] {{319, 720}, {1280, 4097}, {4096, 4096}, {2049, 2049}}) {
            assertThatThrownBy(() -> new DesktopGeometry(bad[0], bad[1])).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3828")
    @Test
    @DisplayName("S2-VA-06 a secret reference is secret://provider/name and never a secret")
    void secretReferences() {
        SecretReference reference = SecretReference.parse("secret://vault/rdp-win.1");
        assertThat(reference.provider()).isEqualTo("vault");
        assertThat(reference.name()).isEqualTo("rdp-win.1");
        assertThat(reference.text()).isEqualTo("secret://vault/rdp-win.1");
        for (String bad : new String[] {"secret://Vault/a", "secret://vault/", "secret://vault/_a", "secret:/vault/a", "vault/a", "secret://vault/a b", "secret://vault/a\n"}) {
            assertThatThrownBy(() -> SecretReference.parse(bad)).as("reference %s", bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3829")
    @Test
    @DisplayName("S2-VA-06 a display name is at most 80 characters as written, trimmed, without control, format or separator characters")
    void displayNames() {
        assertThat(TargetDisplayName.of("  Production  ").value()).isEqualTo("Production");
        assertThat(TargetDisplayName.of("x".repeat(80)).value()).hasSize(80);
        for (String bad : new String[] {
            "", "   ", "x".repeat(81), "a\nb", "a\u200bb", "a\u2028b", "a" + (char) 0x7f,
            "\nProduction", "Production\r", "\tProduction", "\uFEFFProduction", "\u2028Production", "Production\u2029", "\n\r\t"
        }) {
            assertThatThrownBy(() -> TargetDisplayName.of(bad)).as("name '%s'", bad).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new TargetDisplayName(" padded")).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3830")
    @Test
    @DisplayName("S2-VA-06 the targets are at least one and each id is there once; a default target is an enabled one")
    void targetsList() {
        Target alpha = TargetFixtures.linux("alpha");
        Target beta = TargetFixtures.disabled(TargetFixtures.linux("beta"));
        Targets targets = new Targets(List.of(alpha, beta));
        assertThatThrownBy(() -> new Targets(List.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Targets(List.of(alpha, alpha))).isInstanceOf(IllegalArgumentException.class);
        assertThat(targets.requireEnabledDefault(new TargetId("alpha"))).isEqualTo(new TargetId("alpha"));
        assertThatThrownBy(() -> targets.requireEnabledDefault(new TargetId("beta"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> targets.requireEnabledDefault(new TargetId("gamma"))).isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3831")
    @Test
    @DisplayName("S2-VA-06 a resolved target needs a read only reader, a writer, the same connection, a pinned host key, and on Windows no workdir and no terminal")
    void resolvedTargets() {
        Sha256Digester digester = new Sha256Digester();
        Target alpha = TargetFixtures.linux("alpha");
        ResolvedTarget resolved = ResolvedTarget.of(alpha, TargetFixtures.reader(), TargetFixtures.writer(), digester);
        assertThat(resolved.revision().hex()).hasSize(64);
        assertThatThrownBy(() -> ResolvedTarget.of(alpha, TargetFixtures.writer(), TargetFixtures.reader(), digester)).isInstanceOf(IllegalArgumentException.class);
        ConnectionProfile otherHost = new ConnectionProfile("other.example.test", 22, "deploy", Setting.given("ssh-ed25519 AAAAC3Nza"), Setting.unset(), AuthMethod.KEY,
            Setting.given("key-ref-1"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        assertThatThrownBy(() -> ResolvedTarget.of(alpha, otherHost, TargetFixtures.writer(), digester)).isInstanceOf(IllegalArgumentException.class);
        ConnectionProfile unpinned = new ConnectionProfile("host.example.test", 22, "deploy", Setting.unset(), Setting.unset(), AuthMethod.KEY, Setting.given("key-ref-1"),
            Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        ConnectionProfile unpinnedReader = new ConnectionProfile("host.example.test", 22, "deploy", Setting.unset(), Setting.unset(), AuthMethod.KEY, Setting.given("key-ref-1"),
            Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        assertThatThrownBy(() -> ResolvedTarget.of(alpha, unpinnedReader, unpinned, digester)).hasMessageContaining("pinned");
        Target windows = TargetFixtures.windows("win", WindowsRuntime.none(), new DesktopSettings.NoDesktop());
        assertThatThrownBy(() -> ResolvedTarget.of(windows, TargetFixtures.profile(AccessMode.READ_ONLY, TtyMode.TTY), TargetFixtures.writer(), digester))
            .isInstanceOf(IllegalArgumentException.class);
        ResolvedTargets registry = new ResolvedTargets(List.of(resolved, ResolvedTarget.of(TargetFixtures.disabled(TargetFixtures.linux("off")), TargetFixtures.reader(),
            TargetFixtures.writer(), digester)));
        assertThat(registry.lookup(new TargetId("alpha"))).isEqualTo(new TargetLookup.Found(resolved));
        assertThat(registry.lookup(new TargetId("off"))).isEqualTo(new TargetLookup.Disabled(new TargetId("off")));
        assertThat(registry.lookup(new TargetId("none"))).isEqualTo(new TargetLookup.NotRegistered(new TargetId("none")));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3832")
    @Test
    @DisplayName("TargetConnection stays equal across non-connection target edits and changes when any of the seven connection fields changes")
    void targetConnectionTracksOnlyTheSevenConnectionFields() {
        Sha256Digester digester = new Sha256Digester();
        Target base = TargetFixtures.linux("alpha");
        ConnectionProfile reader = TargetFixtures.reader();
        ConnectionProfile writer = TargetFixtures.writer();
        ResolvedTarget original = ResolvedTarget.of(base, reader, writer, digester);

        // Non-connection edits change TargetRevision while keeping TargetConnection identical.
        Target renamed = new Target(base.id(), new TargetDisplayName("Renamed alpha"), new ProfileAlias("other-ro"), base.writeProfile(), new ProfileAlias("cred2"),
            base.enabled(), base.os(), base.windows(), new CapacityOverride.Explicit(new Capacity(9)), new CapacityOverride.Explicit(new Capacity(4)),
            new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));
        ConnectionProfile differentNonConnectionReader = new ConnectionProfile(reader.host(), reader.port(), reader.user(), reader.pinnedHostKey(), reader.via(),
            reader.auth(), reader.keyRef(), Setting.given("/srv/work"), AccessMode.READ_ONLY, TtyMode.TTY);
        ConnectionProfile differentNonConnectionWriter = new ConnectionProfile(writer.host(), writer.port(), writer.user(), writer.pinnedHostKey(), writer.via(),
            writer.auth(), writer.keyRef(), Setting.given("/srv/work"), AccessMode.READ_WRITE, TtyMode.TTY);
        ResolvedTarget edited = ResolvedTarget.of(renamed, differentNonConnectionReader, differentNonConnectionWriter, digester);
        assertThat(edited.revision()).isNotEqualTo(original.revision());
        assertThat(edited.connection()).isEqualTo(original.connection());

        // Each of the seven connection core fields changes TargetConnection.
        List<ConnectionProfile> variants = List.of(
            new ConnectionProfile("other.example.test", writer.port(), writer.user(), writer.pinnedHostKey(), writer.via(), writer.auth(), writer.keyRef(), writer.workdir(), writer.access(), writer.tty()),
            new ConnectionProfile(writer.host(), 2222, writer.user(), writer.pinnedHostKey(), writer.via(), writer.auth(), writer.keyRef(), writer.workdir(), writer.access(), writer.tty()),
            new ConnectionProfile(writer.host(), writer.port(), "other-user", writer.pinnedHostKey(), writer.via(), writer.auth(), writer.keyRef(), writer.workdir(), writer.access(), writer.tty()),
            new ConnectionProfile(writer.host(), writer.port(), writer.user(), Setting.given("ssh-ed25519 OTHER"), writer.via(), writer.auth(), writer.keyRef(), writer.workdir(), writer.access(), writer.tty()),
            new ConnectionProfile(writer.host(), writer.port(), writer.user(), writer.pinnedHostKey(), writer.via(), AuthMethod.AGENT, writer.keyRef(), writer.workdir(), writer.access(), writer.tty()),
            new ConnectionProfile(writer.host(), writer.port(), writer.user(), writer.pinnedHostKey(), writer.via(), writer.auth(), Setting.given("key-ref-2"), writer.workdir(), writer.access(), writer.tty()));
        for (ConnectionProfile variant : variants) {
            assertThat(TargetConnection.of(variant, digester)).as(variant.toString()).isNotEqualTo(original.connection());
        }
        ConnectionProfile bastion = new ConnectionProfile(writer.host(), writer.port(), writer.user(), writer.pinnedHostKey(), Setting.given(new ProfileAlias("bastion")), writer.auth(),
            writer.keyRef(), writer.workdir(), writer.access(), writer.tty());
        ConnectionProfile bastionHost = new ConnectionProfile("bastion.example.test", 22, "jump", Setting.given("ssh-ed25519 BASTION"), Setting.unset(), AuthMethod.KEY,
            Setting.given("key-ref-1"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        assertThat(TargetConnection.of(bastion, List.of(bastionHost), digester)).as("a jump host is a change of the connection").isNotEqualTo(original.connection());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3833")
    @Test
    @DisplayName("S2-CO-04 the wire values of the target enums and of the switch are those of 2.x")
    void wireValues() {
        JsonMapper mapper = new JsonMapper();
        assertThat(mapper.writeValueAsString(TargetOs.LINUX)).isEqualTo("\"linux\"");
        assertThat(mapper.writeValueAsString(TargetOs.WINDOWS)).isEqualTo("\"windows\"");
        assertThat(TargetOs.fromWire("linux")).contains(TargetOs.LINUX);
        assertThat(TargetOs.fromWire("LINUX")).contains(TargetOs.LINUX);
        assertThat(TargetOs.fromWire("windows")).contains(TargetOs.WINDOWS);
        assertThat(TargetOs.fromWire("Windows")).contains(TargetOs.WINDOWS);
        assertThat(TargetOs.fromWire(null)).isEmpty();
        assertThat(TargetOs.fromWire("")).isEmpty();
        assertThat(TargetOs.fromWire("macos")).isEmpty();
        assertThat(mapper.writeValueAsString(Toggle.ON)).isEqualTo("true");
        assertThat(mapper.writeValueAsString(Toggle.OFF)).isEqualTo("false");
        assertThat(mapper.writeValueAsString(CommandShell.POSIX)).isEqualTo("\"posix\"");
        assertThat(mapper.writeValueAsString(CommandShell.WINDOWS_POWERSHELL_5_1)).isEqualTo("\"windows-powershell-5.1\"");
        assertThat(AuthMethod.AGENT.wire()).isEqualTo("agent");
        assertThat(AuthMethod.KEY.wire()).isEqualTo("key");
        assertThat(AuthMethod.PASSWORD.wire()).isEqualTo("password");
        assertThat(AuthMethod.KEYCHAIN.wire()).isEqualTo("keychain");
        assertThat(AuthMethod.fromWire("agent")).contains(AuthMethod.AGENT);
        assertThat(AuthMethod.fromWire("key")).contains(AuthMethod.KEY);
        assertThat(AuthMethod.fromWire("password")).contains(AuthMethod.PASSWORD);
        assertThat(AuthMethod.fromWire("keychain")).contains(AuthMethod.KEYCHAIN);
        assertThat(AuthMethod.fromWire(null)).isEmpty();
        assertThat(AuthMethod.fromWire("")).isEmpty();
        assertThat(AuthMethod.fromWire("KEY")).isEmpty();
        assertThat(AuthMethod.fromWire(" key ")).isEmpty();
        assertThat(AuthMethod.fromWire("token")).isEmpty();
        assertThat(AuthMethod.fromWireIgnoreCase("agent")).contains(AuthMethod.AGENT);
        assertThat(AuthMethod.fromWireIgnoreCase("AGENT")).contains(AuthMethod.AGENT);
        assertThat(AuthMethod.fromWireIgnoreCase("  Agent  ")).contains(AuthMethod.AGENT);
        assertThat(AuthMethod.fromWireIgnoreCase("KEY")).contains(AuthMethod.KEY);
        assertThat(AuthMethod.fromWireIgnoreCase("\tKey\n")).contains(AuthMethod.KEY);
        assertThat(AuthMethod.fromWireIgnoreCase("Password")).contains(AuthMethod.PASSWORD);
        assertThat(AuthMethod.fromWireIgnoreCase(" KEYCHAIN ")).contains(AuthMethod.KEYCHAIN);
        assertThat(AuthMethod.fromWireIgnoreCase(null)).isEmpty();
        assertThat(AuthMethod.fromWireIgnoreCase("")).isEmpty();
        assertThat(AuthMethod.fromWireIgnoreCase("   ")).isEmpty();
        assertThat(AuthMethod.fromWireIgnoreCase("token")).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3834")
    @Test
    @DisplayName("PosixPythonExecutable and TargetDisplayName reject hidden Unicode format, BiDi, and invisible filler characters")
    void posixPythonExecutableAndDisplayNameRejectHiddenUnicode() {
        String filler3164 = Character.toString(0x3164);
        String filler115F = Character.toString(0x115F);
        String filler1160 = Character.toString(0x1160);
        String fillerFFA0 = Character.toString(0xFFA0);
        for (String badPath : List.of(
            "/usr/bin/\u202E/python3",
            "/usr/bin/\u200B/python3",
            "/usr/bin/" + filler3164 + "/python3",
            "/usr/bin/\u034F/python3",
            "/usr/bin/" + filler115F + "/python3",
            "/usr/bin/" + fillerFFA0 + "/python3"
        )) {
            assertThatThrownBy(() -> new PosixPythonExecutable(badPath))
                .as(badPath)
                .isInstanceOf(IllegalArgumentException.class);
        }
        for (String badDisplayName : List.of(
            "Prod\u034FServer",
            "Prod" + filler115F + "Server",
            "Prod" + filler1160 + "Server",
            "Prod" + filler3164 + "Server",
            "Prod" + fillerFFA0 + "Server",
            "Prod\u202EServer",
            "Prod\u200BServer"
        )) {
            assertThatThrownBy(() -> TargetDisplayName.of(badDisplayName))
                .as(badDisplayName)
                .isInstanceOf(IllegalArgumentException.class);
        }
        for (String badValue : List.of("val" + filler3164 + "x", "val\u202Ex", "val\0x", "val\uD800x")) {
            assertThatThrownBy(() -> new ConnectionProfile("host.internal", 22, "ops", Setting.given(badValue), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY))
                .as("pinnedHostKey %s", badValue).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ConnectionProfile("host.internal", 22, "ops", Setting.unset(), Setting.unset(),
                AuthMethod.KEY, Setting.given(badValue), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY))
                .as("keyRef %s", badValue).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new ConnectionProfile("host.internal", 22, "ops", Setting.unset(), Setting.unset(),
                AuthMethod.KEY, Setting.unset(), Setting.given(badValue), AccessMode.READ_ONLY, TtyMode.NO_TTY))
                .as("workdir %s", badValue).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
