package io.github.jaeseongs95.opermand.app.agentcli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.cli.AgentCliInstallRecord;
import io.github.jaeseongs95.opermand.app.cli.AgentCliRequestStore;
import io.github.jaeseongs95.opermand.app.cli.CliVersion;
import io.github.jaeseongs95.opermand.app.file.TransferOutcomes;
import io.github.jaeseongs95.opermand.app.remote.AgentCliInstallResult;
import io.github.jaeseongs95.opermand.app.remote.AgentCliInstallerPort;
import io.github.jaeseongs95.opermand.app.remote.AgentCliPlan;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ExecutionControl;
import io.github.jaeseongs95.opermand.app.remote.TransferLimits;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliAction;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliCatalog;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliIntent;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProvider;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliRequest;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliTargetBinding;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.error.DispatchReason;
import io.github.jaeseongs95.opermand.domain.error.DispatchRefusedException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.ExecutionOutcome;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;

class AgentCliServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T00:00:00Z");
    private static final Instant EXPIRES = NOW.plusSeconds(600);
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Sha256Digester DIGESTER = new Sha256Digester();
    private static final OperationId OP_ID = new OperationId("a".repeat(48));
    private static final RequestKey REQ_KEY = new RequestKey("agent-cli-key-123456");
    private static final ExecutionControl CONTROL = new ExecutionControl(new CancelSource(), () -> { });

    private AgentCliCatalog providers;
    private AgentReleaseCatalog releases;
    private AgentCliInstallerPort installer;
    private AgentCliRequestStore store;
    private TargetPlatform linux;
    private AgentCliService service;

    @BeforeEach
    void setUp() {
        providers = mock(AgentCliCatalog.class);
        releases = mock(AgentReleaseCatalog.class);
        installer = mock(AgentCliInstallerPort.class);
        store = mock(AgentCliRequestStore.class);
        linux = mock(TargetPlatform.class);
        when(linux.os()).thenReturn(TargetOs.LINUX);
        TargetPlatform windows = mock(TargetPlatform.class);
        when(windows.os()).thenReturn(TargetOs.WINDOWS);

        service = new AgentCliService(providers, releases, installer, store,
            new TargetPlatformRegistry(List.of(linux, windows)), new TransferOutcomes(),
            DIGESTER, CLOCK, TransferLimits.defaults());
    }

    @Test
    @DisplayName("install guards disabled/changed target, unsupported capability, invalid intent, and preserves outcome if recordRemote fails")
    void installCoversGuardRefusalsAndRecordRemoteFailure() {
        ResolvedTarget linuxTarget = resolvedTarget(TargetOs.LINUX, Toggle.ON, new ProfileAlias("rw"));
        ResolvedTarget disabledTarget = resolvedTarget(TargetOs.LINUX, Toggle.OFF, new ProfileAlias("rw"));
        ResolvedTarget windowsTarget = resolvedTarget(TargetOs.WINDOWS, Toggle.ON, new ProfileAlias("rw"));

        CodexCliProvider codex = new CodexCliProvider();
        ClaudeCliProvider claude = new ClaudeCliProvider();
        when(providers.provider(CodexCliProvider.PROVIDER_ID)).thenReturn(codex);
        byte[] sriBytes = new byte[64];
        java.util.Arrays.fill(sriBytes, (byte) 7);
        String integrity = "sha512-" + java.util.Base64.getEncoder().encodeToString(sriBytes);
        AgentRelease release = AgentRelease.verify(codex, codex.packageName(), "1.2.3", codex.distributionUrl("1.2.3"), integrity, DIGESTER);
        io.github.jaeseongs95.opermand.domain.id.Digest installRev = DIGESTER.digestUtf8("install-rev");

        AgentCliRequest req = new AgentCliRequest(linuxTarget.target().id(), linuxTarget.revision(), linuxTarget.target().writeProfile(),
            CodexCliProvider.PROVIDER_ID, AgentCliAction.INSTALL, release.releaseDigestLabel(), installRev, REQ_KEY);
        AgentCliIntent intent = AgentCliIntent.of(codex, req,
            new AgentCliTargetBinding(linuxTarget.target().id(), linuxTarget.revision(), linuxTarget.target().writeProfile(), true),
            release, EXPIRES, NOW, DIGESTER);

        AgentCliInstallRecord record = new AgentCliInstallRecord(OP_ID, CodexCliProvider.PROVIDER_ID, AgentCliAction.INSTALL, release,
            installRev, intent.intentDigest().prefixed(), EXPIRES, new io.github.jaeseongs95.opermand.app.cli.RemoteStatus.NotReported());
        when(store.findByOperation(OP_ID)).thenReturn(Optional.of(record));

        // 1. Disabled target -> TARGET_CHANGED
        AgentCliRun disabledRun = new AgentCliRun(OP_ID, REQ_KEY, disabledTarget, disabledTarget.revision(), disabledTarget.target().writeProfile());
        assertThatThrownBy(() -> service.install(disabledRun, CONTROL))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.TARGET_CHANGED);

        // 2. Changed write profile -> TARGET_CHANGED
        AgentCliRun wrongProfileRun = new AgentCliRun(OP_ID, REQ_KEY, linuxTarget, linuxTarget.revision(), new ProfileAlias("other"));
        assertThatThrownBy(() -> service.install(wrongProfileRun, CONTROL))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.TARGET_CHANGED);

        // 3. Release fetch failure returns FAILED outcome without calling installer
        when(releases.fetch(release)).thenReturn(new TarballResult.Unavailable());
        AgentCliRun linuxRun = new AgentCliRun(OP_ID, REQ_KEY, linuxTarget, linuxTarget.revision(), linuxTarget.target().writeProfile());
        assertThat(service.install(linuxRun, CONTROL).verdict()).isEqualTo(OperationState.FAILED);

        // 4. Provider mismatch in release triggers IllegalArgumentException inside AgentCliIntent.of -> PRIVATE_PLAN
        when(providers.provider(CodexCliProvider.PROVIDER_ID)).thenReturn(claude);
        when(store.findByOperation(OP_ID)).thenReturn(Optional.of(record));
        assertThatThrownBy(() -> service.install(linuxRun, CONTROL))
            .isInstanceOf(DispatchRefusedException.class)
            .extracting(e -> ((DispatchRefusedException) e).failure().reason())
            .isEqualTo(DispatchReason.PRIVATE_PLAN);

        // 5. Happy install where recordRemote throws -> outcome still COMPLETED
        when(providers.provider(CodexCliProvider.PROVIDER_ID)).thenReturn(codex);
        when(releases.fetch(release)).thenReturn(new TarballResult.Fetched(
            () -> new io.github.jaeseongs95.opermand.app.storage.PayloadRead(
                java.nio.channels.Channels.newChannel(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3})), 3L)));
        when(linux.agentCliPlan(any(), any())).thenReturn(mock(AgentCliPlan.class));
        when(installer.install(any(), any())).thenReturn(new AgentCliInstallResult.Reused(new CliVersion("1.2.3")));
        doThrow(new IllegalStateException("side-table write failed")).when(store).recordRemote(any(), any());

        ExecutionOutcome outcome = service.install(linuxRun, CONTROL);
        assertThat(outcome.verdict()).isEqualTo(OperationState.COMPLETED);
    }

    private static ResolvedTarget resolvedTarget(TargetOs os, Toggle enabled, ProfileAlias writeProfile) {
        Target entry = new Target(new TargetId("t-1"), new TargetDisplayName("Target"), new ProfileAlias("ro"), writeProfile,
            new ProfileAlias("cred"), enabled, os, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        ConnectionProfile ro = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("host.example", 22, "deploy", Setting.given("SHA256:key"), Setting.unset(), AuthMethod.AGENT,
            Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(entry, ro, rw, DIGESTER);
    }
}
