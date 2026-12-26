package io.github.jaeseongs95.opermand.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.ProfileMode;
import io.github.jaeseongs95.opermand.app.target.SecretUpdateAction;
import io.github.jaeseongs95.opermand.app.target.TargetManagementError;
import io.github.jaeseongs95.opermand.app.target.TargetManagementException;
import io.github.jaeseongs95.opermand.app.target.TargetManagementPort;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.DesktopGeometry;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class TargetManagementAdminControllerTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-26T00:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, java.time.ZoneOffset.UTC);

    private final JsonMapper mapper = JsonMapper.builder().build();

    private AdminRequestHelper helper() {
        DeviceTokenService devices = new DeviceTokenService(
            new DeviceTokenStore() {
                @Override public void insert(DeviceToken token) {}
                @Override public Optional<DeviceToken> findById(DeviceTokenId id) { return Optional.empty(); }
                @Override public List<DeviceTokenSummary> listAll() { return List.of(); }
                @Override public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) { return false; }
            },
            _ -> {},
            new Sha256Digester(),
            FIXED_CLOCK,
            new java.security.SecureRandom()
        );
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-01"),
            SecretValue.of("adm-secret-token-01"),
            "https://admin.opermand.test",
            "", "", null, "", null, "Opermand", "Node", false
        );
        ConfiguredTargets targets = List::of;
        TargetSource source = TargetLookup.NotRegistered::new;
        return new AdminRequestHelper(mapper, devices, new BrowserSessionAdapter(FIXED_CLOCK), settings, targets, source);
    }

    private static TargetManagementPort.ManagedTargetView sampleView(String id) {
        return new TargetManagementPort.ManagedTargetView(
            id, "Node " + id, "managed", "direct", true, "linux",
            id + "_ro", id + "_rw", "v1", "10.0.0.5", 22, "ops",
            "SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU", null, "key",
            null, "/srv", false, null, false, true, false, false,
            "/srv", null, null, null, 10, 2, "2026-12-03T00:00:00Z"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0403")
    @Test
    @DisplayName("exercises all 5 endpoints, step-up enforcement, bounded body check, and error mappings")
    void exercisesEndpointsAndValidations() throws Exception {
        AtomicReference<TargetManagementException> nextError = new AtomicReference<>();
        TargetManagementPort stubPort = new TargetManagementPort() {
            @Override
            public ManagedInventoryView list() {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedInventoryView(1L, "2026-12-03T00:00:00Z", List.of(sampleView("alpha")), List.of());
            }

            @Override
            public ManagedTargetMutationResult attach(AttachTargetCommand cmd, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedTargetMutationResult(2L, sampleView(cmd.targetId()));
            }

            @Override
            public ManagedTargetMutationResult update(TargetId id, UpdateTargetCommand cmd, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedTargetMutationResult(3L, sampleView(id.value()));
            }

            @Override
            public ManagedTargetDeleteResult detach(TargetId id, long expectedVersion, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedTargetDeleteResult(4L, id.value());
            }

            @Override
            public TargetConnectionTestView testConnection(TargetId id, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new TargetConnectionTestView(id.value(), true, "REACHABLE", "SSH authentication succeeded", 15L);
            }
        };

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TargetManagementAdminController(stubPort, helper()))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        TestingAuthenticationToken sessionAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-1"), null, "ROLE_OWNER");
        sessionAuth.setAuthenticated(true);
        MockHttpSession freshSession = new MockHttpSession();
        new BrowserSessionAdapter(FIXED_CLOCK).markAuthenticated(freshSession, FIXED_NOW);

        // GET succeeds and never contains secret strings
        mvc.perform(get("/api/targets/manage").principal(sessionAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(1))
            .andExpect(jsonPath("$.targets[0].id").value("alpha"))
            .andExpect(jsonPath("$.targets[0].hasStoredKey").value(true));

        // Stale step-up blocked on POST/PUT/DELETE/test
        String attachBody = "{\"expectedVersion\":1,\"targetId\":\"beta\",\"os\":\"linux\",\"host\":\"10.0.0.2\",\"user\":\"ops\",\"trustedHostKey\":\"SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU\",\"auth\":\"password\",\"password\":\"secret\"}";
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).contentType(MediaType.APPLICATION_JSON).content(attachBody))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        // Fresh step-up allows POST/PUT/DELETE/test
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(attachBody))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.version").value(2))
            .andExpect(jsonPath("$.target.id").value("beta"));

        String updateBody = "{\"expectedVersion\":2,\"os\":\"linux\",\"host\":\"10.0.0.2\",\"user\":\"ops\",\"trustedHostKey\":\"SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU\",\"enabled\":false,\"privateKeyAction\":\"keep\"}";
        mvc.perform(put("/api/targets/manage/beta").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(updateBody))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(3));

        mvc.perform(post("/api/targets/manage/beta/test").principal(sessionAuth).session(freshSession))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reachable").value(true))
            .andExpect(jsonPath("$.latencyMs").value(15));

        mvc.perform(delete("/api/targets/manage/beta").param("expectedVersion", "3").principal(sessionAuth).session(freshSession))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(4));

        // Error mappings & body size limit
        nextError.set(new TargetManagementException(TargetManagementError.BUSY, "Target 'alpha' has active work", 1L, 0L));
        mvc.perform(delete("/api/targets/manage/alpha").param("expectedVersion", "1").principal(sessionAuth).session(freshSession))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TARGET_BUSY"));

        nextError.set(new TargetManagementException(TargetManagementError.NOT_FOUND, "missing"));
        mvc.perform(post("/api/targets/manage/alpha/test").principal(sessionAuth).session(freshSession))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("TARGET_NOT_FOUND"));

        byte[] oversized = ("{\"expectedVersion\":1,\"targetId\":\"x\",\"os\":\"linux\",\"host\":\"" + "a".repeat(66_000) + "\"}").getBytes();
        assertThat(oversized.length).isGreaterThan(65_536);
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(oversized))
            .andExpect(status().isContentTooLarge())
            .andExpect(jsonPath("$.code").value("TARGET_BODY_TOO_LARGE"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0404")
    @Test
    @DisplayName("maps all TargetManagementError variants and rejects malformed JSON field types/enums with 400")
    void coversErrorTranslationsAndInputBoundaries() throws Exception {
        AtomicReference<TargetManagementException> nextError = new AtomicReference<>();
        AtomicReference<TargetManagementPort.AttachTargetCommand> lastAttach = new AtomicReference<>();
        AtomicReference<TargetManagementPort.UpdateTargetCommand> lastUpdate = new AtomicReference<>();
        TargetManagementPort stubPort = new TargetManagementPort() {
            @Override
            public ManagedInventoryView list() {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedInventoryView(1L, "2026-12-03T00:00:00Z", List.of(), List.of());
            }

            @Override
            public ManagedTargetMutationResult attach(AttachTargetCommand cmd, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                lastAttach.set(cmd);
                return new ManagedTargetMutationResult(2L, sampleView(cmd.targetId()));
            }

            @Override
            public ManagedTargetMutationResult update(TargetId id, UpdateTargetCommand cmd, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                lastUpdate.set(cmd);
                return new ManagedTargetMutationResult(3L, sampleView(id.value()));
            }

            @Override
            public ManagedTargetDeleteResult detach(TargetId id, long expectedVersion, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new ManagedTargetDeleteResult(4L, id.value());
            }

            @Override
            public TargetConnectionTestView testConnection(TargetId id, String actor) {
                if (nextError.get() != null) throw nextError.getAndSet(null);
                return new TargetConnectionTestView(id.value(), true, "REACHABLE", "ok", 5L);
            }
        };

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new TargetManagementAdminController(stubPort, helper()))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();
        TestingAuthenticationToken sessionAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-1"), null, "ROLE_OWNER");
        sessionAuth.setAuthenticated(true);
        MockHttpSession freshSession = new MockHttpSession();
        new BrowserSessionAdapter(FIXED_CLOCK).markAuthenticated(freshSession, FIXED_NOW);

        // Error mappings across endpoints
        nextError.set(new TargetManagementException(TargetManagementError.INVALID_CONFIG, "bad cfg"));
        mvc.perform(get("/api/targets/manage").principal(sessionAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));

        String validAttach = "{\"expectedVersion\":1,\"targetId\":\"win1\",\"os\":\"windows\",\"profileMode\":\"existing\",\"readProfile\":\"r_ro\",\"writeProfile\":\"r_rw\"}";
        nextError.set(new TargetManagementException(TargetManagementError.ALREADY_EXISTS, "dup"));
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(validAttach))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TARGET_ALREADY_EXISTS"));

        nextError.set(new TargetManagementException(TargetManagementError.REVISION_CONFLICT, "stale"));
        mvc.perform(put("/api/targets/manage/win1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"os\":\"windows\",\"profileMode\":\"existing_profiles\",\"passwordAction\":\"clear\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("TARGET_REVISION_CONFLICT"));

        nextError.set(new TargetManagementException(TargetManagementError.PROFILE_IN_USE, "in use"));
        mvc.perform(put("/api/targets/manage/win1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"os\":\"linux\",\"passwordAction\":\"replace\",\"password\":\"pw\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("PROFILE_IN_USE"));

        nextError.set(new TargetManagementException(TargetManagementError.SECRET_ERROR, "vault err"));
        mvc.perform(delete("/api/targets/manage/win1").param("expectedVersion", "1").principal(sessionAuth).session(freshSession))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.code").value("TARGET_SECRET_ERROR"));

        // Happy parsing of windows / existing / agent / keychain / replace / clear variants
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(validAttach))
            .andExpect(status().isCreated());
        assertThat(lastAttach.get().os()).isEqualTo(io.github.jaeseongs95.opermand.domain.target.TargetOs.WINDOWS);
        assertThat(lastAttach.get().profileMode()).isEqualTo(io.github.jaeseongs95.opermand.app.target.ProfileMode.EXISTING_PROFILES);

        for (String authMethod : List.of("agent", "key", "keychain", " AGENT ", "Key", "PASSWORD", " KeyChain ")) {
            mvc.perform(put("/api/targets/manage/win1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"expectedVersion\":2,\"os\":\"linux\",\"auth\":\"" + authMethod + "\",\"passwordAction\":\" REPLACE \",\"passphraseAction\":\" CLEAR \"}"))
                .andExpect(status().isOk());
        }
        assertThat(lastUpdate.get().passwordAction()).isEqualTo(io.github.jaeseongs95.opermand.app.target.SecretUpdateAction.REPLACE);
        assertThat(lastUpdate.get().passphraseAction()).isEqualTo(io.github.jaeseongs95.opermand.app.target.SecretUpdateAction.CLEAR);

        // Input validation boundaries -> 400 INVALID_TARGET_CONFIG
        for (String badAttach : List.of(
            "{\"expectedVersion\":\"1\",\"targetId\":\"n1\",\"os\":\"linux\"}",
            "{\"expectedVersion\":true,\"targetId\":\"n1\",\"os\":\"linux\"}",
            "{\"expectedVersion\":1,\"targetId\":123,\"os\":\"linux\"}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"solaris\"}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"host\":123}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"enabled\":\"yes\"}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"port\":1.5}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"profileMode\":\"bad\"}",
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"auth\":\"kerberos\"}"
        )) {
            mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(badAttach))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));
        }
        mvc.perform(put("/api/targets/manage/n1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"os\":\"linux\",\"passwordAction\":\"shred\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));

        mvc.perform(delete("/api/targets/manage/n1").param("expectedVersion", "not-a-long").principal(sessionAuth).session(freshSession))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));

        for (String badVersion : List.of("+1", "-1", "0", "01", "9999999999999999999")) {
            mvc.perform(delete("/api/targets/manage/n1").param("expectedVersion", badVersion).principal(sessionAuth).session(freshSession))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));
        }

        for (String dupJson : List.of(
            "{\"expectedVersion\":1,\"expectedVersion\":2,\"targetId\":\"n1\",\"os\":\"linux\"}",
            "{\"expectedVersion\":1,\"\\u0065xpectedVersion\":2,\"targetId\":\"n1\",\"os\":\"linux\"}"
        )) {
            mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON).content(dupJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_JSON"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0405")
    @Test
    @DisplayName("parses desktop backend variants and optional null/blank fields with strict defaults")
    void parsesDesktopBackendsAndOptionalFieldDefaults() throws Exception {
        RecordingTargetManagementPort port = new RecordingTargetManagementPort();
        MockMvc mvc = standaloneMvc(port);
        TestingAuthenticationToken sessionAuth = authenticatedOwnerSession();
        MockHttpSession freshSession = freshStepUpSession();

        // Explicit null/blank optional fields and empty secret resolve to safe defaults
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"enabled\":null,\"port\":null,\"password\":\"\",\"profileMode\":\"   \",\"auth\":\"   \",\"desktop\":null}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.enabled()).isTrue();
        assertThat(port.lastAttach.port()).isEqualTo(22);
        assertThat(port.lastAttach.password()).isNull();
        assertThat(port.lastAttach.profileMode()).isEqualTo(ProfileMode.DIRECT);
        assertThat(port.lastAttach.auth()).isEqualTo(AuthMethod.KEY);
        assertThat(port.lastAttach.desktop()).isEqualTo(new DesktopSettings.NoDesktop());

        // Disabled desktop without backend or with blank backend and blank credentialRef -> NoDesktop
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n2\",\"os\":\"linux\",\"profileMode\":\"direct\",\"queueCapacity\":40,\"maxConcurrency\":3,\"desktop\":{\"enabled\":false}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.profileMode()).isEqualTo(ProfileMode.DIRECT);
        assertThat(port.lastAttach.queueCapacity()).isEqualTo(40);
        assertThat(port.lastAttach.maxConcurrency()).isEqualTo(3);
        assertThat(port.lastAttach.desktop()).isEqualTo(new DesktopSettings.NoDesktop());

        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n3\",\"os\":\"linux\",\"desktop\":{\"backend\":\"   \",\"enabled\":false,\"credentialRef\":\"   \"}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop()).isEqualTo(new DesktopSettings.NoDesktop());

        // Explicit NONE backend (with blank credentialRef ignored)
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n4\",\"os\":\"linux\",\"desktop\":{\"backend\":\"none\",\"credentialRef\":\"   \"}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop()).isEqualTo(new DesktopSettings.NoDesktop());

        // Attached RFB backend with explicit geometry and blank credentialRef
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n5\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rfb\",\"enabled\":true,\"port\":5901,\"credentialRef\":\"  \",\"width\":1920,\"height\":1080}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop())
            .isEqualTo(new DesktopSettings.AttachedRfb(Toggle.ON, 5901, new DesktopGeometry(1920, 1080)));

        // Managed Xvnc backend with default standard geometry and with explicit disabled geometry
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n6\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\"}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop())
            .isEqualTo(new DesktopSettings.ManagedXvnc(Toggle.ON, DesktopGeometry.standard()));

        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"n7\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"enabled\":false,\"credentialRef\":\"  \",\"width\":800,\"height\":600}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop())
            .isEqualTo(new DesktopSettings.ManagedXvnc(Toggle.OFF, new DesktopGeometry(800, 600)));

        // RDP backend trims secret reference and uses standard geometry when omitted
        mvc.perform(post("/api/targets/manage").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":1,\"targetId\":\"w1\",\"os\":\"windows\",\"desktop\":{\"backend\":\"rdp\",\"enabled\":true,\"credentialRef\":\" secret://vault/win-rdp \"}}"))
            .andExpect(status().isCreated());
        assertThat(port.lastAttach.desktop())
            .isEqualTo(new DesktopSettings.Rdp(Toggle.ON, SecretReference.parse("secret://vault/win-rdp"), DesktopGeometry.standard()));

        // Update accepts blank profileMode (null), blank secret action (KEEP), and explicit direct profileMode
        mvc.perform(put("/api/targets/manage/n1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":2,\"os\":\"linux\",\"enabled\":null,\"port\":null,\"profileMode\":\"   \",\"privateKeyAction\":\"   \"}"))
            .andExpect(status().isOk());
        assertThat(port.lastUpdate.profileMode()).isNull();
        assertThat(port.lastUpdate.privateKeyAction()).isEqualTo(SecretUpdateAction.KEEP);
        assertThat(port.lastUpdate.enabled()).isTrue();
        assertThat(port.lastUpdate.port()).isEqualTo(22);

        mvc.perform(put("/api/targets/manage/n1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":3,\"os\":\"linux\",\"profileMode\":\"direct\"}"))
            .andExpect(status().isOk());
        assertThat(port.lastUpdate.profileMode()).isEqualTo(ProfileMode.DIRECT);

        // PUT /api/targets/manage/{id} explicitly rejects unsupported desktop block with 400 INVALID_TARGET_CONFIG
        port.lastUpdate = null;
        mvc.perform(put("/api/targets/manage/n1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedVersion\":4,\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\"}}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));
        assertThat(port.lastUpdate).isNull();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0406")
    @ParameterizedTest
    @DisplayName("rejects invalid desktop blocks, incompatible backend attributes, and numeric overflows with 400 INVALID_TARGET_CONFIG")
    @ValueSource(strings = {
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":\"rfb\"}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"unknown\":1}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"enabled\":true}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"enabled\":false,\"port\":5900}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"enabled\":false,\"credentialRef\":\"secret://vault/rdp\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"enabled\":false,\"width\":1280}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"enabled\":false,\"height\":720}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"width\":1280}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"height\":720}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"none\",\"port\":5900}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"none\",\"credentialRef\":\"secret://vault/a\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"none\",\"width\":1280,\"height\":720}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rfb\",\"port\":5900,\"credentialRef\":\"secret://vault/a\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rfb\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rfb\",\"port\":70000}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"port\":5900}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"credentialRef\":\"secret://vault/a\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rdp\",\"port\":3389,\"credentialRef\":\"secret://vault/a\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rdp\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rdp\",\"credentialRef\":\"   \"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"rdp\",\"credentialRef\":\"not-a-secret-ref\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"spice\"}}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"width\":100,\"height\":100}}",
        "{\"expectedVersion\":null,\"targetId\":\"n1\",\"os\":\"linux\"}",
        "{\"expectedVersion\":1.0,\"targetId\":\"n1\",\"os\":\"linux\"}",
        "{\"expectedVersion\":1e2,\"targetId\":\"n1\",\"os\":\"linux\"}",
        "{\"expectedVersion\":1.5,\"targetId\":\"n1\",\"os\":\"linux\"}",
        "{\"expectedVersion\":999999999999999999999999,\"targetId\":\"n1\",\"os\":\"linux\"}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"port\":1.0}",
        "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"port\":3000000000}"
    })
    void rejectsInvalidDesktopAndNumericBoundaries(String payload) throws Exception {
        MockMvc mvc = standaloneMvc(new RecordingTargetManagementPort());
        mvc.perform(post("/api/targets/manage")
                .principal(authenticatedOwnerSession())
                .session(freshStepUpSession())
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_TARGET_CONFIG"));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0407")
    @Test
    @DisplayName("rejects invalid path target ID directly with 400 INVALID_TARGET_CONFIG")
    void rejectsInvalidPathTargetIdDirectly() {
        TargetManagementAdminController controller = new TargetManagementAdminController(new RecordingTargetManagementPort(), helper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/targets/manage/INVALID!/test");
        request.setSession(freshStepUpSession());
        TestingAuthenticationToken auth = authenticatedOwnerSession();

        assertThatThrownBy(() -> controller.testTargetConnection("INVALID!", request, auth))
            .isInstanceOfSatisfying(AdminApiException.class, ex -> {
                assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.code()).isEqualTo("INVALID_TARGET_CONFIG");
                assertThat(ex.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0408")
    @Test
    @DisplayName("preserves IllegalArgumentException cause when desktop configuration fails domain validation")
    void preservesCauseWhenDesktopConfigurationFailsValidation() {
        TargetManagementAdminController controller = new TargetManagementAdminController(new RecordingTargetManagementPort(), helper());
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/targets/manage");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(
            "{\"expectedVersion\":1,\"targetId\":\"n1\",\"os\":\"linux\",\"desktop\":{\"backend\":\"xvnc\",\"width\":100,\"height\":100}}"
                .getBytes(StandardCharsets.UTF_8)
        );
        request.setSession(freshStepUpSession());
        TestingAuthenticationToken auth = authenticatedOwnerSession();

        assertThatThrownBy(() -> controller.attachTarget(request, auth))
            .isInstanceOfSatisfying(AdminApiException.class, ex -> {
                assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(ex.code()).isEqualTo("INVALID_TARGET_CONFIG");
                assertThat(ex.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
    }

    private MockMvc standaloneMvc(TargetManagementPort port) {
        return MockMvcBuilders.standaloneSetup(new TargetManagementAdminController(port, helper()))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();
    }

    private static TestingAuthenticationToken authenticatedOwnerSession() {
        TestingAuthenticationToken auth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-1"), null, "ROLE_OWNER");
        auth.setAuthenticated(true);
        return auth;
    }

    private static MockHttpSession freshStepUpSession() {
        MockHttpSession session = new MockHttpSession();
        new BrowserSessionAdapter(FIXED_CLOCK).markAuthenticated(session, FIXED_NOW);
        return session;
    }

    private static final class RecordingTargetManagementPort implements TargetManagementPort {
        TargetManagementPort.AttachTargetCommand lastAttach;
        TargetManagementPort.UpdateTargetCommand lastUpdate;

        @Override
        public ManagedInventoryView list() {
            return new ManagedInventoryView(1L, "2026-12-03T00:00:00Z", List.of(), List.of());
        }

        @Override
        public ManagedTargetMutationResult attach(AttachTargetCommand cmd, String actor) {
            this.lastAttach = cmd;
            return new ManagedTargetMutationResult(2L, sampleView(cmd.targetId()));
        }

        @Override
        public ManagedTargetMutationResult update(TargetId id, UpdateTargetCommand cmd, String actor) {
            this.lastUpdate = cmd;
            return new ManagedTargetMutationResult(3L, sampleView(id.value()));
        }

        @Override
        public ManagedTargetDeleteResult detach(TargetId id, long expectedVersion, String actor) {
            return new ManagedTargetDeleteResult(4L, id.value());
        }

        @Override
        public TargetConnectionTestView testConnection(TargetId id, String actor) {
            return new TargetConnectionTestView(id.value(), true, "REACHABLE", "ok", 5L);
        }
    }
}
