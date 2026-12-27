package io.github.jaeseongs95.opermand.desktop.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseRecord;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseState;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseStore;
import io.github.jaeseongs95.opermand.app.remote.ForwardHandle;
import io.github.jaeseongs95.opermand.app.remote.ForwardOpenResult;
import io.github.jaeseongs95.opermand.app.remote.RemoteForwarder;
import io.github.jaeseongs95.opermand.app.remote.TransferFailureCause;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFrame;
import io.github.jaeseongs95.opermand.desktop.model.RfbClientPort;
import io.github.jaeseongs95.opermand.desktop.preflight.X11PreflightCheck;
import io.github.jaeseongs95.opermand.desktop.session.DesktopRuntimeSettings;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionState;
import io.github.jaeseongs95.opermand.desktop.tunnel.OwnedForwardRegistry;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopReadiness;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CleanupState;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.PosixPythonExecutable;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
class DesktopAdminHandlerTest {

    private static final int MODE_1777 = 0x3FF;
    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final Digester digester = new Sha256Digester();
    private final DesktopFailureClassifier classifier = new DesktopFailureClassifier();

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3527")
    @Test
    @DisplayName("Handles open, status, observe, input, authenticate, and close actions via JSON payloads")
    void handlesAllDesktopActionsAndValidation(@TempDir Path tmpDir) {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ResolvedTarget target = sampleRfbTarget();
        DesktopSessionCoordinator coordinator = newCoordinator(tmpDir, clock, target,
            (_, _) -> new ForwardOpenResult.Opened(new ForwardHandle() {
                @Override
                public int localPort() {
                    return 45901;
                }

                @Override
                public CleanupState release() {
                    return CleanupState.COMPLETE;
                }
            })
        );
        DesktopAdminHandler handler = new DesktopAdminHandler(coordinator, classifier, jsonMapper);

        // Rejects spoofed ownerId, missing fields, bad actions, malformed inputs
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{\"ownerId\":\"spoof\"}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle(null, jsonMapper.readTree("{}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("[]"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{}"), ""))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("unknown", jsonMapper.readTree("{}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{\"target\":\"bad target!\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\"}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"not-hex\"}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\",\"operationKey\":\"short\"}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        String openJson = "{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\",\"operationKey\":\"explicit-op-key-0001\"}";
        DesktopActionOutcome opened = handler.handle("open", jsonMapper.readTree(openJson), "admin:1");
        assertThat(opened.action()).isEqualTo("open");
        assertThat(opened.epoch()).isEqualTo(1L);
        assertThat(opened.state()).isEqualTo(DesktopSessionState.OPEN);
        assertThat(opened.state().wire()).isEqualTo("open");

        String sessionJson = "{\"sessionId\":\"" + opened.sessionId() + "\",\"epoch\":1}";
        DesktopActionOutcome status = handler.handle("status", jsonMapper.readTree(sessionJson), "admin:1");
        assertThat(status.detail()).isEqualTo("transport_ready");

        DesktopActionOutcome observed = handler.handle("observe", jsonMapper.readTree(sessionJson), "admin:1");
        JsonNode observeDetail = jsonMapper.readTree(observed.detail());
        assertThat(observeDetail.get("width").asInt()).isEqualTo(640);
        assertThat(observeDetail.get("height").asInt()).isEqualTo(480);
        String frameId = observeDetail.get("frameId").asString();

        // Malformed input payloads
        assertThatThrownBy(() -> handler.handle("input", jsonMapper.readTree("{\"sessionId\":\"" + opened.sessionId() + "\",\"epoch\":1,\"frameId\":\"" + frameId + "\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[]}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("input", jsonMapper.readTree("{\"sessionId\":\"" + opened.sessionId() + "\",\"epoch\":1,\"frameId\":\"" + frameId + "\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"drag\"}]}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("input", jsonMapper.readTree("{\"sessionId\":\"" + opened.sessionId() + "\",\"epoch\":0,\"frameId\":\"" + frameId + "\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"text\",\"text\":\"a\"}]}"), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        String inputJson = "{"
            + "\"sessionId\":\"" + opened.sessionId() + "\","
            + "\"epoch\":1,"
            + "\"frameId\":\"" + frameId + "\","
            + "\"geometryRevision\":1,"
            + "\"sequence\":1,"
            + "\"requestKey\":\"key-0001\","
            + "\"actions\":[{\"type\":\"key\",\"keysym\":65,\"down\":true},{\"type\":\"pointer\",\"x\":10,\"y\":10,\"buttons\":0},{\"type\":\"text\",\"text\":\"hi\"}]"
            + "}";
        DesktopActionOutcome input = handler.handle("input", jsonMapper.readTree(inputJson), "admin:1");
        assertThat(jsonMapper.readTree(input.detail()).get("state").asString()).isEqualTo("sent");

        String sasJson = "{"
            + "\"sessionId\":\"" + opened.sessionId() + "\","
            + "\"epoch\":1,"
            + "\"frameId\":\"" + frameId + "\","
            + "\"geometryRevision\":1,"
            + "\"sequence\":2,"
            + "\"requestKey\":\"key-0002\","
            + "\"action\":\"sas\","
            + "\"confirmed\":true"
            + "}";
        DesktopActionOutcome sas = handler.handle("authenticate", jsonMapper.readTree(sasJson), "admin:1");
        assertThat(jsonMapper.readTree(sas.detail()).get("sequence").asLong()).isEqualTo(2L);

        String authJson = "{"
            + "\"sessionId\":\"" + opened.sessionId() + "\","
            + "\"epoch\":1,"
            + "\"frameId\":\"" + frameId + "\","
            + "\"geometryRevision\":1,"
            + "\"sequence\":3,"
            + "\"requestKey\":\"key-0003\","
            + "\"action\":\"credential\","
            + "\"confirmed\":true,"
            + "\"value\":\"secret-val\""
            + "}";
        DesktopActionOutcome auth = handler.handle("authenticate", jsonMapper.readTree(authJson), "admin:1");
        assertThat(jsonMapper.readTree(auth.detail()).get("sequence").asLong()).isEqualTo(3L);

        DesktopActionOutcome closed = handler.handle("close", jsonMapper.readTree(sessionJson), "admin:1");
        assertThat(closed.state()).isEqualTo(DesktopSessionState.CLOSED);
        assertThat(closed.state().wire()).isEqualTo("closed");
        JsonNode closeDetail = jsonMapper.readTree(closed.detail());
        assertThat(closeDetail.get("teardownStatus").asString()).isEqualTo("clean");
        assertThat(closeDetail.get("closedForwards").asInt()).isEqualTo(1);

        // Additional malformed authenticate/input edge branches (non-boolean confirmed, non-string value, missing keysym down, integer overflow, bad action object)
        assertInvalidInput(handler, "authenticate",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"action\":\"sas\",\"confirmed\":\"yes\"}", "admin:1");
        assertInvalidInput(handler, "authenticate",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"action\":\"credential\",\"confirmed\":true,\"value\":123}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[\"not-obj\"]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"key\",\"keysym\":65,\"down\":\"true\"}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":999999999999,\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":9223372036854775808,\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":-9223372036854775809,\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":-1,\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"text\",\"text\":\"" + "x".repeat(5000) + "\"}]}", "admin:1");
        assertInvalidInput(handler, "open",
            "{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\",\"operationKey\":\"\"}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":123,\"epoch\":1}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":\"s\",\"epoch\":\"bad\"}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":\"s\",\"epoch\":9223372036854775808}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":\"s\",\"epoch\":-9223372036854775809}", "admin:1");

        // Null payload, null owner, missing fields, null optionalText, non-string optionalText, missing/non-int/underflow int, >128 actions
        assertThatThrownBy(() -> handler.handle("open", null, "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree("{}"), null))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
        assertInvalidInput(handler, "status", "{\"epoch\":1}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":\"\",\"epoch\":1}", "admin:1");
        assertInvalidInput(handler, "status", "{\"sessionId\":\"s\"}", "admin:1");
        assertInvalidInput(handler, "open",
            "{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\",\"operationKey\":123}", "admin:1");
        assertInvalidInput(handler, "authenticate",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"action\":\"sas\"}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\"}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":{}}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"key\",\"keysym\":65}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":\"bad\",\"y\":0,\"buttons\":0}]}", "admin:1");
        assertInvalidInput(handler, "input",
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":[{\"type\":\"pointer\",\"x\":-999999999999,\"y\":0,\"buttons\":0}]}", "admin:1");

        StringBuilder tooManyActions = new StringBuilder("[");
        for (int i = 0; i < 129; i++) {
            if (i > 0) {
                tooManyActions.append(',');
            }
            tooManyActions.append("{\"type\":\"key\",\"keysym\":65,\"down\":true}");
        }
        tooManyActions.append(']');
        assertThatThrownBy(() -> handler.handle("input", jsonMapper.readTree(
            "{\"sessionId\":\"s\",\"epoch\":1,\"frameId\":\"f\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k1\",\"actions\":" + tooManyActions + "}"
        ), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));

        // Explicit null optional operationKey and explicit null value on SAS authenticate succeed
        DesktopActionOutcome openedNullOpKey = handler.handle("open", jsonMapper.readTree(
            "{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\",\"operationKey\":null}"
        ), "admin:2");
        DesktopActionOutcome obsNullOp = handler.handle("observe", jsonMapper.readTree(
            "{\"sessionId\":\"" + openedNullOpKey.sessionId() + "\",\"epoch\":1}"
        ), "admin:2");
        String nullOpFrame = jsonMapper.readTree(obsNullOp.detail()).get("frameId").asString();
        DesktopActionOutcome sasNullVal = handler.handle("authenticate", jsonMapper.readTree(
            "{\"sessionId\":\"" + openedNullOpKey.sessionId() + "\",\"epoch\":1,\"frameId\":\"" + nullOpFrame
                + "\",\"geometryRevision\":1,\"sequence\":1,\"requestKey\":\"k-null-val\",\"action\":\"sas\",\"confirmed\":true,\"value\":null}"
        ), "admin:2");
        assertThat(jsonMapper.readTree(sasNullVal.detail()).get("sequence").asLong()).isEqualTo(1L);
        handler.handle("close", jsonMapper.readTree(
            "{\"sessionId\":\"" + openedNullOpKey.sessionId() + "\",\"epoch\":1}"
        ), "admin:2");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3528")
    @Test
    @DisplayName("DesktopAdminHandler maps start timeout to DESKTOP_START_TIMEOUT and expired lease to DESKTOP_EXPIRED")
    void translatesStartTimeoutAndLeaseExpirationToDistinctErrorCodes(@TempDir Path tmpDir) {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        ResolvedTarget target = sampleRfbTarget();
        DesktopSessionCoordinator coordinator = newCoordinator(tmpDir, clock, target,
            (_, _) -> new ForwardOpenResult.Refused(TransferFailureCause.DEADLINE));
        DesktopAdminHandler handler = new DesktopAdminHandler(coordinator, classifier, jsonMapper);

        String openJson = "{\"target\":\"linux-rfb\",\"expectedTargetRevision\":\"" + target.revision().hex() + "\"}";
        assertThatThrownBy(() -> handler.handle("open", jsonMapper.readTree(openJson), "admin:1"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_START_TIMEOUT));

        // Expired lease maps to DESKTOP_EXPIRED
        var now = new java.util.concurrent.atomic.AtomicReference<>(T0);
        Clock mutableClock = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public java.time.Instant instant() {
                return now.get();
            }
        };
        RemoteForwarder expForwarder = (_, _) -> new ForwardOpenResult.Opened(new io.github.jaeseongs95.opermand.app.remote.ForwardHandle() {
            @Override
            public int localPort() {
                return 19090;
            }

            @Override
            public io.github.jaeseongs95.opermand.domain.operation.CleanupState release() {
                return io.github.jaeseongs95.opermand.domain.operation.CleanupState.COMPLETE;
            }
        });
        DesktopSessionCoordinator expCoordinator = newCoordinator(tmpDir, mutableClock, target, expForwarder);
        DesktopAdminHandler expHandler = new DesktopAdminHandler(expCoordinator, classifier, jsonMapper);
        DesktopActionOutcome opened = expHandler.handle("open", jsonMapper.readTree(openJson), "admin:exp");
        now.set(T0.plus(Duration.ofHours(2)));
        assertThatThrownBy(() -> expHandler.handle("observe",
            jsonMapper.readTree("{\"sessionId\":\"" + opened.sessionId() + "\",\"epoch\":" + opened.epoch() + "}"), "admin:exp"))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_EXPIRED));
    }

    private void assertInvalidInput(DesktopAdminHandler handler, String action, String json, String owner) {
        assertThatThrownBy(() -> handler.handle(action, jsonMapper.readTree(json), owner))
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(DesktopErrorCode.DESKTOP_INVALID_INPUT));
    }

    private DesktopSessionCoordinator newCoordinator(
        Path tmpDir,
        Clock clock,
        ResolvedTarget target,
        RemoteForwarder forwarder
    ) {
        DesktopLeaseService leaseService = new DesktopLeaseService(new InMemoryLeaseStore(), digester, clock);
        TargetSource targetSource = _ -> new TargetLookup.Found(target);
        RfbClientPort fakeClient = new RfbClientPort() {
            @Override
            public DesktopFrame observe(Duration timeout) {
                return new DesktopFrame(640, 480, 1L, new byte[] {1, 2, 3});
            }

            @Override
            public void sendInput(DesktopActions actions) {
            }

            @Override
            public boolean releaseHeldInputs() {
                return true;
            }

            @Override
            public DesktopReadiness readState(Instant observedAt) {
                return DesktopReadiness.transportReady(observedAt);
            }

            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public void close() {
            }
        };
        DesktopRuntimeSettings settings = new DesktopRuntimeSettings(
            Duration.ofMinutes(15), Duration.ofMinutes(2), Duration.ofSeconds(5),
            Duration.ofSeconds(5), Duration.ofSeconds(2), 2, 1, 4_194_304, true, tmpDir
        );
        return new DesktopSessionCoordinator(
            leaseService, targetSource, forwarder, (_, _, _, _) -> fakeClient,
            new OwnedForwardRegistry(classifier, clock),
            new X11PreflightCheck(tmpDir, classifier, _ -> new X11PreflightCheck.ModeResult.PosixMode(MODE_1777)),
            classifier, digester, clock, settings
        );
    }

    private ResolvedTarget sampleRfbTarget() {
        Target target = new Target(
            new TargetId("linux-rfb"),
            TargetDisplayName.of("linux-rfb"),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            Setting.given(PosixPythonExecutable.DEFAULT),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.AttachedRfb(Toggle.ON, 5901, DesktopGeometry.standard())
        );
        ConnectionProfile read = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_ONLY, TtyMode.NO_TTY
        );
        ConnectionProfile write = new ConnectionProfile(
            "127.0.0.1", 22, "ops",
            Setting.given("SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU"),
            Setting.unset(), AuthMethod.KEY, Setting.given("key-ref"),
            Setting.given("/home/ops"), AccessMode.READ_WRITE, TtyMode.NO_TTY
        );
        return ResolvedTarget.of(target, read, write, digester);
    }

    private static final class InMemoryLeaseStore implements DesktopLeaseStore {
        private final Map<String, DesktopLeaseRecord> bySession = new ConcurrentHashMap<>();

        @Override
        public Optional<DesktopLeaseRecord> findByOperationKey(RequestKey operationKey) {
            return bySession.values().stream().filter(r -> r.operationKey().equals(operationKey)).findFirst();
        }

        @Override
        public Optional<DesktopLeaseRecord> findBySessionId(String sessionId) {
            return Optional.ofNullable(bySession.get(sessionId));
        }

        @Override
        public void insert(DesktopLeaseRecord record) {
            bySession.put(record.sessionId(), record);
        }

        @Override
        public boolean closeIfOpen(String sessionId, long expectedVersion, Instant closedAt) {
            java.util.concurrent.atomic.AtomicBoolean updated = new java.util.concurrent.atomic.AtomicBoolean();
            bySession.computeIfPresent(sessionId, (_, current) -> {
                if (current.state() != DesktopLeaseState.OPEN || current.version() != expectedVersion) {
                    return current;
                }
                updated.set(true);
                return new DesktopLeaseRecord(
                    current.sessionId(), current.operationKey(), current.inputDigest(), current.targetId(),
                    current.targetRevision(), current.backend(), current.epoch(), DesktopLeaseState.CLOSED,
                    current.openedAt(), current.expiresAt(), closedAt, current.version() + 1L
                );
            });
            return updated.get();
        }

        @Override
        public boolean expireIfOpen(String sessionId, long expectedVersion, Instant expiredAt) {
            java.util.concurrent.atomic.AtomicBoolean updated = new java.util.concurrent.atomic.AtomicBoolean();
            bySession.computeIfPresent(sessionId, (_, current) -> {
                if (current.state() != DesktopLeaseState.OPEN || current.version() != expectedVersion) {
                    return current;
                }
                updated.set(true);
                return new DesktopLeaseRecord(
                    current.sessionId(), current.operationKey(), current.inputDigest(), current.targetId(),
                    current.targetRevision(), current.backend(), current.epoch(), DesktopLeaseState.EXPIRED,
                    current.openedAt(), current.expiresAt(), expiredAt, current.version() + 1L
                );
            });
            return updated.get();
        }

        @Override
        public int expireAllOpen(Instant expiredAt) {
            return 0;
        }

        @Override
        public List<DesktopLeaseRecord> listOpen() {
            return List.of();
        }

        @Override
        public long countOpen() {
            return 0;
        }
    }
}
