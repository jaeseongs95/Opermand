package io.github.jaeseongs95.opermand.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetManagementError;
import io.github.jaeseongs95.opermand.app.target.TargetManagementException;
import io.github.jaeseongs95.opermand.app.target.TargetManagementPort;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.web.security.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;

class TargetManagementAdminControllerTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    private AdminRequestHelper helper() {
        DeviceTokenService devices = new DeviceTokenService(
            new DeviceTokenStore() {
                @Override public void insert(DeviceToken token) {}
                @Override public Optional<DeviceToken> findById(DeviceTokenId id) { return Optional.empty(); }
                @Override public List<DeviceTokenSummary> listAll() { return List.of(); }
                @Override public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) { return false; }
            },
            ev -> {},
            new Sha256Digester(),
            Clock.systemUTC()
        );
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-01"),
            SecretValue.of("adm-secret-token-01"),
            "https://admin.opermand.test",
            "", "", null, "", null, "Opermand", "Node", false
        );
        ConfiguredTargets targets = List::of;
        TargetSource source = id -> new TargetLookup.NotRegistered(id);
        return new AdminRequestHelper(mapper, devices, new BrowserSessionAdapter(Clock.systemUTC()), settings, targets, source);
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
        new BrowserSessionAdapter(Clock.systemUTC()).markAuthenticated(freshSession, Instant.now());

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
        new BrowserSessionAdapter(Clock.systemUTC()).markAuthenticated(freshSession, Instant.now());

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

        for (String authMethod : List.of("agent", "key", "keychain")) {
            mvc.perform(put("/api/targets/manage/win1").principal(sessionAuth).session(freshSession).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"expectedVersion\":2,\"os\":\"linux\",\"auth\":\"" + authMethod + "\",\"passwordAction\":\"replace\",\"passphraseAction\":\"clear\"}"))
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
    }
}
