package io.github.jaeseongs95.opermand.web.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.Cookie;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyBootstrapService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthSigningKeyStore;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyState;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.web.admin.AdminRequestHelper;
import io.github.jaeseongs95.opermand.web.admin.oauth.OAuthAdminController;
import io.github.jaeseongs95.opermand.web.admin.oauth.OAuthAuthorizeController;
import io.github.jaeseongs95.opermand.web.mcp.oauth.OAuthMetadataController;
import io.github.jaeseongs95.opermand.web.mcp.oauth.OAuthTokenController;
import io.github.jaeseongs95.opermand.web.presentation.AdminExceptionHandler;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BearerTokenAuthenticationProvider;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.OAuthHandoffCookie;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class OAuthControllersMockMvcTest {

    private static final String PUBLIC_URL = "https://mcp.example/mcp";
    private static final String AUTH_URL = "https://admin.example/oauth/authorize";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"), ZoneOffset.UTC);

    private final JsonMapper jsonMapper = JsonMapper.shared();
    private OAuthServerSettings settings;
    private OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private OAuthServerSettings.KeyRingHolder keyRingHolder;
    private InMemoryOAuthRepository repo;
    private InMemoryKeyStore keyStore;
    private WebSecuritySettings webSecuritySettings;
    private AdminRequestHelper adminHelper;
    private BrowserSessionAdapter sessionAdapter;
    private AtomicReference<OAuthRuntimePolicy> persistedPolicy;
    private AtomicReference<OAuthServerSettings.Snapshot> persistedControl;
    private List<io.github.jaeseongs95.opermand.app.audit.AuditEvent> auditEvents;
    private MockMvc mockMvc;
    private OAuthTokenController tokenController;
    private MockHttpSession ownerSession;
    private Authentication ownerAuth;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        settings = new OAuthServerSettings(true, true, PUBLIC_URL, AUTH_URL, PUBLIC_URL, tempDir.resolve("keys"));
        OAuthRuntimePolicy d = OAuthRuntimePolicy.defaults();
        policyHolder = new OAuthServerSettings.RuntimePolicyHolder(new OAuthRuntimePolicy(
            d.accessTokenTtl(), d.refreshTokenTtl(), d.authCodeTtl(), d.handoffTtl(),
            true, d.dcrMaxClients(), d.pruneRetention()
        ));
        keyRingHolder = new OAuthServerSettings.KeyRingHolder();
        repo = new InMemoryOAuthRepository();
        keyStore = new InMemoryKeyStore();
        OAuthUriPolicy uriPolicy = new OAuthUriPolicy();
        OAuthServerRuntime runtime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, uriPolicy, FIXED_CLOCK, new SecureRandom());
        PlatformTransactionManager tx = new NoopTxManager();
        auditEvents = new java.util.ArrayList<>();
        AuditLog auditLog = auditEvents::add;
        persistedPolicy = new AtomicReference<>();
        persistedControl = new AtomicReference<>();

        OAuthKeyBootstrapService bootstrap = new OAuthKeyBootstrapService(settings, keyStore, repo, keyRingHolder, tx, FIXED_CLOCK, new SecureRandom());
        bootstrap.run();

        OAuthKeyAdminService keyAdminService = new OAuthKeyAdminService(settings, keyStore, repo, bootstrap, auditLog, tx, FIXED_CLOCK);
        OAuthConsentService consentService = new OAuthConsentService(runtime, repo, auditLog, tx);
        OAuthTokenService tokenService = new OAuthTokenService(runtime, repo, new OAuthAccessTokenCodec(jsonMapper), auditLog, tx);
        OAuthAdminService adminService = new OAuthAdminService(runtime, repo, singleProvider(p -> {
            persistedPolicy.set(p);
            return true;
        }), auditLog, tx);

        webSecuritySettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN,
            SecretValue.of("mcp-secret-token-012345"),
            SecretValue.of("admin-secret-token-012345"),
            "https://admin.example",
            "", "", null, "", null,
            "Opermand", "Target", false, false, false,
            null, null, Duration.ofSeconds(900),
            Map.of(),
            Duration.ofSeconds(1800), Duration.ofSeconds(86400)
        );
        sessionAdapter = new BrowserSessionAdapter(FIXED_CLOCK, webSecuritySettings, null);
        DeviceTokenService deviceTokens = new DeviceTokenService(
            new io.github.jaeseongs95.opermand.app.device.DeviceTokenStore() {
                @Override public void insert(io.github.jaeseongs95.opermand.domain.device.DeviceToken token) {}
                @Override public Optional<io.github.jaeseongs95.opermand.domain.device.DeviceToken> findById(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id) { return Optional.empty(); }
                @Override public List<io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary> listAll() { return List.of(); }
                @Override public boolean appendRevocationIfAbsent(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id, Instant revokedAt, String revokedBy) { return false; }
            },
            auditLog,
            new io.github.jaeseongs95.opermand.domain.id.Sha256Digester(),
            FIXED_CLOCK,
            new java.security.SecureRandom()
        );
        ConfiguredTargets configuredTargets = List::of;
        TargetSource targetSource = io.github.jaeseongs95.opermand.domain.target.TargetLookup.NotRegistered::new;
        adminHelper = new AdminRequestHelper(
            jsonMapper, deviceTokens, sessionAdapter, webSecuritySettings, configuredTargets, targetSource
        );
        AdminRequestHelper helper = adminHelper;

        OAuthMetadataController metadataController = new OAuthMetadataController(settings, policyHolder, keyRingHolder, uriPolicy);
        tokenController = new OAuthTokenController(
            tokenService, webSecuritySettings, new LoginThrottle(FIXED_CLOCK), new OAuthDcrRateLimiter(FIXED_CLOCK, 50, 60)
        );
        OAuthAuthorizeController authorizeController = new OAuthAuthorizeController(
            settings, consentService, webSecuritySettings, new OAuthDcrRateLimiter(FIXED_CLOCK, 50, 60)
        );
        OAuthAdminController adminController = new OAuthAdminController(
            settings, policyHolder, consentService, adminService, keyAdminService, helper, webSecuritySettings
        );

        io.github.jaeseongs95.opermand.app.oauth.OAuthControlService controlService = new io.github.jaeseongs95.opermand.app.oauth.OAuthControlService(
            runtime, repo, bootstrap,
            new io.github.jaeseongs95.opermand.app.oauth.OAuthPruneService(repo, settings, keyStore, bootstrap, tx, FIXED_CLOCK),
            singleProvider(persistedControl::set),
            auditLog, tx
        );
        io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController controlController =
            new io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController(controlService, helper);

        mockMvc = MockMvcBuilders.standaloneSetup(metadataController, tokenController, authorizeController, adminController, controlController)
            .setControllerAdvice(new AdminExceptionHandler(new io.github.jaeseongs95.opermand.web.presentation.ResultPresenter(new io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable())))
            .build();

        ownerSession = new MockHttpSession();
        sessionAdapter.markAuthenticated(ownerSession, FIXED_CLOCK.instant());
        ownerAuth = UsernamePasswordAuthenticationToken.authenticated(
            new AdminPrincipal.OwnerSession("owner"),
            null,
            List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0303")
    @Test
    void metadataEndpointsReturnPrmAsmAndJwksWithSnakeCaseWireNames() throws Exception {
        mockMvc.perform(get("/.well-known/oauth-protected-resource"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.resource").value(PUBLIC_URL))
            .andExpect(jsonPath("$.authorization_servers[0]").value("https://mcp.example"))
            .andExpect(jsonPath("$.bearer_methods_supported[0]").value("header"));

        mockMvc.perform(get("/.well-known/oauth-authorization-server"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.issuer").value("https://mcp.example"))
            .andExpect(jsonPath("$.authorization_endpoint").value(AUTH_URL))
            .andExpect(jsonPath("$.token_endpoint").value("https://mcp.example/oauth/token"))
            .andExpect(jsonPath("$.revocation_endpoint").value("https://mcp.example/oauth/revoke"))
            .andExpect(jsonPath("$.registration_endpoint").value("https://mcp.example/oauth/register"))
            .andExpect(jsonPath("$.code_challenge_methods_supported[0]").value("S256"));

        // When DCR is disabled, registration_endpoint must be omitted
        OAuthRuntimePolicy cur = policyHolder.current();
        policyHolder.update(new OAuthRuntimePolicy(
            cur.accessTokenTtl(), cur.refreshTokenTtl(), cur.authCodeTtl(), cur.handoffTtl(),
            false, cur.dcrMaxClients(), cur.pruneRetention()
        ));
        mockMvc.perform(get("/.well-known/oauth-authorization-server"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.registration_endpoint").doesNotExist());

        mockMvc.perform(get("/.well-known/jwks.json"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.keys[0].kty").value("OKP"))
            .andExpect(jsonPath("$.keys[0].crv").value("Ed25519"))
            .andExpect(jsonPath("$.keys[0].alg").value("EdDSA"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0304")
    @Test
    void endToEndAuthorizeConsentTokenRefreshAndRevokeOverMockMvc() throws Exception {
        // 1. Register a confidential client via Admin API
        MvcResult createRes = mockMvc.perform(post("/api/oauth/clients")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"clientName":"CLI Client","redirectUris":["http://127.0.0.1/cb"],"tokenEndpointAuthMethod":"client_secret_basic"}
                    """))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.client.clientName").value("CLI Client"))
            .andExpect(jsonPath("$.clientSecret").isNotEmpty())
            .andReturn();

        JsonNode createdJson = jsonMapper.readTree(createRes.getResponse().getContentAsString());
        String clientId = createdJson.path("client").path("clientId").asString();
        String clientSecret = createdJson.path("clientSecret").asString();

        // 2. Authorize with invalid or duplicate params returns 400 HTML + CSP none
        mockMvc.perform(get("/oauth/authorize").param("client_id", "unknown"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))
            .andExpect(content().string(containsString("Authorization Request Rejected")));
        mockMvc.perform(get("/oauth/authorize").param("client_id", clientId).param("client_id", "other"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))
            .andExpect(content().string(containsString("invalid_request")));
        for (String badRawQuery : List.of("client_id=bad%GG", "client_id=a%00b", "state=x%0D%0Ay", "client_id=%u0041")) {
            mockMvc.perform(get("/oauth/authorize")
                    .with(req -> {
                        req.setQueryString(badRawQuery);
                        return req;
                    }))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))
                .andExpect(content().string(containsString("invalid_request")));
        }

        // 3. Valid authorize redirects to /login when unauthenticated, /oauth when authenticated
        String verifier = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String challenge = pkceS256(verifier);

        mockMvc.perform(get("/oauth/authorize")
                .param("client_id", clientId)
                .param("redirect_uri", "http://127.0.0.1/cb")
                .param("response_type", "code")
                .param("code_challenge", challenge)
                .param("code_challenge_method", "S256")
                .param("resource", PUBLIC_URL)
                .param("scope", "mcp:tools offline_access")
                .param("state", "st-1"))
            .andExpect(status().isFound())
            .andExpect(header().string(HttpHeaders.LOCATION, "/login"));

        MvcResult authRes = mockMvc.perform(get("/oauth/authorize")
                .principal(ownerAuth)
                .param("client_id", clientId)
                .param("redirect_uri", "http://127.0.0.1/cb")
                .param("response_type", "code")
                .param("code_challenge", challenge)
                .param("code_challenge_method", "S256")
                .param("resource", PUBLIC_URL)
                .param("scope", "mcp:tools offline_access")
                .param("state", "st-2"))
            .andExpect(status().isFound())
            .andExpect(header().string(HttpHeaders.LOCATION, "/oauth"))
            .andReturn();

        String setCookieHeader = authRes.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookieHeader).isNotNull();
        String rawHandoff = extractHostHandoffCookie(setCookieHeader);
        Cookie handoffCookie = new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, rawHandoff);

        // 4. Current consent view shows pending summary, including the consentId the decision must echo
        // An insecure loopback cookie on HTTPS adminOrigin or duplicate __Host- cookies must NOT expose consent
        mockMvc.perform(get("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(new Cookie(OAuthHandoffCookie.LOOPBACK_COOKIE_NAME, rawHandoff)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(false));

        mockMvc.perform(get("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie, new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "duplicate-handoff")))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(false));

        MvcResult consentView = mockMvc.perform(get("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(true))
            .andExpect(jsonPath("$.clientId").value(clientId))
            .andExpect(jsonPath("$.consentId").isNotEmpty())
            .andReturn();
        String consentId = jsonMapper.readTree(consentView.getResponse().getContentAsString()).path("consentId").asString();

        // 4b. A decision without consentId, or bound to another consent, is refused without consuming the handoff
        mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"ownerId\":\"oauth:alice\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        MvcResult changedConsent = mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"consentId\":\"another-consent\",\"ownerId\":\"oauth:alice\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OAUTH_CONSENT_CHANGED"))
            .andReturn();
        assertThat(changedConsent.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
            .noneMatch(h -> h.contains("Max-Age=0"));

        // 5. Recoverable INVALID_REQUEST (bad ownerId format) must NOT clear handoff cookie
        MvcResult badConsent = mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"consentId\":\"" + consentId + "\",\"ownerId\":\"bad owner id with spaces\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_REQUEST"))
            .andReturn();
        assertThat(badConsent.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
            .noneMatch(h -> h.contains("Max-Age=0"));

        // 6. Retry consent approval with valid ownerId succeeds and clears handoff cookie
        MvcResult approveRes = mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"approve\",\"consentId\":\"" + consentId + "\",\"ownerId\":\"oauth:alice\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.redirectUrl").isNotEmpty())
            .andReturn();
        assertThat(approveRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
            .anyMatch(h -> h.contains("Max-Age=0"));
        assertThat(auditEvents)
            .extracting(io.github.jaeseongs95.opermand.app.audit.AuditEvent::action)
            .contains(io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_CONSENT_APPROVED);

        String redirectUrl = jsonMapper.readTree(approveRes.getResponse().getContentAsString()).path("redirectUrl").asString();
        String code = extractCodeQueryParam(redirectUrl);

        // 7. Dual client auth (Basic + form client_secret) is rejected with 401 invalid_client
        String basicAuth = "Basic " + Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/oauth/token")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code")
                .param("code", code)
                .param("redirect_uri", "http://127.0.0.1/cb")
                .param("code_verifier", verifier)
                .param("client_secret", clientSecret))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // 7b. URL query-string parameters on /oauth/token and /oauth/revoke must be rejected with 400 invalid_request
        mockMvc.perform(post("/oauth/token?grant_type=authorization_code&client_id=" + clientId + "&code=" + code + "&code_verifier=" + verifier)
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_request"))
            .andExpect(jsonPath("$.access_token").doesNotExist());

        mockMvc.perform(post("/oauth/revoke?token=dummy")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_request"));

        // 7c. Duplicate form parameters on /oauth/token and /oauth/revoke and duplicate Authorization headers must be rejected
        mockMvc.perform(post("/oauth/token")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code")
                .param("grant_type", "refresh_token")
                .param("code", code)
                .param("redirect_uri", "http://127.0.0.1/cb")
                .param("code_verifier", verifier)
                .param("resource", PUBLIC_URL))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_request"))
            .andExpect(jsonPath("$.access_token").doesNotExist());

        mockMvc.perform(post("/oauth/revoke")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", "t1")
                .param("token", "t2"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_request"));

        mockMvc.perform(post("/oauth/token")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code")
                .param("code", code))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // 8. Valid token exchange with Basic auth returns access + refresh token
        MvcResult tokRes = mockMvc.perform(post("/oauth/token")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code")
                .param("code", code)
                .param("redirect_uri", "http://127.0.0.1/cb")
                .param("code_verifier", verifier)
                .param("resource", PUBLIC_URL))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.token_type").value("Bearer"))
            .andExpect(jsonPath("$.access_token").isNotEmpty())
            .andExpect(jsonPath("$.refresh_token").isNotEmpty())
            .andReturn();
        String refreshToken = jsonMapper.readTree(tokRes.getResponse().getContentAsString()).path("refresh_token").asString();

        // 8b. GET /api/oauth/connections lists active connection & DELETE revokes it (+ invalid id -> 400)
        MvcResult connRes = mockMvc.perform(get("/api/oauth/connections")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connections[0].clientId").value(clientId))
            .andReturn();
        String familyId = jsonMapper.readTree(connRes.getResponse().getContentAsString())
            .path("connections").get(0).path("familyId").asString();

        mockMvc.perform(post("/api/oauth/connections/bad-family-id/revoke")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        mockMvc.perform(post("/api/oauth/connections/" + familyId + "/revoke")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk());

        // 8c. Malformed Basic Authorization headers on /oauth/token -> 401 invalid_client
        // Use a dedicated source address so these 4 auth-failure probes do not share the throttle bucket with step 9.
        for (String badAuth : List.of(
            "Basic !!!not-base64!!!",
            "Basic " + Base64.getEncoder().encodeToString("nocolon".getBytes(StandardCharsets.UTF_8)),
            "Basic " + Base64.getEncoder().encodeToString(":secret".getBytes(StandardCharsets.UTF_8)),
            "Basic " + Base64.getEncoder().encodeToString(new byte[] {(byte) 0xFF, ':', 's'})
        )) {
            mockMvc.perform(post("/oauth/token")
                    .with(req -> {
                        req.setRemoteAddr("198.51.100.8");
                        return req;
                    })
                    .header(HttpHeaders.AUTHORIZATION, badAuth)
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("grant_type", "authorization_code")
                    .param("code", "dummy"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("invalid_client"));
        }

        // Non-canonical Base64 padding bits in Basic auth must be rejected with 401 invalid_client
        // even though Base64.getDecoder() decodes them to the exact registered credentials.
        String padClientId = "oc_pad_client_1";
        String padSecret = "pad-secret-1";
        repo.insertClient(new ClientRow(
            new OAuthClientId(padClientId),
            io.github.jaeseongs95.opermand.app.oauth.OAuthTokens.sha256Hex(padSecret),
            "PadTest",
            List.of("http://127.0.0.1/cb-pad"),
            io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.MANUAL,
            io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod.CLIENT_SECRET_BASIC,
            FIXED_CLOCK.instant(),
            "owner",
            null,
            null,
            null
        ));
        String rawPadCreds = padClientId + ":" + padSecret;
        String canonicalB64 = Base64.getEncoder().encodeToString(rawPadCreds.getBytes(StandardCharsets.UTF_8));
        assertThat(canonicalB64).endsWith("==");
        String b64Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        int padIdx = canonicalB64.length() - 3;
        String nonCanonicalB64 = canonicalB64.substring(0, padIdx)
            + b64Alphabet.charAt(b64Alphabet.indexOf(canonicalB64.charAt(padIdx)) ^ 1)
            + "==";
        assertThat(Base64.getDecoder().decode(nonCanonicalB64))
            .isEqualTo(rawPadCreds.getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/oauth/token")
                .with(req -> {
                    req.setRemoteAddr("198.51.100.9");
                    return req;
                })
                .header(HttpHeaders.AUTHORIZATION, "Basic " + canonicalB64)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "client_credentials"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("unsupported_grant_type"));
        mockMvc.perform(post("/oauth/token")
                .with(req -> {
                    req.setRemoteAddr("198.51.100.9");
                    return req;
                })
                .header(HttpHeaders.AUTHORIZATION, "Basic " + nonCanonicalB64)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "client_credentials"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // 8d. Invalid consent decision string returns 400
        mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"invalid_choice\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // 9. Unauthenticated revoke is rejected with 401 invalid_client
        mockMvc.perform(post("/oauth/revoke")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", refreshToken))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // 10. Authenticated revoke returns 200 (including malformed JSON-null JWT token per RFC 7009)
        mockMvc.perform(post("/oauth/revoke")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", refreshToken))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"));

        mockMvc.perform(post("/oauth/revoke")
                .header(HttpHeaders.AUTHORIZATION, basicAuth)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", "bnVsbA.bnVsbA.AAAA"))
            .andExpect(status().isOk());

        // 10b. Malformed DCR bodies & malformed Basic auth on /oauth/revoke
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not-valid-json"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Bad\",\"redirect_uris\":\"not-an-array\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"First\",\"client_name\":\"Second\",\"redirect_uris\":[\"http://127.0.0.1/dcr\"],\"token_endpoint_auth_method\":\"none\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Bad\",\"redirect_uris\":[]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_redirect_uri"));

        mockMvc.perform(post("/oauth/revoke")
                .header(HttpHeaders.AUTHORIZATION, "Basic !!!bad!!!")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", refreshToken))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // 11. DCR registration works over HTTP and returns error_description when redirect host is disallowed
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"client_name":"Unlisted Host Client","redirect_uris":["https://unlisted.example/cb"],"token_endpoint_auth_method":"none"}
                    """))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_redirect_uri"))
            .andExpect(jsonPath("$.error_description").isNotEmpty());

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"client_name":"Dynamic MCP","redirect_uris":["http://127.0.0.1/dcr"],"token_endpoint_auth_method":"none"}
                    """))
            .andExpect(status().isCreated())
            .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
            .andExpect(jsonPath("$.client_id").isNotEmpty())
            .andExpect(jsonPath("$.token_endpoint_auth_method").value("none"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0305")
    @Test
    void controlEndpointsSwitchModeLockUrlsRequireStepUpAndMapRefusals() throws Exception {
        mockMvc.perform(get("/api/oauth/control").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("ON"))
            .andExpect(jsonPath("$.forceOff").value(false))
            .andExpect(jsonPath("$.urlsEditable").value(false))
            .andExpect(jsonPath("$.persistenceAvailable").value(true))
            .andExpect(jsonPath("$.capacity.pendingConsentLimit").value(256))
            .andExpect(jsonPath("$.capacity.pendingConsentPerClientLimit").value(16));
        mockMvc.perform(get("/api/oauth/control?x=1").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        MockHttpSession staleSession = new MockHttpSession();
        sessionAdapter.markAuthenticated(staleSession, FIXED_CLOCK.instant().minusSeconds(1000));
        mockMvc.perform(put("/api/oauth/control/mode").session(staleSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"OFF\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        assertThat(settings.mode()).isEqualTo(io.github.jaeseongs95.opermand.app.oauth.OAuthOperatingMode.ON);

        for (String bad : List.of("{\"mode\":\"MIXED\"}", "{\"mode\":\"on\"}", "{\"mode\":1}", "{\"mode\":\"OFF\",\"x\":1}", "{}")) {
            mockMvc.perform(put("/api/oauth/control/mode").session(ownerSession).principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON).content(bad))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp2.example/mcp\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"https://mcp2.example/mcp\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OAUTH_URLS_LOCKED"));

        mockMvc.perform(put("/api/oauth/control/mode").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"PAUSED\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.changed").value(true))
            .andExpect(jsonPath("$.persistedToEnv").value(true))
            .andExpect(jsonPath("$.control.mode").value("PAUSED"));
        assertThat(persistedControl.get().paused()).isTrue();

        // Revoking/invalidating the session during body reading must fail closed after body read without mutating state.
        MockHttpSession revokedMidRead = new MockHttpSession();
        sessionAdapter.markAuthenticated(revokedMidRead, FIXED_CLOCK.instant());
        mockMvc.perform(put("/api/oauth/control/mode").session(revokedMidRead).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"OFF\"}")
                .with(req -> {
                    MockHttpServletRequest wrapped = new MockHttpServletRequest(req.getServletContext(), req.getMethod(), req.getRequestURI()) {
                        private boolean invalidated;

                        @Override
                        public ServletInputStream getInputStream() {
                            if (!invalidated) {
                                invalidated = true;
                                revokedMidRead.invalidate();
                            }
                            return super.getInputStream();
                        }
                    };
                    wrapped.setSession(revokedMidRead);
                    wrapped.setUserPrincipal(req.getUserPrincipal());
                    wrapped.setContentType(req.getContentType());
                    wrapped.setContent("{\"mode\":\"OFF\"}".getBytes(StandardCharsets.UTF_8));
                    wrapped.setServletPath(req.getServletPath());
                    return wrapped;
                }))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        assertThat(settings.mode()).isEqualTo(io.github.jaeseongs95.opermand.app.oauth.OAuthOperatingMode.PAUSED);

        mockMvc.perform(put("/api/oauth/control/mode").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"OFF\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.control.mode").value("OFF"))
            .andExpect(jsonPath("$.control.urlsEditable").value(true));
        mockMvc.perform(get("/api/oauth/clients").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OAUTH_DISABLED"));
        mockMvc.perform(get("/api/oauth/control").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mode").value("OFF"));

        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"http://evil.example/mcp\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"" + PUBLIC_URL + "\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_URL"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://x.example/" + "a".repeat(1000) + "\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_URL"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp2.example/mcp\\u200B\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_URL"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"\\thttps://mcp2.example/mcp\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_URL"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp2.example/mcp\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"https://mcp2.example/mcp\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.control.publicUrl").value("https://mcp2.example/mcp"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"https://mcp2.example/mcp\"}"))
            .andExpect(status().isOk());
        mockMvc.perform(put("/api/oauth/control/mode").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"ON\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_URL"));
        mockMvc.perform(put("/api/oauth/control/urls").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp2.example/mcp\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"https://mcp2.example/mcp\"}"))
            .andExpect(status().isOk());
        mockMvc.perform(put("/api/oauth/control/mode").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"ON\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.control.mode").value("ON"));

        mockMvc.perform(post("/api/oauth/control/revoke-all").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"   \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/control/revoke-all").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/control/revoke-all").session(ownerSession).principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"suspected leak\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revokedConnections").value(0));
        mockMvc.perform(post("/api/oauth/control/pending-consents/clear").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.clearedConsents").value(0));
        mockMvc.perform(post("/api/oauth/control/dcr-clients/cleanup").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revokedClients").value(0));
        assertThat(auditEvents).extracting(io.github.jaeseongs95.opermand.app.audit.AuditEvent::action).contains(
            io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_STATE_CHANGED,
            io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_ALL_GRANTS_REVOKED,
            io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_PENDING_CONSENTS_CLEARED,
            io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_UNUSED_DCR_CLEANED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0306")
    @Test
    void adminPolicyValidationClientsConnectionsAndKeysEndpoints() throws Exception {
        // Policy GET
        mockMvc.perform(get("/api/oauth/policy")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.dcrEnabled").value(true));

        // Integer overflow and non-integral values for policy numeric fields must return 400 (never 500 or silent truncation)
        for (String badPolicyNumeric : List.of(
            "{\"dcrMaxClients\":4294967306}",
            "{\"accessTokenTtlSeconds\":18446744073709551617}",
            "{\"accessTokenTtlSeconds\":-18446744073709551617}",
            "{\"refreshTokenTtlSeconds\":9223372036854775808}",
            "{\"authCodeTtlSeconds\":1.5}",
            "{\"handoffTtlSeconds\":1e30}"
        )) {
            mockMvc.perform(put("/api/oauth/policy")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badPolicyNumeric))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        // Valid policy update delegates to service & persists
        mockMvc.perform(put("/api/oauth/policy")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"accessTokenTtlSeconds":600,"dcrMaxClients":25,"dcrEnabled":false}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.accessTokenTtlSeconds").value(600))
            .andExpect(jsonPath("$.dcrMaxClients").value(25))
            .andExpect(jsonPath("$.persistedToEnv").value(true));
        assertThat(persistedPolicy.get()).isNotNull();
        assertThat(persistedPolicy.get().dcrMaxClients()).isEqualTo(25);

        // DCR redirect host allowlist round-trips through the policy API
        mockMvc.perform(put("/api/oauth/policy")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"dcrRedirectHosts\":[\"App.Example.com\",\"client.example.org\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.dcrRedirectHosts[0]").value("app.example.com"))
            .andExpect(jsonPath("$.dcrRedirectHosts[1]").value("client.example.org"));
        assertThat(persistedPolicy.get().dcrRedirectHosts()).containsExactly("app.example.com", "client.example.org");
        for (String badHosts : List.of(
            "{\"dcrRedirectHosts\":\"not-array\"}",
            "{\"dcrRedirectHosts\":[\"bad host!\"]}",
            "{\"dcrRedirectHosts\":[42]}",
            "{\"dcrRedirectHosts\":[\"a.example,b.example\"]}",
            "{\"dcrRedirectHosts\":[\"\"]}",
            "{\"dcrRedirectHosts\":[\" \"]}",
            "{\"dcrRedirectHosts\":[\" a.example \"]}",
            "{\"dcrRedirectHosts\":[\"a.example\\tb.example\"]}"
        )) {
            mockMvc.perform(put("/api/oauth/policy")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badHosts))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }
        mockMvc.perform(put("/api/oauth/policy")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"dcrRedirectHosts\":[]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.dcrRedirectHosts").isEmpty());

        // Clients list, update, revoke
        MvcResult created = mockMvc.perform(post("/api/oauth/clients")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"clientName":"Manual A","redirectUris":["http://127.0.0.1/a"]}
                    """))
            .andExpect(status().isCreated())
            .andReturn();
        String clientId = jsonMapper.readTree(created.getResponse().getContentAsString()).path("client").path("clientId").asString();

        mockMvc.perform(get("/api/oauth/clients").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.clients[0].clientId").value(clientId));

        mockMvc.perform(put("/api/oauth/clients/" + clientId)
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"clientName":"Manual A Renamed","redirectUris":["http://127.0.0.1/b"]}
                    """))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.clientName").value("Manual A Renamed"));

        mockMvc.perform(post("/api/oauth/clients/" + clientId + "/revoke")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.revoked").value(true));

        // Connections list
        mockMvc.perform(get("/api/oauth/connections").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connections").isArray());

        // Keys list, retire, force-retire
        MvcResult keysRes = mockMvc.perform(get("/api/oauth/keys").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.keys[0].state").value("ACTIVE"))
            .andReturn();
        String activeKeyId = jsonMapper.readTree(keysRes.getResponse().getContentAsString()).path("keys").get(0).path("keyId").asString();

        mockMvc.perform(post("/api/oauth/keys/" + activeKeyId + "/retire")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("VERIFY_ONLY"));

        mockMvc.perform(post("/api/oauth/keys/" + activeKeyId + "/force-retire")
                .session(ownerSession)
                .principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("RETIRED"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0307")
    @Test
    void adminAndTokenAndAuthorizeControllersEnforceErrorAndRateLimitContracts(@TempDir Path tempDir) throws Exception {
        // 1. currentConsent without cookie -> pending=false; non-browser principal -> 403 FORBIDDEN
        mockMvc.perform(get("/api/oauth/consent/current").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(false));

        Authentication tokenPrincipalAuth = UsernamePasswordAuthenticationToken.authenticated(
            new AdminPrincipal.OwnerToken(),
            null,
            List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
        );
        mockMvc.perform(get("/api/oauth/consent/current").principal(tokenPrincipalAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Consumed/missing handoff on decideConsent -> 400 OAUTH_INVALID_GRANT and clears handoff cookie
        MvcResult expiredConsent = mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "stale-or-missing-handoff"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"deny\",\"consentId\":\"stale-consent\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("OAUTH_INVALID_GRANT"))
            .andReturn();
        assertThat(expiredConsent.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
            .anyMatch(h -> h.contains("Max-Age=0"));

        // 2. Client create/update/revoke validation & 404 contracts (strict JSON types)
        for (String badCreateBody : List.of(
            "{\"clientName\":\"X\",\"redirectUris\":[\"http://127.0.0.1/cb\"],\"tokenEndpointAuthMethod\":\"private_key_jwt\"}",
            "{\"clientName\":\"X\",\"redirectUris\":\"not-array\"}",
            "{\"clientName\":\"X\",\"redirectUris\":[123]}",
            "{\"clientName\":\"   \",\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":\"NullAuth\",\"redirectUris\":[\"bad-uri\"],\"tokenEndpointAuthMethod\":null}",
            "{\"clientName\":123,\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":true,\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":[],\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":{},\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":\"ArrAuth\",\"redirectUris\":[\"http://127.0.0.1/cb\"],\"tokenEndpointAuthMethod\":[]}",
            "{\"clientName\":\"ObjAuth\",\"redirectUris\":[\"http://127.0.0.1/cb\"],\"tokenEndpointAuthMethod\":{}}",
            "{\"clientName\":\"NumAuth\",\"redirectUris\":[\"http://127.0.0.1/cb\"],\"tokenEndpointAuthMethod\":1}"
        )) {
            mockMvc.perform(post("/api/oauth/clients")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badCreateBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        for (String badUpdateBody : List.of(
            "{\"clientName\":123,\"redirectUris\":[\"http://127.0.0.1/cb\"]}",
            "{\"clientName\":[],\"redirectUris\":[\"http://127.0.0.1/cb\"]}"
        )) {
            mockMvc.perform(put("/api/oauth/clients/oc_missing_client_1")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badUpdateBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        for (String badConsentBody : List.of(
            "{\"decision\":[],\"consentId\":\"c1\"}",
            "{\"decision\":123,\"consentId\":\"c1\"}",
            "{\"decision\":\"approve\",\"consentId\":\"c1\",\"ownerId\":[]}",
            "{\"decision\":\"approve\",\"consentId\":\"c1\",\"ownerId\":123}",
            "{\"decision\":\"approve\",\"consentId\":\"c1\",\"ownerId\":{}}"
        )) {
            mockMvc.perform(post("/api/oauth/consent/current")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .cookie(new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, "any-handoff"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badConsentBody))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        mockMvc.perform(put("/api/oauth/clients/bad id")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clientName\":\"X\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        mockMvc.perform(put("/api/oauth/clients/oc_missing_client_1")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clientName\":\"X\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        mockMvc.perform(post("/api/oauth/clients/bad id/revoke").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/clients/oc_missing_client_1/revoke").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OAUTH_CLIENT_NOT_FOUND"));
        mockMvc.perform(post("/api/oauth/connections/" + OAuthFamilyId.random().value() + "/revoke").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OAUTH_CONNECTION_NOT_FOUND"));

        // 3. Key retire / force-retire error contracts
        mockMvc.perform(post("/api/oauth/keys/bad id/retire").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/keys/k_missing_key_1/retire").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/keys/k_missing_key_1/force-retire").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // 4. Policy update boundary & type validation
        for (String badPolicy : List.of(
            "{\"dcrMaxClients\":0}",
            "{\"accessTokenTtlSeconds\":\"not-a-number\"}",
            "{\"dcrEnabled\":\"not-a-bool\"}",
            "{\"accessTokenTtlSeconds\":5}"
        )) {
            mockMvc.perform(put("/api/oauth/policy")
                    .session(ownerSession)
                    .principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(badPolicy))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        }

        // Explicit null fields fall back to current policy values cleanly
        mockMvc.perform(put("/api/oauth/policy")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"accessTokenTtlSeconds\":null,\"dcrEnabled\":null}"))
            .andExpect(status().isOk());

        // 5. Token controller: client_secret_post, mismatched Basic vs form client_id, null DCR body, and rate limiting
        MvcResult postClientRes = mockMvc.perform(post("/api/oauth/clients")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clientName\":\"PostSecretClient\",\"redirectUris\":[\"http://127.0.0.1/cb\"],\"tokenEndpointAuthMethod\":\"client_secret_post\"}"))
            .andExpect(status().isCreated())
            .andReturn();
        JsonNode postClientJson = jsonMapper.readTree(postClientRes.getResponse().getContentAsString());
        String postClientId = postClientJson.path("client").path("clientId").asString();
        String postClientSecret = postClientJson.path("clientSecret").asString();

        // Unsupported grant_type triggers Rejected path in /oauth/token using client_secret_post
        mockMvc.perform(post("/oauth/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "client_credentials")
                .param("client_id", postClientId)
                .param("client_secret", postClientSecret))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("unsupported_grant_type"));

        // Basic auth with mismatched form client_id -> 401 invalid_client
        String basicHeader = "Basic " + Base64.getEncoder().encodeToString((postClientId + ":" + postClientSecret).getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(post("/oauth/token")
                .header(HttpHeaders.AUTHORIZATION, basicHeader)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("grant_type", "authorization_code")
                .param("client_id", "oc_other_id"))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.error").value("invalid_client"));

        // Repeated failures on /oauth/token trigger 429 rateLimitedResponse on both /oauth/token and /oauth/revoke
        int tokenStatus = 0;
        for (int i = 0; i < 12; i++) {
            MvcResult r = mockMvc.perform(post("/oauth/token")
                    .with(req -> { req.setRemoteAddr("198.51.100.88"); return req; })
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .param("grant_type", "unsupported"))
                .andReturn();
            tokenStatus = r.getResponse().getStatus();
            if (tokenStatus == 429) {
                assertThat(r.getResponse().getHeader(HttpHeaders.RETRY_AFTER)).isNotBlank();
                break;
            }
        }
        assertThat(tokenStatus).isEqualTo(429);

        mockMvc.perform(post("/oauth/revoke")
                .with(req -> { req.setRemoteAddr("198.51.100.88"); return req; })
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", "ort_any"))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
            .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
            .andExpect(jsonPath("$.error").value("temporarily_unavailable"));

        // Empty body on /oauth/register -> 400 invalid_client_metadata
        mockMvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        // Dedicated tight rate-limited controllers + disabled admin OAuth checks
        OAuthServerSettings disabledAdminSettings = new OAuthServerSettings(false, false, "", "", "", tempDir.resolve("disabled-keys"));
        OAuthServerRuntime disabledRuntime = new OAuthServerRuntime(disabledAdminSettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        PlatformTransactionManager tx = new NoopTxManager();
        OAuthConsentService disabledConsent = new OAuthConsentService(disabledRuntime, repo, _ -> {}, tx);
        OAuthAuthorizeController disabledAuthorize = new OAuthAuthorizeController(disabledAdminSettings, disabledConsent, webSecuritySettings, new OAuthDcrRateLimiter(FIXED_CLOCK, 1, 60));
        OAuthKeyBootstrapService bs = new OAuthKeyBootstrapService(disabledAdminSettings, keyStore, repo, keyRingHolder, tx, FIXED_CLOCK, new SecureRandom());
        OAuthAdminController disabledAdmin = new OAuthAdminController(
            disabledAdminSettings,
            policyHolder,
            disabledConsent,
            new OAuthAdminService(disabledRuntime, repo, null, _ -> {}, tx),
            new OAuthKeyAdminService(disabledAdminSettings, keyStore, repo, bs, _ -> {}, tx, FIXED_CLOCK),
            new AdminRequestHelper(
                jsonMapper,
                new DeviceTokenService(
                    new io.github.jaeseongs95.opermand.app.device.DeviceTokenStore() {
                        @Override public void insert(io.github.jaeseongs95.opermand.domain.device.DeviceToken token) {}
                        @Override public Optional<io.github.jaeseongs95.opermand.domain.device.DeviceToken> findById(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id) { return Optional.empty(); }
                        @Override public List<io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary> listAll() { return List.of(); }
                        @Override public boolean appendRevocationIfAbsent(io.github.jaeseongs95.opermand.domain.device.DeviceTokenId id, Instant revokedAt, String revokedBy) { return false; }
                    },
                    _ -> {},
                    new io.github.jaeseongs95.opermand.domain.id.Sha256Digester(),
                    FIXED_CLOCK,
                    new java.security.SecureRandom()
                ),
                sessionAdapter,
                webSecuritySettings,
                List::of,
                io.github.jaeseongs95.opermand.domain.target.TargetLookup.NotRegistered::new
            ),
            webSecuritySettings
        );
        MockMvc disabledMvc = MockMvcBuilders.standaloneSetup(disabledAuthorize, disabledAdmin)
            .setControllerAdvice(new AdminExceptionHandler(new io.github.jaeseongs95.opermand.web.presentation.ResultPresenter(new io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable())))
            .build();

        disabledMvc.perform(get("/oauth/authorize"))
            .andExpect(status().isNotFound())
            .andExpect(content().string(""));
        disabledMvc.perform(get("/api/oauth/clients").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.code").value("OAUTH_DISABLED"));

        // Authorize & DCR rate-limit 429 verification with capacity=1
        OAuthServerRuntime enabledRuntime = new OAuthServerRuntime(settings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        OAuthAuthorizeController tightAuthCtrl = new OAuthAuthorizeController(
            settings, new OAuthConsentService(enabledRuntime, repo, _ -> {}, tx), webSecuritySettings, new OAuthDcrRateLimiter(FIXED_CLOCK, 1, 60)
        );
        OAuthTokenController tightTokCtrl = new OAuthTokenController(
            new OAuthTokenService(enabledRuntime, repo, new OAuthAccessTokenCodec(jsonMapper), _ -> {}, tx),
            webSecuritySettings,
            new LoginThrottle(FIXED_CLOCK),
            new OAuthDcrRateLimiter(FIXED_CLOCK, 1, 60)
        );
        MockMvc tightMvc = MockMvcBuilders.standaloneSetup(tightAuthCtrl, tightTokCtrl).build();

        tightMvc.perform(get("/oauth/authorize").param("client_id", "unknown"))
            .andExpect(status().isBadRequest())
            .andExpect(content().string(containsString("Authorization Request Rejected")));
        tightMvc.perform(get("/oauth/authorize").param("client_id", "unknown"))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
            .andExpect(content().string(containsString("Too Many Requests")));

        // Malformed JSON and type mismatches on /oauth/register without AdminExceptionHandler still return
        // standard OAuthErrorBody (invalid_client_metadata) and consume DCR rate limiter
        OAuthTokenController mcpOnlyTokCtrl = new OAuthTokenController(
            new OAuthTokenService(enabledRuntime, repo, new OAuthAccessTokenCodec(jsonMapper), _ -> {}, tx),
            webSecuritySettings,
            new LoginThrottle(FIXED_CLOCK),
            new OAuthDcrRateLimiter(FIXED_CLOCK, 2, 60)
        );
        MockMvc mcpOnlyMvc = MockMvcBuilders.standaloneSetup(mcpOnlyTokCtrl).build();
        mcpOnlyMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{not-valid-json"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));
        mcpOnlyMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":123,\"redirect_uris\":\"bad\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));
        mcpOnlyMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{still-bad-json"))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
            .andExpect(jsonPath("$.error").value("temporarily_unavailable"));

        tightMvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content("{\"redirect_uris\":[]}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_redirect_uri"));
        tightMvc.perform(post("/oauth/register").contentType(MediaType.APPLICATION_JSON).content("{\"redirect_uris\":[]}"))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
            .andExpect(jsonPath("$.error").value("temporarily_unavailable"));

        // Saturated pending handoff queue -> 503 Service Unavailable, and non-OWNER principal -> login redirect
        InMemoryOAuthRepository saturatedRepo = new InMemoryOAuthRepository() {
            @Override public long countPendingHandoffs(Instant now) { return OAuthConsentService.MAX_PENDING_HANDOFFS; }
        };
        ClientRow validClient = new ClientRow(
            new OAuthClientId("oc_active_503_test"), null, "Active503", List.of("http://127.0.0.1/cb503"),
            io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.MANUAL,
            io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod.NONE, FIXED_CLOCK.instant(), "owner", null, null, null
        );
        repo.insertClient(validClient);
        saturatedRepo.insertClient(validClient);
        OAuthAuthorizeController saturatedCtrl = new OAuthAuthorizeController(
            settings, new OAuthConsentService(enabledRuntime, saturatedRepo, _ -> {}, tx), webSecuritySettings, new OAuthDcrRateLimiter(FIXED_CLOCK, 30, 60)
        );
        MockMvc saturatedMvc = MockMvcBuilders.standaloneSetup(saturatedCtrl).build();
        String challenge503 = pkceS256("v".repeat(43));
        saturatedMvc.perform(get("/oauth/authorize")
                .param("response_type", "code")
                .param("client_id", validClient.clientId().value())
                .param("redirect_uri", validClient.redirectUris().getFirst())
                .param("code_challenge", challenge503)
                .param("code_challenge_method", "S256")
                .param("resource", PUBLIC_URL))
            .andExpect(status().isServiceUnavailable())
            .andExpect(content().string(containsString("temporarily_unavailable")));

        Authentication viewerAuth = UsernamePasswordAuthenticationToken.authenticated(
            "viewer-user", null, List.of(new SimpleGrantedAuthority("ROLE_VIEWER"))
        );
        MockMvc normalAuthMvc = MockMvcBuilders.standaloneSetup(
            new OAuthAuthorizeController(settings, new OAuthConsentService(enabledRuntime, repo, _ -> {}, tx), webSecuritySettings, new OAuthDcrRateLimiter(FIXED_CLOCK, 30, 60))
        ).build();
        normalAuthMvc.perform(get("/oauth/authorize")
                .principal(viewerAuth)
                .param("response_type", "code")
                .param("client_id", validClient.clientId().value())
                .param("redirect_uri", validClient.redirectUris().getFirst())
                .param("code_challenge", challenge503)
                .param("code_challenge_method", "S256")
                .param("resource", PUBLIC_URL))
            .andExpect(status().isFound())
            .andExpect(header().string(HttpHeaders.LOCATION, "/login"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0308")
    @Test
    void staticOwnerTokenIsRejectedOnAllAdminOAuthEndpoints() throws Exception {
        Authentication ownerTokenAuth = UsernamePasswordAuthenticationToken.authenticated(
            new AdminPrincipal.OwnerToken(),
            null,
            List.of(new SimpleGrantedAuthority(BearerTokenAuthenticationProvider.ROLE_OWNER))
        );
        String familyId = OAuthFamilyId.random().value();

        mockMvc.perform(get("/api/oauth/consent/current").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/consent/current").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"deny\",\"consentId\":\"c1\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/oauth/clients").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/clients").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"clientName\":\"X\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/oauth/clients/oc_any_client_1").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"clientName\":\"X\",\"redirectUris\":[\"http://127.0.0.1/cb\"]}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/clients/oc_any_client_1/revoke").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/oauth/connections").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/connections/" + familyId + "/revoke").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/oauth/keys").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/keys/k_any_key_1/retire").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/keys/k_any_key_1/force-retire").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/oauth/policy").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/oauth/policy").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"dcrEnabled\":false}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/oauth/control").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/oauth/control/mode").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"OFF\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(put("/api/oauth/control/urls").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"publicUrl\":\"\",\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/control/revoke-all").principal(ownerTokenAuth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"audit\"}"))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/control/pending-consents/clear").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/oauth/control/dcr-clients/cleanup").principal(ownerTokenAuth))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0309")
    @Test
    void consentDenyOnDisallowedDcrHostDeniesLocallyClearsCookieAndRecordsAudit() throws Exception {
        OAuthRuntimePolicy cur = policyHolder.current();
        policyHolder.update(new OAuthRuntimePolicy(
            cur.accessTokenTtl(), cur.refreshTokenTtl(), cur.authCodeTtl(), cur.handoffTtl(),
            true, cur.dcrMaxClients(), cur.pruneRetention(), List.of("allowed.example")
        ));

        MvcResult regRes = mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"client_name":"Dynamic Host Client","redirect_uris":["https://allowed.example/cb"],"token_endpoint_auth_method":"none"}
                    """))
            .andExpect(status().isCreated())
            .andReturn();
        String dcrClientId = jsonMapper.readTree(regRes.getResponse().getContentAsString()).path("client_id").asString();

        String challenge = pkceS256("a".repeat(43));
        MvcResult authRes = mockMvc.perform(get("/oauth/authorize")
                .principal(ownerAuth)
                .param("client_id", dcrClientId)
                .param("redirect_uri", "https://allowed.example/cb")
                .param("response_type", "code")
                .param("code_challenge", challenge)
                .param("code_challenge_method", "S256")
                .param("resource", PUBLIC_URL)
                .param("scope", "mcp:tools")
                .param("state", "st-deny-local"))
            .andExpect(status().isFound())
            .andExpect(header().string(HttpHeaders.LOCATION, "/oauth"))
            .andReturn();
        String setCookie = authRes.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).isNotNull();
        String rawHandoff = extractHostHandoffCookie(setCookie);
        Cookie handoffCookie = new Cookie(OAuthHandoffCookie.HOST_COOKIE_NAME, rawHandoff);

        MvcResult consentView = mockMvc.perform(get("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.pending").value(true))
            .andReturn();
        String consentId = jsonMapper.readTree(consentView.getResponse().getContentAsString()).path("consentId").asString();

        // Remove allowed.example from DCR redirect host allowlist before owner denies consent
        policyHolder.update(new OAuthRuntimePolicy(
            cur.accessTokenTtl(), cur.refreshTokenTtl(), cur.authCodeTtl(), cur.handoffTtl(),
            true, cur.dcrMaxClients(), cur.pruneRetention(), List.of()
        ));
        auditEvents.clear();

        MvcResult denyRes = mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .cookie(handoffCookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"deny\",\"consentId\":\"" + consentId + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.redirectUrl").doesNotExist())
            .andReturn();
        assertThat(denyRes.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
            .anyMatch(h -> h.contains("Max-Age=0"));
        assertThat(auditEvents)
            .extracting(io.github.jaeseongs95.opermand.app.audit.AuditEvent::action)
            .contains(io.github.jaeseongs95.opermand.app.audit.AuditAction.OAUTH_CONSENT_DENIED);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0310")
    @Test
    void controlAndConsentControllersRejectMalformedPayloadsAndMapAllRefusals() throws Exception {
        // Non-string reason on revoke-all -> 400 INVALID_OPERATION_INPUT
        mockMvc.perform(post("/api/oauth/control/revoke-all")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":123}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // Non-string URL on updateUrls -> 400 INVALID_OPERATION_INPUT
        mockMvc.perform(put("/api/oauth/control/urls")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":123,\"authorizationUrl\":\"\",\"adminMcpResourceUrl\":\"\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // Non-string / blank consentId and null ownerId on decideConsent
        mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"deny\",\"consentId\":42,\"ownerId\":null}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));
        mockMvc.perform(post("/api/oauth/consent/current")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"deny\",\"consentId\":\"   \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // Real end-to-end HTTP refusal mappings on OAuthControlController:
        // 1) URLS_LOCKED while OAuth is ON -> 409 OAUTH_URLS_LOCKED
        mockMvc.perform(put("/api/oauth/control/urls")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp.example/mcp\",\"authorizationUrl\":\"https://admin.example/oauth/authorize\",\"adminMcpResourceUrl\":\"https://mcp.example/mcp\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OAUTH_URLS_LOCKED"));

        // 2) INVALID_REASON (blank reason) -> 400 INVALID_OPERATION_INPUT
        mockMvc.perform(post("/api/oauth/control/revoke-all")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"   \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("INVALID_OPERATION_INPUT"));

        // 3) FORCED_OFF -> GET /api/oauth/control shows urlsEditable=false and PUT mode ON -> 409 OAUTH_FORCED_OFF
        PlatformTransactionManager tx = new NoopTxManager();
        var forcedCtrl = newForcedOffControlController(tx);
        MockMvc forcedMvc = MockMvcBuilders.standaloneSetup(forcedCtrl)
            .setControllerAdvice(new AdminExceptionHandler(new io.github.jaeseongs95.opermand.web.presentation.ResultPresenter(new io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable())))
            .build();
        forcedMvc.perform(get("/api/oauth/control").session(ownerSession).principal(ownerAuth))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.forceOff").value(true))
            .andExpect(jsonPath("$.urlsEditable").value(false));
        forcedMvc.perform(put("/api/oauth/control/mode")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"ON\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OAUTH_FORCED_OFF"));

        // 4) KEY_RING_UNAVAILABLE (null keyDirectory) -> 409 OAUTH_KEY_RING_UNAVAILABLE
        OAuthServerSettings noKeySettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), null, false
        );
        OAuthServerRuntime noKeyRuntime = new OAuthServerRuntime(noKeySettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        OAuthKeyBootstrapService noKeyBs = new OAuthKeyBootstrapService(noKeySettings, keyStore, repo, keyRingHolder, tx, FIXED_CLOCK, new SecureRandom());
        var noKeyCtrl = new io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController(
            new io.github.jaeseongs95.opermand.app.oauth.OAuthControlService(
                noKeyRuntime, repo, noKeyBs,
                new io.github.jaeseongs95.opermand.app.oauth.OAuthPruneService(repo, noKeySettings, keyStore, noKeyBs, tx, FIXED_CLOCK),
                singleProvider(null), auditEvents::add, tx
            ),
            adminHelper
        );
        MockMvc noKeyMvc = MockMvcBuilders.standaloneSetup(noKeyCtrl)
            .setControllerAdvice(new AdminExceptionHandler(new io.github.jaeseongs95.opermand.web.presentation.ResultPresenter(new io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable())))
            .build();
        noKeyMvc.perform(put("/api/oauth/control/mode")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"mode\":\"ON\"}"))
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.code").value("OAUTH_KEY_RING_UNAVAILABLE"));

        // 5) PERSIST_FAILED -> 503 OAUTH_SETTINGS_NOT_SAVED
        var failingPersistCtrl = new io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController(
            new io.github.jaeseongs95.opermand.app.oauth.OAuthControlService(
                noKeyRuntime, repo, noKeyBs,
                new io.github.jaeseongs95.opermand.app.oauth.OAuthPruneService(repo, noKeySettings, keyStore, noKeyBs, tx, FIXED_CLOCK),
                singleProvider(_ -> {
                    throw new IllegalStateException("disk full");
                }),
                auditEvents::add, tx
            ),
            adminHelper
        );
        MockMvc failPersistMvc = MockMvcBuilders.standaloneSetup(failingPersistCtrl)
            .setControllerAdvice(new AdminExceptionHandler(new io.github.jaeseongs95.opermand.web.presentation.ResultPresenter(new io.github.jaeseongs95.opermand.web.presentation.HttpStatusTable())))
            .build();
        failPersistMvc.perform(put("/api/oauth/control/urls")
                .session(ownerSession)
                .principal(ownerAuth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"publicUrl\":\"https://mcp2.example/mcp\",\"authorizationUrl\":\"https://admin2.example/oauth/authorize\",\"adminMcpResourceUrl\":\"https://mcp2.example/mcp\"}"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.code").value("OAUTH_SETTINGS_NOT_SAVED"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0311")
    @Test
    void dcrEndpointValidatesQueryStringBodyLimitsStrictUtf8AndFieldTypes() throws Exception {
        // 1. Non-empty query string on /oauth/register is rejected with 400 invalid_request and no-store headers
        mockMvc.perform(post("/oauth/register?unexpected=1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Query Reject\",\"redirect_uris\":[\"http://127.0.0.1/cb\"]}"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
            .andExpect(jsonPath("$.error").value("invalid_request"));

        // 2. Empty query string ("") is treated as absent, allowing a valid DCR registration
        mockMvc.perform(post("/oauth/register")
                .with(req -> {
                    req.setQueryString("");
                    return req;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Empty Query OK\",\"redirect_uris\":[\"http://127.0.0.1/empty-q\"],\"token_endpoint_auth_method\":\"none\"}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.client_name").value("Empty Query OK"));

        // 3. Empty body, whitespace-only body, non-object JSON roots, and non-string field types return 400 invalid_client_metadata
        for (String invalidMetadataBody : List.of(
            "",
            "   \t\r\n  ",
            "[]",
            "\"plain-string\"",
            "42",
            "null",
            "{\"client_name\":123,\"redirect_uris\":[\"http://127.0.0.1/cb\"]}",
            "{\"client_name\":\"Bad Auth Type\",\"redirect_uris\":[\"http://127.0.0.1/cb\"],\"token_endpoint_auth_method\":true}",
            "{\"client_name\":\"Bad Redirect Element\",\"redirect_uris\":[\"http://127.0.0.1/cb\",123]}",
            "{\"client_name\":\"Null Redirect Element\",\"redirect_uris\":[null]}"
        )) {
            mockMvc.perform(post("/oauth/register")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(invalidMetadataBody))
                .andExpect(status().isBadRequest())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.error").value("invalid_client_metadata"));
        }

        // 4. Malformed UTF-8 bytes are rejected by strict UTF-8 decoding with 400 invalid_client_metadata
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(new byte[] {(byte) 0xFF, (byte) 0xFE, '{', '}'}))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        // 5. Optional string fields set to JSON null are accepted as omitted; omitted or null redirect_uris reach redirect policy
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":null,\"redirect_uris\":[\"http://127.0.0.1/null-opt\"],\"token_endpoint_auth_method\":null}"))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.client_id").isNotEmpty())
            .andExpect(jsonPath("$.token_endpoint_auth_method").value("none"));

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"No Redirect Field\"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_redirect_uri"));

        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"client_name\":\"Null Redirect Field\",\"redirect_uris\":null}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_redirect_uri"));

        // 6. Body size boundary (65536 bytes accepted; 65537 bytes rejected via Content-Length and via chunked stream with unknown length)
        String baseJson = "{\"client_name\":\"Max Boundary\",\"redirect_uris\":[\"http://127.0.0.1/max-body\"]}";
        int padNeeded = 65_536 - baseJson.getBytes(StandardCharsets.UTF_8).length;
        String exactLimitBody = baseJson + " ".repeat(padNeeded);
        assertThat(exactLimitBody.getBytes(StandardCharsets.UTF_8)).hasSize(65_536);
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(exactLimitBody))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.client_name").value("Max Boundary"));

        byte[] overLimitBytes = (exactLimitBody + " ").getBytes(StandardCharsets.UTF_8);
        assertThat(overLimitBytes).hasSize(65_537);
        mockMvc.perform(post("/oauth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content(overLimitBytes))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("invalid_client_metadata"));

        // Chunked / unknown Content-Length (-1) exceeding 65536 bytes is aborted during streaming read
        MockHttpServletRequest chunkedOverLimit = new MockHttpServletRequest("POST", "/oauth/register") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        chunkedOverLimit.setRemoteAddr("198.51.100.41");
        chunkedOverLimit.setContentType(MediaType.APPLICATION_JSON_VALUE);
        chunkedOverLimit.setContent(overLimitBytes);
        ResponseEntity<Object> chunkedResponse = tokenController.register(chunkedOverLimit);
        assertThat(chunkedResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jsonMapper.readTree(jsonMapper.writeValueAsString(chunkedResponse.getBody())).path("error").asString())
            .isEqualTo("invalid_client_metadata");

        // I/O failure while reading the DCR request stream returns 400 invalid_client_metadata cleanly
        MockHttpServletRequest failingStreamRequest = failingStreamRegisterRequest();
        failingStreamRequest.setRemoteAddr("198.51.100.42");
        failingStreamRequest.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ResponseEntity<Object> ioErrorResponse = tokenController.register(failingStreamRequest);
        assertThat(ioErrorResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jsonMapper.readTree(jsonMapper.writeValueAsString(ioErrorResponse.getBody())).path("error").asString())
            .isEqualTo("invalid_client_metadata");
    }

    private io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController newForcedOffControlController(PlatformTransactionManager tx) {
        OAuthServerSettings forcedSettings = new OAuthServerSettings(
            new OAuthServerSettings.Snapshot(false, false, false, PUBLIC_URL, AUTH_URL, PUBLIC_URL), null, true
        );
        OAuthServerRuntime forcedRuntime = new OAuthServerRuntime(forcedSettings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        OAuthKeyBootstrapService forcedBs = new OAuthKeyBootstrapService(forcedSettings, keyStore, repo, keyRingHolder, tx, FIXED_CLOCK, new SecureRandom());
        return new io.github.jaeseongs95.opermand.web.admin.oauth.OAuthControlController(
            new io.github.jaeseongs95.opermand.app.oauth.OAuthControlService(
                forcedRuntime, repo, forcedBs,
                new io.github.jaeseongs95.opermand.app.oauth.OAuthPruneService(repo, forcedSettings, keyStore, forcedBs, tx, FIXED_CLOCK),
                singleProvider(null), auditEvents::add, tx
            ),
            adminHelper
        );
    }

    private static MockHttpServletRequest failingStreamRegisterRequest() {
        return new MockHttpServletRequest("POST", "/oauth/register") {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }

            @Override
            public @NonNull ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override public boolean isFinished() { return false; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(jakarta.servlet.ReadListener readListener) {}
                    @Override public int read() throws IOException { throw new IOException("simulated disconnect"); }
                    @Override public int read(byte @NonNull [] b, int off, int len) throws IOException { throw new IOException("simulated disconnect"); }
                };
            }
        };
    }

    private static String pkceS256(String verifier) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String extractHostHandoffCookie(String setCookieHeader) {
        String prefix = OAuthHandoffCookie.HOST_COOKIE_NAME + "=";
        int idx = setCookieHeader.indexOf(prefix);
        assertThat(idx).isGreaterThanOrEqualTo(0);
        int start = idx + prefix.length();
        int end = setCookieHeader.indexOf(';', start);
        return end < 0 ? setCookieHeader.substring(start) : setCookieHeader.substring(start, end);
    }

    private static String extractCodeQueryParam(String url) {
        assertThat(url).as("redirect url must not be null").isNotNull();
        int hash = url.indexOf('#');
        String withoutFragment = hash >= 0 ? url.substring(0, hash) : url;
        int q = withoutFragment.indexOf('?');
        assertThat(q).as("redirect url must contain query string: %s", url).isGreaterThanOrEqualTo(0);
        for (String pair : withoutFragment.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals("code")) {
                String code = pair.substring(eq + 1);
                assertThat(code).as("code query param must be non-blank").isNotBlank();
                return code;
            }
        }
        throw new AssertionError("Missing query param code");
    }

    private static <T> ObjectProvider<T> singleProvider(T value) {
        return new ObjectProvider<>() {
            @Override public @NonNull T getObject(Object @NonNull ... args) throws BeansException { return value; }
            @Override public T getIfAvailable() throws BeansException { return value; }
            @Override public @NonNull T getIfAvailable(@NonNull Supplier<T> defaultSupplier) throws BeansException { return value; }
            @Override public T getIfUnique() throws BeansException { return value; }
            @Override public @NonNull T getObject() throws BeansException { return value; }
        };
    }

    private static final class NoopTxManager implements PlatformTransactionManager {
        @Override public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) { return new SimpleTransactionStatus(); }
        @Override public void commit(@NonNull TransactionStatus status) {}
        @Override public void rollback(@NonNull TransactionStatus status) {}
    }

    private static final class InMemoryKeyStore implements OAuthSigningKeyStore {
        final Map<String, LoadedSigningKey> keys = new LinkedHashMap<>();

        @Override
        public void ensureSafeDirectory(Path directory) {
        }

        @Override
        public LoadedSigningKey generateAndSaveKey(Path keyDirectory, OAuthKeyId keyId) {
            try {
                KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                byte[] x509 = kp.getPublic().getEncoded();
                byte[] rawPub = new byte[32];
                System.arraycopy(x509, x509.length - 32, rawPub, 0, 32);
                String x = Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub);
                LoadedSigningKey loaded = new LoadedSigningKey(keyId, kp.getPrivate(), kp.getPublic(), x);
                keys.put(keyId.value(), loaded);
                return loaded;
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Map<String, LoadedSigningKey> loadAllKeys(Path keyDirectory) {
            return Map.copyOf(keys);
        }

        @Override
        public void deleteKeyFileIfExists(Path keyDirectory, OAuthKeyId keyId) {
            keys.remove(keyId.value());
        }
    }

    private static class InMemoryOAuthRepository implements OAuthRepository {
        final Map<OAuthClientId, ClientRow> clients = new LinkedHashMap<>();
        final Map<OAuthAuthCodeId, AuthCodeRow> authCodes = new LinkedHashMap<>();
        final Map<OAuthFamilyId, TokenFamilyRow> families = new LinkedHashMap<>();
        final Map<String, RefreshTokenRow> refreshTokens = new LinkedHashMap<>();
        final Map<OAuthKeyId, SigningKeyRow> keys = new LinkedHashMap<>();

        @Override public List<SigningKeyRow> listSigningKeys() { return List.copyOf(keys.values()); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.ofNullable(keys.get(keyId)); }
        @Override public void insertSigningKey(SigningKeyRow row) { keys.put(row.keyId(), row); }
        @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() != OAuthKeyState.ACTIVE) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.VERIFY_ONLY, k.createdAt(), retireRequestedAt, null));
            return 1;
        }
        @Override public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() != OAuthKeyState.VERIFY_ONLY) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.RETIRED, k.createdAt(), k.retireRequestedAt(), retiredAt));
            return 1;
        }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) {
            SigningKeyRow k = keys.get(keyId);
            if (k == null || k.state() == OAuthKeyState.RETIRED) return 0;
            keys.put(keyId, new SigningKeyRow(k.keyId(), k.publicKeyBase64Url(), OAuthKeyState.RETIRED, k.createdAt(), k.retireRequestedAt(), retiredAt));
            return 1;
        }
        @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant retireRequestedBefore, int limit) {
            return keys.values().stream()
                .filter(k -> k.state() == OAuthKeyState.VERIFY_ONLY && k.retireRequestedAt() != null && !k.retireRequestedAt().isAfter(retireRequestedBefore))
                .map(SigningKeyRow::keyId)
                .limit(limit)
                .toList();
        }

        @Override public List<ClientRow> listClients() { return List.copyOf(clients.values()); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.ofNullable(clients.get(clientId)); }
        @Override public long countActiveDcrClients() {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR && !c.isRevoked())
                .count();
        }
        @Override public void insertClient(ClientRow client) { clients.put(client.clientId(), client); }
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.isRevoked() || cur.registrationKind() != io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.MANUAL) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), clientName, redirectUris, cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), null, null, cur.firstAuthorizedAt()));
            return 1;
        }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) {
            ClientRow cur = clients.get(clientId);
            if (cur == null || cur.isRevoked()) return 0;
            clients.put(clientId, new ClientRow(cur.clientId(), cur.secretHash(), cur.clientName(), cur.redirectUris(), cur.registrationKind(), cur.authMethod(), cur.createdAt(), cur.createdBy(), revokedAt, revokedBy, cur.firstAuthorizedAt()));
            return 1;
        }

        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) {
            return authCodes.values().stream().filter(r -> clientId.equals(r.clientId()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)).count();
        }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind.DCR)
                .filter(c -> !c.isRevoked() && !c.createdAt().isAfter(createdBefore))
                .filter(c -> authCodes.values().stream().noneMatch(r -> c.clientId().equals(r.clientId())
                    && (r.codeHash() != null || (r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)))))
                .filter(c -> families.values().stream().noneMatch(f -> c.clientId().equals(f.clientId())))
                .map(c -> c.clientId().value())
                .sorted()
                .limit(limit)
                .toList();
        }
        @Override public long countPendingHandoffs(Instant now) {
            return authCodes.values().stream().filter(r -> r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)).count();
        }
        @Override public void insertHandoff(AuthCodeRow row) { authCodes.put(row.id(), row); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) {
            return authCodes.values().stream().filter(r -> handoffHash.equals(r.handoffHash())).findFirst();
        }
        @Override public boolean existsUnconsumedHandoff(String handoffHash, Instant now) {
            return authCodes.values().stream().anyMatch(r -> handoffHash.equals(r.handoffHash()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now));
        }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) {
            return authCodes.values().stream().filter(r -> codeHash.equals(r.codeHash())).findFirst();
        }
        @Override public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) {
            return Optional.ofNullable(authCodes.get(id));
        }
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant now, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now)) return 0;
            authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), codeHash, r.clientId(), ownerId, approvedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, codeExpiresAt, null, null));
            return 1;
        }
        @Override public int consumeHandoffDenied(String handoffHash, Instant now, String deniedBy) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now)) return 0;
            authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
            return 1;
        }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId familyId) {
            AuthCodeRow r = authCodes.get(id);
            if (r == null || r.codeHash() == null || r.consumedAt() != null || !r.expiresAt().isAfter(now)) return 0;
            authCodes.put(id, new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(), r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), r.handedOffAt(), r.expiresAt(), now, familyId.value()));
            return 1;
        }

        @Override public void insertTokenFamily(TokenFamilyRow family) { families.put(family.familyId(), family); }
        @Override public Optional<TokenFamilyRow> findTokenFamily(OAuthFamilyId familyId) { return Optional.ofNullable(families.get(familyId)); }
        @Override public boolean isTokenFamilyActive(OAuthFamilyId familyId, Instant now) {
            TokenFamilyRow f = families.get(familyId);
            return f != null && f.isActiveAt(now);
        }
        @Override public List<TokenFamilyRow> listActiveTokenFamilies(Instant now) {
            return families.values().stream().filter(f -> f.isActiveAt(now)).toList();
        }
        @Override public int updateTokenFamilyRefreshed(OAuthFamilyId familyId, Instant refreshedAt, Instant newExpiresAt) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null) return 0;
            families.put(familyId, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), refreshedAt, newExpiresAt, f.revokedAt(), f.revokedBy(), f.revocationReason()));
            return 1;
        }
        @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null || f.revokedAt() != null) return 0;
            families.put(familyId, new TokenFamilyRow(f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(), f.createdAt(), f.refreshedAt(), f.expiresAt(), revokedAt, revokedBy, reason));
            return 1;
        }
        @Override public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            int count = 0;
            for (TokenFamilyRow f : List.copyOf(families.values())) {
                if (f.revokedAt() == null) {
                    count += revokeTokenFamily(f.familyId(), revokedAt, revokedBy, reason);
                }
            }
            return count;
        }
        @Override public int denyAllPendingHandoffs(Instant now, String deniedBy) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
                    count++;
                }
            }
            return count;
        }
        @Override public int denyPendingHandoffsByClient(OAuthClientId clientId, Instant now, String deniedBy) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (clientId.equals(r.clientId()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now)) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), null, r.clientId(), null, deniedBy, r.redirectUri(), r.clientState(), r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, null, now, null));
                    count++;
                }
            }
            return count;
        }
        @Override public int invalidateUnconsumedAuthCodesByClient(OAuthClientId clientId, Instant now) {
            int count = 0;
            for (AuthCodeRow r : List.copyOf(authCodes.values())) {
                if (clientId.equals(r.clientId()) && r.codeHash() != null && r.consumedAt() == null) {
                    authCodes.put(r.id(), new AuthCodeRow(r.id(), r.handoffHash(), r.codeHash(), r.clientId(),
                        r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(), r.codeChallenge(),
                        r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(),
                        r.handedOffAt(), r.expiresAt(), now, r.familyId()));
                    count++;
                }
            }
            return count;
        }
        @Override public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            int count = 0;
            for (TokenFamilyRow f : List.copyOf(families.values())) {
                if (f.clientId().equals(clientId) && f.revokedAt() == null) {
                    count += revokeTokenFamily(f.familyId(), revokedAt, revokedBy, reason);
                }
            }
            return count;
        }
        @Override public void insertRefreshToken(RefreshTokenRow row) { refreshTokens.put(row.tokenHash(), row); }
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.ofNullable(refreshTokens.get(tokenHash)); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant now) {
            RefreshTokenRow r = refreshTokens.get(tokenHash);
            if (r == null || r.rotatedAt() != null) return 0;
            TokenFamilyRow f = families.get(r.familyId());
            if (f == null || !f.isActiveAt(now)) return 0;
            refreshTokens.put(tokenHash, new RefreshTokenRow(r.tokenHash(), r.familyId(), r.issuedAt(), now));
            return 1;
        }

        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteRefreshTokensByHashes(List<String> hashes) { return 0; }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return 0; }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteAuthCodesByIds(List<String> ids) { return 0; }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant createdBefore, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return clients.remove(new OAuthClientId(clientId)) != null ? 1 : 0; }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-1019")
    @Test
    @org.junit.jupiter.api.DisplayName("all 7 OAuth body-mutating endpoints reject mid-body session revocation and denyAllPendingHandoffs uses strict isAfter expiry")
    void allSevenOAuthMutatingEndpointsRejectMidBodyRevocationAndHandoffExpiryIsStrict() throws Exception {
        List<String[]> endpoints = List.of(
            new String[] {"POST", "/api/oauth/consent/current", "{\"decision\":\"approve\",\"consentId\":\"c-1\"}"},
            new String[] {"POST", "/api/oauth/clients", "{\"clientName\":\"Race\",\"redirectUris\":[\"http://127.0.0.1:9999/cb\"]}"},
            new String[] {"PUT", "/api/oauth/clients/oc_race_client", "{\"clientName\":\"Race\",\"redirectUris\":[\"http://127.0.0.1:9999/cb\"]}"},
            new String[] {"PUT", "/api/oauth/policy", "{\"accessTokenTtlSeconds\":600}"},
            new String[] {"PUT", "/api/oauth/control/mode", "{\"mode\":\"OFF\"}"},
            new String[] {"PUT", "/api/oauth/control/urls", "{\"publicUrl\":\"" + PUBLIC_URL + "\",\"authorizationUrl\":\"" + AUTH_URL + "\",\"adminMcpResourceUrl\":\"" + PUBLIC_URL + "\"}"},
            new String[] {"POST", "/api/oauth/control/revoke-all", "{\"reason\":\"race\"}"}
        );
        int clientsBefore = repo.listClients().size();
        var modeBefore = settings.mode();
        long accessTtlBefore = policyHolder.current().accessTokenTtl().toSeconds();

        for (String[] ep : endpoints) {
            MockHttpSession raceSession = new MockHttpSession();
            sessionAdapter.markAuthenticated(raceSession, FIXED_CLOCK.instant());
            var builder = "PUT".equals(ep[0]) ? put(ep[1]) : post(ep[1]);
            mockMvc.perform(builder.session(raceSession).principal(ownerAuth)
                    .contentType(MediaType.APPLICATION_JSON).content(ep[2])
                    .with(req -> {
                        MockHttpServletRequest wrapped = new MockHttpServletRequest(req.getServletContext(), req.getMethod(), req.getRequestURI()) {
                            private boolean invalidated;
                            @Override
                            public ServletInputStream getInputStream() {
                                if (!invalidated) {
                                    invalidated = true;
                                    raceSession.invalidate();
                                }
                                return super.getInputStream();
                            }
                        };
                        wrapped.setSession(raceSession);
                        wrapped.setUserPrincipal(req.getUserPrincipal());
                        wrapped.setContentType(req.getContentType());
                        wrapped.setContent(ep[2].getBytes(StandardCharsets.UTF_8));
                        wrapped.setServletPath(req.getServletPath());
                        return wrapped;
                    }))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("OWNER_REAUTH_REQUIRED"));
        }
        assertThat(repo.listClients()).hasSize(clientsBefore);
        assertThat(settings.mode()).isEqualTo(modeBefore);
        assertThat(policyHolder.current().accessTokenTtl().toSeconds()).isEqualTo(accessTtlBefore);

        Instant boundary = FIXED_CLOCK.instant();
        OAuthClientId cId = new OAuthClientId("oc_boundary_handoff");
        repo.insertHandoff(new AuthCodeRow(
            io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId.random(), "hash-exact", null, cId, null, null,
            "http://127.0.0.1:9999/cb", "st", "ch", PUBLIC_URL, "mcp:tools",
            boundary.minusSeconds(60), boundary, null, null, null, null
        ));
        repo.insertHandoff(new AuthCodeRow(
            io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId.random(), "hash-future", null, cId, null, null,
            "http://127.0.0.1:9999/cb", "st", "ch", PUBLIC_URL, "mcp:tools",
            boundary.minusSeconds(60), boundary.plusSeconds(1), null, null, null, null
        ));
        assertThat(repo.denyPendingHandoffsByClient(cId, boundary, "owner")).isEqualTo(1);
        assertThat(repo.denyAllPendingHandoffs(boundary, "owner")).isZero();
    }
}
