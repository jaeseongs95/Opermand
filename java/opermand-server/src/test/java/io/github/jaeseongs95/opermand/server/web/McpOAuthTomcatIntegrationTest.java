package io.github.jaeseongs95.opermand.server.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.OAuth2ClientAutoConfiguration;
import org.springframework.boot.security.oauth2.client.autoconfigure.servlet.OAuth2ClientWebSecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAccessTokenCodec;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthAdminService.RegisteredClient;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.AuthorizeRequest;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.ConsentDecisionResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthConsentService.HandoffResult;
import io.github.jaeseongs95.opermand.app.oauth.OAuthKeyRingSnapshot;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.AuthCodeRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.ClientRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.RefreshTokenRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.SigningKeyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRecords.TokenFamilyRow;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRepository;
import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerRuntime;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthTokenService;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthAuthCodeId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthKeyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthRevocationReason;
import io.github.jaeseongs95.opermand.web.mcp.oauth.OAuthTokenController;
import io.github.jaeseongs95.opermand.web.security.LoginThrottle;
import io.github.jaeseongs95.opermand.server.web.mcp.McpSecurityAssembly;
import io.github.jaeseongs95.opermand.web.security.McpSecurityConfiguration;
import io.github.jaeseongs95.opermand.web.security.OAuthDcrRateLimiter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Embedded Tomcat end-to-end integration tests exercising {@link McpSecurityConfiguration}'s
 * {@code oauthEndpointsSecurityFilterChain} (including {@code McpRequestBodyLimitFilter}) and
 * {@code mcpSecurityFilterChain} in front of {@link OAuthTokenController} over real HTTP.
 */
@SpringBootTest(
    classes = McpOAuthTomcatIntegrationTest.App.class,
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = {
        "spring.ai.mcp.server.protocol=STREAMABLE",
        "spring.ai.mcp.server.name=opermand-spike",
        "spring.ai.mcp.server.version=3.0.0",
        "spring.ai.mcp.server.streamable-http.mcp-endpoint=/mcp"
    }
)
@VeridgerKind("E2E")
class McpOAuthTomcatIntegrationTest {

    private static final String PUBLIC_URL = "https://mcp.example/mcp";
    private static final String AUTH_URL = "https://admin.example/oauth/authorize";
    private static final String ADMIN_ORIGIN = "https://admin.example";
    private static final String MCP_TOKEN = "mcp-tomcat-static-token-012345";
    private static final String REDIRECT_URI = "http://127.0.0.1/cb";
    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
        UserDetailsServiceAutoConfiguration.class,
        OAuth2ClientAutoConfiguration.class,
        OAuth2ClientWebSecurityAutoConfiguration.class
    })
    @Import({ McpSecurityAssembly.class, App.ProbeController.class })
    static class App {

        @Bean
        Clock testClock() {
            return FIXED_CLOCK;
        }

        @Bean
        WebSecuritySettings webSecuritySettings() {
            return new WebSecuritySettings(
                AdminAuthMode.TOKEN,
                SecretValue.of(MCP_TOKEN),
                SecretValue.of("admin-tomcat-secret-token-012345"),
                ADMIN_ORIGIN,
                "", "", null, "", null,
                "Opermand", "Target", false, false, false,
                null, null, Duration.ofSeconds(900),
                Map.of(),
                Duration.ofSeconds(1800), Duration.ofSeconds(86400)
            );
        }

        @Bean
        OAuthServerSettings oauthServerSettings() {
            return new OAuthServerSettings(true, true, PUBLIC_URL, AUTH_URL, PUBLIC_URL, null);
        }

        @Bean
        OAuthServerSettings.RuntimePolicyHolder runtimePolicyHolder() {
            OAuthRuntimePolicy d = OAuthRuntimePolicy.defaults();
            return new OAuthServerSettings.RuntimePolicyHolder(new OAuthRuntimePolicy(
                d.accessTokenTtl(), d.refreshTokenTtl(), d.authCodeTtl(), d.handoffTtl(),
                true, d.dcrMaxClients(), d.pruneRetention()
            ));
        }

        @Bean
        OAuthServerSettings.KeyRingHolder keyRingHolder() throws Exception {
            KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            byte[] x509 = kp.getPublic().getEncoded();
            byte[] raw32 = new byte[32];
            System.arraycopy(x509, x509.length - 32, raw32, 0, 32);
            OAuthKeyId keyId = new OAuthKeyId("k_tomcat_e2e_1");
            LoadedSigningKey signingKey = new LoadedSigningKey(
                keyId, kp.getPrivate(), kp.getPublic(), Base64.getUrlEncoder().withoutPadding().encodeToString(raw32)
            );
            OAuthServerSettings.KeyRingHolder holder = new OAuthServerSettings.KeyRingHolder();
            holder.publish(new OAuthKeyRingSnapshot(signingKey, Map.of(keyId.value(), signingKey)));
            return holder;
        }

        @Bean
        InMemoryOAuthRepository oauthRepository() {
            return new InMemoryOAuthRepository();
        }

        @Bean
        PlatformTransactionManager noopTransactionManager() {
            return new PlatformTransactionManager() {
                @Override
                public @NonNull TransactionStatus getTransaction(TransactionDefinition definition) {
                    return new SimpleTransactionStatus();
                }

                @Override
                public void commit(@NonNull TransactionStatus status) {
                }

                @Override
                public void rollback(@NonNull TransactionStatus status) {
                }
            };
        }

        @Bean
        OAuthServerRuntime oauthServerRuntime(
            OAuthServerSettings settings,
            OAuthServerSettings.RuntimePolicyHolder policyHolder,
            OAuthServerSettings.KeyRingHolder keyRingHolder
        ) {
            return new OAuthServerRuntime(settings, policyHolder, keyRingHolder, new OAuthUriPolicy(), FIXED_CLOCK, new SecureRandom());
        }

        @Bean
        OAuthConsentService oauthConsentService(
            OAuthServerRuntime runtime,
            InMemoryOAuthRepository repo,
            PlatformTransactionManager tx
        ) {
            return new OAuthConsentService(runtime, repo, _ -> {}, tx);
        }

        @Bean
        OAuthTokenService oauthTokenService(
            OAuthServerRuntime runtime,
            InMemoryOAuthRepository repo,
            JsonMapper jsonMapper,
            PlatformTransactionManager tx
        ) {
            return new OAuthTokenService(runtime, repo, new OAuthAccessTokenCodec(jsonMapper), _ -> {}, tx);
        }

        @Bean
        OAuthAdminService oauthAdminService(
            OAuthServerRuntime runtime,
            InMemoryOAuthRepository repo,
            PlatformTransactionManager tx
        ) {
            return new OAuthAdminService(runtime, repo, null, _ -> {}, tx);
        }

        @Bean
        OAuthTokenController oauthTokenController(
            OAuthTokenService tokenService,
            WebSecuritySettings securitySettings
        ) {
            return new OAuthTokenController(
                tokenService,
                securitySettings,
                new LoginThrottle(FIXED_CLOCK),
                new OAuthDcrRateLimiter(FIXED_CLOCK, 50, 60)
            );
        }

        @RestController
        static final class ProbeController {
            @GetMapping("/health")
            String health() {
                return "ok";
            }
        }
    }

    private final int port;
    private final JsonMapper json;
    private final OAuthAdminService adminService;
    private final OAuthConsentService consentService;
    private final InMemoryOAuthRepository repo;

    @Autowired
    McpOAuthTomcatIntegrationTest(
        @LocalServerPort int port,
        JsonMapper json,
        OAuthAdminService adminService,
        OAuthConsentService consentService,
        InMemoryOAuthRepository repo
    ) {
        this.port = port;
        this.json = json;
        this.adminService = adminService;
        this.consentService = consentService;
        this.repo = repo;
    }

    @VeridgerCase("SSH_PORTAL-TC-E2E-0008")
    @Test
    @DisplayName("Embedded Tomcat with McpRequestBodyLimitFilter exchanges tokens, rotates refresh tokens, revokes families, and blocks duplicate params/origins")
    void fullOAuthFlowAndSecurityGuardsOverEmbeddedTomcat() throws Exception {
        RegisteredClient basicClient = adminService.registerManualClient(
            "Tomcat Basic Client", List.of(REDIRECT_URI), OAuthClientAuthMethod.CLIENT_SECRET_BASIC, "owner"
        );
        RegisteredClient postClient = adminService.registerManualClient(
            "Tomcat Post Client", List.of(REDIRECT_URI), OAuthClientAuthMethod.CLIENT_SECRET_POST, "owner"
        );

        String verifierBasic = "basicVerifierABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
        String codeBasic = issueAuthorizationCode(basicClient.client().clientId().value(), verifierBasic);
        String basicAuth = "Basic " + Base64.getEncoder().encodeToString(
            (basicClient.client().clientId().value() + ":" + basicClient.oneTimeClientSecret()).getBytes(StandardCharsets.UTF_8)
        );

        try (HttpClient http = HttpClient.newHttpClient()) {
            // 1. POST /oauth/token with client_secret_basic through real Tomcat + McpRequestBodyLimitFilter
            String exchangeForm = formEncode(Map.of(
                "grant_type", "authorization_code",
                "code", codeBasic,
                "redirect_uri", REDIRECT_URI,
                "code_verifier", verifierBasic,
                "resource", PUBLIC_URL
            ));
            HttpResponse<String> exchangeRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(exchangeForm))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(exchangeRes.statusCode()).isEqualTo(200);
            JsonNode exchangeJson = json.readTree(exchangeRes.body());
            assertThat(exchangeJson.path("token_type").asString()).isEqualTo("Bearer");
            assertThat(exchangeJson.path("access_token").asString()).isNotBlank();
            String basicRefresh = exchangeJson.path("refresh_token").asString();
            assertThat(basicRefresh).isNotBlank();

            OAuthFamilyId basicFamilyId = repo.activeFamilyForClient(basicClient.client().clientId());
            assertThat(basicFamilyId).isNotNull();
            assertThat(repo.isTokenFamilyActive(basicFamilyId, NOW)).isTrue();

            // 2. POST /oauth/revoke with client_secret_basic must actually revoke the token family (no fail-open)
            HttpResponse<String> revokeBasicRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/revoke"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(formEncode(Map.of("token", basicRefresh))))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(revokeBasicRes.statusCode()).isEqualTo(200);
            assertThat(repo.isTokenFamilyActive(basicFamilyId, NOW))
                .as("POST /oauth/revoke over Tomcat must revoke token family instead of silently skipping null token")
                .isFalse();

            // 3. POST /oauth/token with client_secret_post: exchange -> refresh -> revoke -> refresh rejected
            String verifierPost = "postVerifierABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_";
            String codePost = issueAuthorizationCode(postClient.client().clientId().value(), verifierPost);
            HttpResponse<String> postExchangeRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(formEncode(Map.of(
                        "grant_type", "authorization_code",
                        "code", codePost,
                        "redirect_uri", REDIRECT_URI,
                        "code_verifier", verifierPost,
                        "resource", PUBLIC_URL,
                        "client_id", postClient.client().clientId().value(),
                        "client_secret", postClient.oneTimeClientSecret()
                    ))))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(postExchangeRes.statusCode()).isEqualTo(200);
            String firstPostRefresh = json.readTree(postExchangeRes.body()).path("refresh_token").asString();
            assertThat(firstPostRefresh).isNotBlank();

            HttpResponse<String> refreshRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(formEncode(Map.of(
                        "grant_type", "refresh_token",
                        "refresh_token", firstPostRefresh,
                        "resource", PUBLIC_URL,
                        "client_id", postClient.client().clientId().value(),
                        "client_secret", postClient.oneTimeClientSecret()
                    ))))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(refreshRes.statusCode()).isEqualTo(200);
            String rotatedPostRefresh = json.readTree(refreshRes.body()).path("refresh_token").asString();
            assertThat(rotatedPostRefresh).isNotBlank().isNotEqualTo(firstPostRefresh);

            OAuthFamilyId postFamilyId = repo.activeFamilyForClient(postClient.client().clientId());
            assertThat(postFamilyId).isNotNull();
            HttpResponse<String> revokePostRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/revoke"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(formEncode(Map.of(
                        "token", rotatedPostRefresh,
                        "client_id", postClient.client().clientId().value(),
                        "client_secret", postClient.oneTimeClientSecret()
                    ))))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(revokePostRes.statusCode()).isEqualTo(200);
            assertThat(repo.isTokenFamilyActive(postFamilyId, NOW)).isFalse();

            HttpResponse<String> afterRevokeRefresh = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(formEncode(Map.of(
                        "grant_type", "refresh_token",
                        "refresh_token", rotatedPostRefresh,
                        "client_id", postClient.client().clientId().value(),
                        "client_secret", postClient.oneTimeClientSecret(),
                        "resource", PUBLIC_URL
                    ))))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(afterRevokeRefresh.statusCode()).isEqualTo(400);
            assertThat(json.readTree(afterRevokeRefresh.body()).path("error").asString()).isEqualTo("invalid_grant");

            // 4. Duplicate form parameters on /oauth/token and /oauth/revoke -> 400 invalid_request
            String dupCode = issueAuthorizationCode(basicClient.client().clientId().value(), verifierBasic);
            HttpResponse<String> dupGrantRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "grant_type=authorization_code&grant_type=refresh_token&code=" + urlEncode(dupCode)
                            + "&redirect_uri=" + urlEncode(REDIRECT_URI)
                            + "&code_verifier=" + urlEncode(verifierBasic)
                            + "&resource=" + urlEncode(PUBLIC_URL)
                    ))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(dupGrantRes.statusCode()).isEqualTo(400);
            assertThat(json.readTree(dupGrantRes.body()).path("error").asString()).isEqualTo("invalid_request");

            HttpResponse<String> dupRevokeRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/revoke"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString("token=a&token=b"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(dupRevokeRes.statusCode()).isEqualTo(400);
            assertThat(json.readTree(dupRevokeRes.body()).path("error").asString()).isEqualTo("invalid_request");

            // 5. Query string on /oauth/token -> 400 invalid_request
            HttpResponse<String> queryRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/token?grant_type=authorization_code"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(""))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(queryRes.statusCode()).isEqualTo(400);
            assertThat(json.readTree(queryRes.body()).path("error").asString()).isEqualTo("invalid_request");

            // 6. /oauth/register rejects duplicate JSON keys and accepts valid metadata
            HttpResponse<String> dupJsonRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/register"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"client_name\":\"first\",\"client_name\":\"second\",\"redirect_uris\":[\"http://127.0.0.1/dcr\"],\"token_endpoint_auth_method\":\"none\"}"
                    ))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(dupJsonRes.statusCode()).isEqualTo(400);
            assertThat(json.readTree(dupJsonRes.body()).path("error").asString()).isEqualTo("invalid_client_metadata");

            HttpResponse<String> validDcrRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/register"))
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"client_name\":\"Tomcat DCR\",\"redirect_uris\":[\"http://127.0.0.1/dcr\"],\"token_endpoint_auth_method\":\"none\"}"
                    ))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(validDcrRes.statusCode()).isEqualTo(201);
            assertThat(json.readTree(validDcrRes.body()).path("client_id").asString()).isNotBlank();

            // 7. Multiple Origin headers are rejected fail-closed with 403 ORIGIN_REJECTED on both OAuth and MCP chains
            HttpResponse<String> dualOriginOAuth = http.send(
                HttpRequest.newBuilder(uri("/oauth/token"))
                    .header(HttpHeaders.ORIGIN, ADMIN_ORIGIN)
                    .header(HttpHeaders.ORIGIN, "https://evil.example")
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=authorization_code"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(dualOriginOAuth.statusCode()).isEqualTo(403);
            assertThat(json.readTree(dualOriginOAuth.body()).path("code").asString()).isEqualTo("ORIGIN_REJECTED");

            HttpResponse<String> dualOriginMcp = http.send(
                HttpRequest.newBuilder(uri("/mcp"))
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                    .header(HttpHeaders.ORIGIN, ADMIN_ORIGIN)
                    .header(HttpHeaders.ORIGIN, "https://evil.example")
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(dualOriginMcp.statusCode()).isEqualTo(403);
            assertThat(json.readTree(dualOriginMcp.body()).path("code").asString()).isEqualTo("ORIGIN_REJECTED");

            // 8. Malformed percent-encoding and invalid UTF-8 on /oauth/token and /oauth/revoke -> 400 invalid_request
            String badPctCode = issueAuthorizationCode(basicClient.client().clientId().value(), verifierBasic);
            for (String malformedTokenBody : List.of(
                "grant_type=authorization_code&grant_type=bad%GG&code=" + urlEncode(badPctCode)
                    + "&redirect_uri=" + urlEncode(REDIRECT_URI)
                    + "&code_verifier=" + urlEncode(verifierBasic)
                    + "&resource=" + urlEncode(PUBLIC_URL),
                "grant_type=authorization_code&grant_type=x%2&code=" + urlEncode(badPctCode)
                    + "&redirect_uri=" + urlEncode(REDIRECT_URI)
                    + "&code_verifier=" + urlEncode(verifierBasic)
                    + "&resource=" + urlEncode(PUBLIC_URL),
                "grant_type=%FF&code=" + urlEncode(badPctCode)
                    + "&redirect_uri=" + urlEncode(REDIRECT_URI)
                    + "&code_verifier=" + urlEncode(verifierBasic)
                    + "&resource=" + urlEncode(PUBLIC_URL)
            )) {
                HttpResponse<String> badPctRes = http.send(
                    HttpRequest.newBuilder(uri("/oauth/token"))
                        .header(HttpHeaders.AUTHORIZATION, basicAuth)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                        .POST(HttpRequest.BodyPublishers.ofString(malformedTokenBody))
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertThat(badPctRes.statusCode()).isEqualTo(400);
                assertThat(badPctRes.headers().firstValue(HttpHeaders.CACHE_CONTROL)).contains("no-store");
                assertThat(badPctRes.headers().firstValue(HttpHeaders.PRAGMA)).contains("no-cache");
                assertThat(json.readTree(badPctRes.body()).path("error").asString()).isEqualTo("invalid_request");
            }

            HttpResponse<String> badPctRevokeRes = http.send(
                HttpRequest.newBuilder(uri("/oauth/revoke"))
                    .header(HttpHeaders.AUTHORIZATION, basicAuth)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                    .POST(HttpRequest.BodyPublishers.ofString("token=bad%GG"))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertThat(badPctRevokeRes.statusCode()).isEqualTo(400);
            assertThat(badPctRevokeRes.headers().firstValue(HttpHeaders.CACHE_CONTROL)).contains("no-store");
            assertThat(badPctRevokeRes.headers().firstValue(HttpHeaders.PRAGMA)).contains("no-cache");
            assertThat(json.readTree(badPctRevokeRes.body()).path("error").asString()).isEqualTo("invalid_request");

            // 9. Comma-combined, blank, whitespace-containing, and unknown Sec-Fetch-Site headers are rejected on /health and /mcp
            for (String badSecFetch : List.of(
                "same-origin, cross-site",
                "cross-site, same-origin",
                "",
                "same-origin cross-site",
                "unknown"
            )) {
                HttpResponse<String> badHealth = http.send(
                    HttpRequest.newBuilder(uri("/health"))
                        .header("Sec-Fetch-Site", badSecFetch)
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertThat(badHealth.statusCode()).as("/health Sec-Fetch-Site=%s", badSecFetch).isEqualTo(403);
                assertThat(json.readTree(badHealth.body()).path("code").asString()).isEqualTo("ORIGIN_REJECTED");

                HttpResponse<String> badMcp = http.send(
                    HttpRequest.newBuilder(uri("/mcp"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                        .header("Sec-Fetch-Site", badSecFetch)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertThat(badMcp.statusCode()).as("/mcp Sec-Fetch-Site=%s", badSecFetch).isEqualTo(403);
                assertThat(json.readTree(badMcp.body()).path("code").asString()).isEqualTo("ORIGIN_REJECTED");
            }

            String mcpInitBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"tomcat-test\",\"version\":\"1.0\"}}}";
            for (String allowedSecFetch : List.of("same-origin", "same-site", "none")) {
                HttpResponse<String> okHealth = http.send(
                    HttpRequest.newBuilder(uri("/health"))
                        .header("Sec-Fetch-Site", allowedSecFetch)
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertThat(okHealth.statusCode()).as("/health Sec-Fetch-Site=%s", allowedSecFetch).isEqualTo(200);

                HttpResponse<String> okMcp = http.send(
                    HttpRequest.newBuilder(uri("/mcp"))
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + MCP_TOKEN)
                        .header("Sec-Fetch-Site", allowedSecFetch)
                        .header(HttpHeaders.ACCEPT, "application/json, text/event-stream")
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .POST(HttpRequest.BodyPublishers.ofString(mcpInitBody))
                        .build(),
                    HttpResponse.BodyHandlers.ofString()
                );
                assertThat(okMcp.statusCode()).as("/mcp Sec-Fetch-Site=%s", allowedSecFetch).isEqualTo(200);
            }
        }
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    private String issueAuthorizationCode(String clientId, String codeVerifier) throws Exception {
        String challenge = pkceS256(codeVerifier);
        HandoffResult handoff = consentService.createHandoff(new AuthorizeRequest(
            clientId, REDIRECT_URI, "code", challenge, "S256", PUBLIC_URL, "mcp:tools offline_access", "st-e2e"
        ));
        assertThat(handoff).isInstanceOf(HandoffResult.Created.class);
        String rawHandoff = ((HandoffResult.Created) handoff).rawHandoffToken();
        String consentId = consentService.currentConsent(rawHandoff).orElseThrow().consentId();
        ConsentDecisionResult decision = consentService.decideConsent(rawHandoff, consentId, true, "oauth:tomcat-e2e", "owner");
        assertThat(decision).isInstanceOf(ConsentDecisionResult.Redirect.class);
        String redirectUrl = ((ConsentDecisionResult.Redirect) decision).redirectUrl();
        return extractCodeParam(redirectUrl);
    }

    private static String pkceS256(String verifier) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String extractCodeParam(String url) {
        String query = URI.create(url).getRawQuery();
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && "code".equals(parts[0])) {
                return parts[1];
            }
        }
        throw new IllegalStateException("Missing query param code in " + url);
    }

    private static String formEncode(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        return sb.toString();
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static final class InMemoryOAuthRepository implements OAuthRepository {
        final Map<OAuthClientId, ClientRow> clients = new LinkedHashMap<>();
        final Map<OAuthAuthCodeId, AuthCodeRow> authCodes = new LinkedHashMap<>();
        final Map<OAuthFamilyId, TokenFamilyRow> families = new LinkedHashMap<>();
        final Map<String, RefreshTokenRow> refreshTokens = new LinkedHashMap<>();
        final Map<OAuthKeyId, SigningKeyRow> keys = new LinkedHashMap<>();

        OAuthFamilyId activeFamilyForClient(OAuthClientId clientId) {
            return families.values().stream()
                .filter(f -> clientId.equals(f.clientId()) && f.isActiveAt(NOW))
                .map(TokenFamilyRow::familyId)
                .findFirst()
                .orElse(null);
        }

        @Override public List<SigningKeyRow> listSigningKeys() { return List.copyOf(keys.values()); }
        @Override public Optional<SigningKeyRow> findSigningKey(OAuthKeyId keyId) { return Optional.ofNullable(keys.get(keyId)); }
        @Override public void insertSigningKey(SigningKeyRow row) { keys.put(row.keyId(), row); }
        @Override public int markSigningKeyVerifyOnly(OAuthKeyId keyId, Instant retireRequestedAt) { return 0; }
        @Override public int markSigningKeyRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public int markSigningKeyForceRetired(OAuthKeyId keyId, Instant retiredAt) { return 0; }
        @Override public List<OAuthKeyId> findVerifyOnlyKeysReadyToRetire(Instant retireRequestedBefore, int limit) { return List.of(); }

        @Override public List<ClientRow> listClients() { return List.copyOf(clients.values()); }
        @Override public Optional<ClientRow> findClient(OAuthClientId clientId) { return Optional.ofNullable(clients.get(clientId)); }
        @Override public long countActiveDcrClients() {
            return clients.values().stream()
                .filter(c -> c.registrationKind() == OAuthRegistrationKind.DCR && !c.isRevoked())
                .count();
        }
        @Override public void insertClient(ClientRow client) { clients.put(client.clientId(), client); }
        @Override public int updateManualClient(OAuthClientId clientId, String clientName, List<String> redirectUris) { return 0; }
        @Override public int revokeClient(OAuthClientId clientId, Instant revokedAt, String revokedBy) { return 0; }

        @Override public long countPendingHandoffsByClient(OAuthClientId clientId, Instant now) {
            return authCodes.values().stream()
                .filter(r -> clientId.equals(r.clientId()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now))
                .count();
        }
        @Override public List<String> findUnusedDcrClientIdsToRevoke(Instant createdBefore, Instant now, int limit) { return List.of(); }
        @Override public long countPendingHandoffs(Instant now) {
            return authCodes.values().stream()
                .filter(r -> r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now))
                .count();
        }
        @Override public void insertHandoff(AuthCodeRow row) { authCodes.put(row.id(), row); }
        @Override public Optional<AuthCodeRow> findAuthCodeByHandoffHash(String handoffHash) {
            return authCodes.values().stream().filter(r -> handoffHash.equals(r.handoffHash())).findFirst();
        }
        @Override public boolean existsUnconsumedHandoff(String handoffHash, Instant now) {
            return authCodes.values().stream()
                .anyMatch(r -> handoffHash.equals(r.handoffHash()) && r.handedOffAt() == null && r.handoffExpiresAt().isAfter(now));
        }
        @Override public Optional<AuthCodeRow> findAuthCodeByCodeHash(String codeHash) {
            return authCodes.values().stream().filter(r -> codeHash.equals(r.codeHash())).findFirst();
        }
        @Override public Optional<AuthCodeRow> findAuthCodeById(OAuthAuthCodeId id) { return Optional.ofNullable(authCodes.get(id)); }
        @Override public int consumeHandoffAndIssueCode(String handoffHash, Instant now, String codeHash, String ownerId, String approvedBy, Instant codeExpiresAt) {
            AuthCodeRow r = findAuthCodeByHandoffHash(handoffHash).orElse(null);
            if (r == null || r.handedOffAt() != null || !r.handoffExpiresAt().isAfter(now)) {
                return 0;
            }
            authCodes.put(r.id(), new AuthCodeRow(
                r.id(), r.handoffHash(), codeHash, r.clientId(), ownerId, approvedBy, r.redirectUri(), r.clientState(),
                r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), now, codeExpiresAt, null, null
            ));
            return 1;
        }
        @Override public int consumeHandoffDenied(String handoffHash, Instant now, String deniedBy) { return 0; }
        @Override public int consumeAuthCode(OAuthAuthCodeId id, Instant now, OAuthFamilyId familyId) {
            AuthCodeRow r = authCodes.get(id);
            if (r == null || r.codeHash() == null || r.consumedAt() != null || !r.expiresAt().isAfter(now)) {
                return 0;
            }
            authCodes.put(id, new AuthCodeRow(
                r.id(), r.handoffHash(), r.codeHash(), r.clientId(), r.ownerId(), r.approvedBy(), r.redirectUri(), r.clientState(),
                r.codeChallenge(), r.resourceUri(), r.grantedScopes(), r.issuedAt(), r.handoffExpiresAt(), r.handedOffAt(), r.expiresAt(), now, familyId.value()
            ));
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
            if (f == null) {
                return 0;
            }
            families.put(familyId, new TokenFamilyRow(
                f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(),
                f.createdAt(), refreshedAt, newExpiresAt, f.revokedAt(), f.revokedBy(), f.revocationReason()
            ));
            return 1;
        }
        @Override public int revokeTokenFamily(OAuthFamilyId familyId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) {
            TokenFamilyRow f = families.get(familyId);
            if (f == null || f.revokedAt() != null) {
                return 0;
            }
            families.put(familyId, new TokenFamilyRow(
                f.familyId(), f.clientId(), f.ownerId(), f.resourceUri(), f.grantedScopes(), f.approvedBy(),
                f.createdAt(), f.refreshedAt(), f.expiresAt(), revokedAt, revokedBy, reason
            ));
            return 1;
        }
        @Override public int revokeAllTokenFamilies(Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public int denyAllPendingHandoffs(Instant now, String deniedBy) { return 0; }
        @Override public int revokeTokenFamiliesByClient(OAuthClientId clientId, Instant revokedAt, String revokedBy, OAuthRevocationReason reason) { return 0; }
        @Override public void insertRefreshToken(RefreshTokenRow row) { refreshTokens.put(row.tokenHash(), row); }
        @Override public Optional<RefreshTokenRow> findRefreshToken(String tokenHash) { return Optional.ofNullable(refreshTokens.get(tokenHash)); }
        @Override public int rotateRefreshTokenIfActive(String tokenHash, Instant now) {
            RefreshTokenRow r = refreshTokens.get(tokenHash);
            if (r == null || r.rotatedAt() != null) {
                return 0;
            }
            TokenFamilyRow f = families.get(r.familyId());
            if (f == null || !f.isActiveAt(now)) {
                return 0;
            }
            refreshTokens.put(tokenHash, new RefreshTokenRow(r.tokenHash(), r.familyId(), r.issuedAt(), now));
            return 1;
        }
        @Override public List<String> findPrunableRefreshTokenHashes(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteRefreshTokensByHashes(List<String> hashes) { return 0; }
        @Override public List<String> findPrunableTokenFamilyIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteTokenFamiliesByIds(List<String> familyIds) { return 0; }
        @Override public List<String> findPrunableAuthCodeIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteAuthCodesByIds(List<String> ids) { return 0; }
        @Override public List<String> findPrunableUnusedDcrClientIds(Instant cutoff, int limit) { return List.of(); }
        @Override public int deleteClientById(String clientId) { return 0; }
    }
}
