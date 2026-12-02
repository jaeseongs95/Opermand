package io.github.jaeseongs95.opermand.app.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.command.CommandNames;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.RuleLookup;
import io.github.jaeseongs95.opermand.domain.command.SourceContract;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.WindowsRemotePath;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTargets;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;

class ConfiguredFilePathPolicyTest {

    private static final Digester DIGESTER = new Sha256Digester();
    private static final TargetId LINUX_ID = new TargetId("linux-1");
    private static final TargetId WIN_CONFINED_ID = new TargetId("win-confined");
    private static final TargetId WIN_BARE_ID = new TargetId("win-bare");

    private static ConnectionProfile profile(AccessMode access) {
        return new ConnectionProfile("10.0.0.1", 22, "ops", Setting.given("SHA256:test-host-key"), Setting.unset(),
            AuthMethod.KEY, Setting.unset(), Setting.unset(), access, TtyMode.NO_TTY);
    }

    private static ResolvedTarget linuxTarget() {
        Target target = new Target(LINUX_ID, new TargetDisplayName("Linux"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("r1"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER);
    }

    private static ResolvedTarget windowsTarget(TargetId id, String workdir) {
        WindowsRuntime winRuntime = workdir != null
            ? new WindowsRuntime(Setting.given(new WindowsDirectory(workdir)), Setting.unset())
            : WindowsRuntime.none();
        Target target = new Target(id, new TargetDisplayName("Win"), new ProfileAlias("win-ro"), new ProfileAlias("win-rw"),
            new ProfileAlias("r1"), Toggle.ON, TargetOs.WINDOWS, winRuntime,
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        return ResolvedTarget.of(target, profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER);
    }

    @Test
    @DisplayName("resolves Enforce on Windows workdir/explicit roots, NotApplicable on Linux, Bypass on testServer, and Unconfirmed fail-closed")
    void resolvesAllowedRootsAndBypassCleanly() {
        ResolvedTarget linux = linuxTarget();
        ResolvedTarget winConfined = windowsTarget(WIN_CONFINED_ID, "C:\\Work\\Allowed");
        ResolvedTarget winBare = windowsTarget(WIN_BARE_ID, null);
        TargetSource targets = new ResolvedTargets(List.of(linux, winConfined, winBare))::lookup;

        AtomicBoolean testModeAvailable = new AtomicBoolean(false);
        TargetRule testServerRule = new TargetRule(WIN_CONFINED_ID, winConfined.connection(), winConfined.target().writeProfile(),
            TargetOs.WINDOWS, new CommandNames(List.of()), new CommandNames(List.of()),
            Toggle.OFF, Toggle.OFF, Toggle.OFF, Toggle.ON, SourceContract.NONE);
        CommandPolicyStore policies = new CommandPolicyStore() {
            @Override
            public PolicySnapshot current() {
                return new PolicySnapshot(1L, new CommandPolicyDocument(List.of(testServerRule)));
            }

            @Override
            public TargetPolicy targetPolicy(TargetId targetId) {
                return WIN_CONFINED_ID.equals(targetId)
                    ? new TargetPolicy(1L, new RuleLookup.Rule(testServerRule))
                    : TargetPolicy.none();
            }

            @Override
            public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                return new PolicySnapshot(expectedRevision + 1, next);
            }
        };

        ConfiguredFilePathPolicy defaultPolicy = new ConfiguredFilePathPolicy(targets, policies);
        assertThat(defaultPolicy.decide(null, null)).isEqualTo(new PathPolicyDecision.Unconfirmed());
        assertThat(defaultPolicy.decide(new TargetId("missing"), null)).isEqualTo(new PathPolicyDecision.Unconfirmed());
        assertThat(defaultPolicy.decide(LINUX_ID, new PosixRemotePath("/etc/hosts"))).isEqualTo(new PathPolicyDecision.NotApplicable());
        assertThat(defaultPolicy.decide(WIN_BARE_ID, new WindowsRemotePath("C:\\x.txt"))).isEqualTo(new PathPolicyDecision.Unconfirmed());
        assertThat(defaultPolicy.decide(WIN_CONFINED_ID, null)).isEqualTo(new PathPolicyDecision.Bypass());

        ConfiguredFilePathPolicy explicitPolicy = new ConfiguredFilePathPolicy(targets, policies,
            Map.of(LINUX_ID, new PosixRemotePath("/srv/safe"), WIN_CONFINED_ID, new WindowsRemotePath("D:\\Explicit")),
            testModeAvailable::get);
        assertThat(explicitPolicy.decide(LINUX_ID, new PosixRemotePath("/srv/safe/a.txt")))
            .isEqualTo(new PathPolicyDecision.Enforce(new PosixRemotePath("/srv/safe")));
        assertThat(explicitPolicy.decide(WIN_CONFINED_ID, new WindowsRemotePath("C:\\outside.txt")))
            .isEqualTo(new PathPolicyDecision.Enforce(new WindowsRemotePath("D:\\Explicit")));

        testModeAvailable.set(true);
        assertThat(explicitPolicy.decide(WIN_CONFINED_ID, new WindowsRemotePath("C:\\outside.txt"))).isEqualTo(new PathPolicyDecision.Bypass());

        ConfiguredFilePathPolicy fallbackWorkdirPolicy = new ConfiguredFilePathPolicy(targets, new CommandPolicyStore() {
            @Override
            public PolicySnapshot current() {
                return new PolicySnapshot(0L, CommandPolicyDocument.empty());
            }

            @Override
            public TargetPolicy targetPolicy(TargetId targetId) {
                return TargetPolicy.none();
            }

            @Override
            public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                return new PolicySnapshot(expectedRevision + 1, next);
            }
        });
        assertThat(fallbackWorkdirPolicy.decide(WIN_CONFINED_ID, null))
            .isEqualTo(new PathPolicyDecision.Enforce(new WindowsRemotePath("C:\\Work\\Allowed")));
    }

    @Test
    @DisplayName("enforces Linux target allowedRoot and rejects sibling-prefix escapes")
    void enforcesLinuxAllowedRootWhenConfigured() {
        TargetId confinedLinuxId = new TargetId("linux-confined");
        Target linuxWithRoot = new Target(confinedLinuxId, new TargetDisplayName("Linux Confined"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("r1"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), Setting.unset(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop(),
            Setting.given(new PosixRemotePath("/srv/app")));
        ResolvedTarget confinedLinux = ResolvedTarget.of(linuxWithRoot, profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER);
        ResolvedTarget bareLinux = linuxTarget();
        TargetSource targets = new ResolvedTargets(List.of(confinedLinux, bareLinux))::lookup;

        CommandPolicyStore emptyPolicies = new CommandPolicyStore() {
            @Override
            public PolicySnapshot current() {
                return new PolicySnapshot(0L, CommandPolicyDocument.empty());
            }

            @Override
            public TargetPolicy targetPolicy(TargetId targetId) {
                return TargetPolicy.none();
            }

            @Override
            public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                return new PolicySnapshot(expectedRevision + 1, next);
            }
        };

        ConfiguredFilePathPolicy policy = new ConfiguredFilePathPolicy(targets, emptyPolicies);
        assertThat(policy.decide(confinedLinuxId, new PosixRemotePath("/srv/app/releases/app.jar")))
            .isEqualTo(new PathPolicyDecision.Enforce(new PosixRemotePath("/srv/app")));
        assertThat(policy.decide(LINUX_ID, new PosixRemotePath("/etc/hosts")))
            .isEqualTo(new PathPolicyDecision.NotApplicable());

        Target slashRootTarget = new Target(new TargetId("linux-slash-root"), new TargetDisplayName("Slash Root"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("r1"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(), Setting.unset(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop(),
            Setting.given(new PosixRemotePath("///")));
        ResolvedTarget slashRootResolved = ResolvedTarget.of(slashRootTarget, profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER);
        ConfiguredFilePathPolicy slashPolicy = new ConfiguredFilePathPolicy(new ResolvedTargets(List.of(slashRootResolved))::lookup, emptyPolicies);
        assertThat(slashPolicy.decide(slashRootTarget.id(), new PosixRemotePath("/etc/hosts")))
            .isEqualTo(new PathPolicyDecision.NotApplicable());

        Target winDriveRootTarget = new Target(new TargetId("win-drive-root"), new TargetDisplayName("Win Drive Root"), new ProfileAlias("ro"), new ProfileAlias("rw"),
            new ProfileAlias("r1"), Toggle.ON, TargetOs.WINDOWS, new WindowsRuntime(Setting.given(new WindowsDirectory("C:\\")), Setting.unset()),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ResolvedTarget winDriveRootResolved = ResolvedTarget.of(winDriveRootTarget, profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER);
        ConfiguredFilePathPolicy winDriveRootPolicy = new ConfiguredFilePathPolicy(new ResolvedTargets(List.of(winDriveRootResolved))::lookup, emptyPolicies);
        assertThat(winDriveRootPolicy.decide(winDriveRootTarget.id(), new WindowsRemotePath("C:\\Windows\\System32\\drivers\\etc\\hosts")))
            .isEqualTo(new PathPolicyDecision.Unconfirmed());

        PosixRemotePath root = new PosixRemotePath("/srv/app");
        assertThat(new PosixRemotePath("/srv/app/data.txt").isWithin(root)).isTrue();
        assertThat(new PosixRemotePath("/srv/app2/data.txt").isWithin(root)).isFalse();
        assertThat(new PosixRemotePath("/etc/passwd").isWithin(root)).isFalse();
        assertThat(confinedLinux.revision()).isNotEqualTo(
            ResolvedTarget.of(
                new Target(confinedLinuxId, new TargetDisplayName("Linux Confined"), new ProfileAlias("ro"), new ProfileAlias("rw"),
                    new ProfileAlias("r1"), Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
                    new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop()),
                profile(AccessMode.READ_ONLY), profile(AccessMode.READ_WRITE), DIGESTER
            ).revision()
        );
    }
}
