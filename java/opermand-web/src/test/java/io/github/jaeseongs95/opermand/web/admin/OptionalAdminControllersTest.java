package io.github.jaeseongs95.opermand.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable;
import io.github.jaeseongs95.opermand.web.presentation.ResultPresenter;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Unit tests for optional conditional controllers ({@link DesktopAdminController}, {@link EnvironmentAdminController})
 * and {@link AdminExceptionHandler}'s {@code AdminApiException} translation.
 */
@VeridgerKind("INT")
class OptionalAdminControllersTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Digester digester = new Sha256Digester();

    @VeridgerCase("SSH_PORTAL-TC-INT-0401")
    @Test
    @DisplayName("DesktopAdminController derives ownerId server-side, rejects caller ownerId, and forwards actions")
    void desktopControllerValidatesAndForwards() throws Exception {
        AdminRequestHelper helper = minimalHelper();
        DesktopAdminPort stubPort = (action, _, derivedOwnerId) ->
            new DesktopAdminPort.DesktopActionView(action, "sess-1", 1L, "open", "default", "rev", 1000L, derivedOwnerId);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DesktopAdminController(stubPort, digester, helper))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        TestingAuthenticationToken auth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-1"), null, "ROLE_OWNER");
        auth.setAuthenticated(true);
        org.springframework.mock.web.MockHttpSession freshSession = new org.springframework.mock.web.MockHttpSession();
        new BrowserSessionAdapter(java.time.Clock.systemUTC()).markAuthenticated(freshSession, java.time.Instant.now());

        // Expired or missing step-up session is blocked with 403 OWNER_REAUTH_REQUIRED on open, input, and authenticate
        for (String protectedAction : List.of("open", "input", "authenticate")) {
            mvc.perform(post("/api/desktop/" + protectedAction)
                    .principal(auth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"target\":\"default\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        }

        // Read-only / close desktop endpoints do not require step-up
        for (String nonStepUpAction : List.of("status", "observe", "close")) {
            mvc.perform(post("/api/desktop/" + nonStepUpAction)
                    .principal(auth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"target\":\"default\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value(nonStepUpAction));
        }

        // Fresh step-up owner session allows open, input, and authenticate
        for (String protectedAction : List.of("open", "input", "authenticate")) {
            mvc.perform(post("/api/desktop/" + protectedAction)
                    .principal(auth)
                    .session(freshSession)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"target\":\"default\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value(protectedAction))
                .andExpect(jsonPath("$.detail").value("admin:" + digester.digestUtf8("owner-session:sub-1").hex()));
        }

        TestingAuthenticationToken tokenAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        tokenAuth.setAuthenticated(true);
        mvc.perform(post("/api/desktop/open")
                .principal(tokenAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"default\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail").value("admin:" + digester.digestUtf8("owner-token").hex()));

        TestingAuthenticationToken opAuth = new TestingAuthenticationToken(new AdminPrincipal.OperatorToken(), null, "ROLE_OWNER");
        opAuth.setAuthenticated(true);
        mvc.perform(post("/api/desktop/open")
                .principal(opAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"default\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail").value("admin:" + digester.digestUtf8("operator-token").hex()));

        TestingAuthenticationToken viewerAuth = new TestingAuthenticationToken(new AdminPrincipal.ViewerToken(), null, "ROLE_OWNER");
        viewerAuth.setAuthenticated(true);
        mvc.perform(post("/api/desktop/open")
                .principal(viewerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"default\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail").value("admin:" + digester.digestUtf8("viewer-token").hex()));

        var devAuth = new TestingAuthenticationToken(
            new AdminPrincipal.Device(new io.github.jaeseongs95.opermand.domain.device.DeviceTokenId("abcdefghijklmnopqrstuv"), "dev"),
            null,
            "ROLE_OWNER"
        );
        devAuth.setAuthenticated(true);
        mvc.perform(post("/api/desktop/open")
                .principal(devAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"target\":\"default\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.detail").value("admin:" + digester.digestUtf8("device:abcdefghijklmnopqrstuv").hex()));

        mvc.perform(post("/api/desktop/open")
                .principal(auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ownerId\":\"spoofed\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("DESKTOP_INVALID_INPUT"));

        mvc.perform(post("/api/desktop/status")
                .principal(auth)
                .contentType(MediaType.TEXT_PLAIN)
                .content("{}"))
            .andExpect(status().isUnsupportedMediaType())
            .andExpect(jsonPath("$.code").value("JSON_REQUIRED"));

        DesktopAdminController directController = new DesktopAdminController(stubPort, digester, helper);
        org.springframework.mock.web.MockHttpServletRequest badActionReq = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/desktop/unknown");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> directController.handleDesktop("unknown", badActionReq, auth))
            .isInstanceOfSatisfying(io.github.jaeseongs95.opermand.web.presentation.AdminApiException.class, ex -> {
                assertThat(ex.status()).isEqualTo(org.springframework.http.HttpStatus.BAD_REQUEST);
                assertThat(ex.code()).isEqualTo("DESKTOP_INVALID_INPUT");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0402")
    @Test
    @DisplayName("EnvironmentAdminController serves GET, save, and restart when EnvironmentEditorPort is present")
    void environmentControllerServesGetSaveRestart() throws Exception {
        AdminRequestHelper helper = minimalHelper();
        EnvironmentEditorPort stubEditor = new EnvironmentEditorPort() {
            @Override
            public EnvironmentStateView get() {
                return new EnvironmentStateView(true, "rev-1", List.of(new EnvironmentEntryView("BRIDGE_MCP_PORT", "39124", false, true, true)));
            }

            @Override
            public EnvironmentMutationView save(String rawJsonBody) {
                return new EnvironmentMutationView(true, false, "rev-2", "saved:" + rawJsonBody.length());
            }

            @Override
            public EnvironmentMutationView restart(String rawJsonBody) {
                return new EnvironmentMutationView(true, true, "rev-3", "restarting");
            }
        };
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new EnvironmentAdminController(stubEditor, helper))
            .setControllerAdvice(new AdminExceptionHandler(new ResultPresenter(new HttpStatusTable())))
            .build();

        mvc.perform(get("/api/environment"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revision").value("rev-1"));

        TestingAuthenticationToken ownerToken = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        ownerToken.setAuthenticated(true);
        TestingAuthenticationToken staleOwnerSession = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-stale"), null, "ROLE_OWNER");
        staleOwnerSession.setAuthenticated(true);

        mvc.perform(post("/api/environment")
                .principal(staleOwnerSession)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"values\":{}}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        mvc.perform(post("/api/environment/restart")
                .principal(staleOwnerSession)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"values\":{}}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));

        mvc.perform(post("/api/environment")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":\"rev-1\",\"acknowledged\":true,\"changes\":{\"BRIDGE_DISPLAY_NAME\":\"Updated\"}}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.saved").value(true))
            .andExpect(jsonPath("$.restartRequested").value(false));

        // Static OwnerToken cannot mutate OAuth keys through /api/environment (must use interactive OwnerSession)
        mvc.perform(post("/api/environment")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":\"rev-1\",\"acknowledged\":true,\"changes\":{\"BRIDGE_OAUTH_DCR_ENABLED\":\"true\"}}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(post("/api/environment")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expectedRevision\":\"rev-1\",\"acknowledged\":true,\"changes\":{\"BRIDGE_ADMIN_OAUTH_ENABLED\":\"true\"}}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(post("/api/environment")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not-valid-json"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_JSON"));

        mvc.perform(post("/api/environment")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"values\":{}}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.saved").value(true))
            .andExpect(jsonPath("$.restartRequested").value(false));

        mvc.perform(post("/api/environment/restart")
                .principal(ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"values\":{}}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.restartRequested").value(true));
    }

    private AdminRequestHelper minimalHelper() {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, null, "https://admin.opermand.test", "", "", null, "", null, "", "", false
        );
        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(java.time.Clock.systemUTC());
        DeviceTokenService noopDevices = new DeviceTokenService(
            new io.github.jaeseongs95.opermand.app.device.DeviceTokenStore() {
                @Override
                public void insert(io.github.jaeseongs95.opermand.domain.device.DeviceToken token) {
                }

                @Override
                public java.util.Optional<io.github.jaeseongs95.opermand.domain.device.DeviceToken> findById(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id) {
                    return java.util.Optional.empty();
                }

                @Override
                public List<io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary> listAll() {
                    return List.of();
                }

                @Override
                public boolean appendRevocationIfAbsent(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id, java.time.Instant revokedAt, String revokedBy) {
                    return false;
                }
            },
            _ -> { },
            digester,
            java.time.Clock.systemUTC(),
            new java.security.SecureRandom()
        );
        ConfiguredTargets targets = List::of;
        TargetSource source = TargetLookup.NotRegistered::new;
        return new AdminRequestHelper(mapper, noopDevices, sessionAdapter, settings, targets, source);
    }
}
