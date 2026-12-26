package io.github.jaeseongs95.opermand.web.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenStore;
import io.github.jaeseongs95.opermand.app.session.InMemoryAdminSessionStore;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.device.DeviceToken;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;
import io.github.jaeseongs95.opermand.domain.device.DeviceTokenSummary;
import io.github.jaeseongs95.opermand.domain.device.IssuedDeviceToken;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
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
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;
import io.github.jaeseongs95.opermand.web.security.AdminPersistentSessionService;
import io.github.jaeseongs95.opermand.web.security.AdminPrincipal;
import io.github.jaeseongs95.opermand.web.security.BrowserSessionAdapter;
import io.github.jaeseongs95.opermand.web.security.WebSecuritySettings;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/** Unit tests covering every validation, body-reading, target-resolution, and re-verification branch of {@link AdminRequestHelper}. */
@VeridgerKind("SEC")
class AdminRequestHelperTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final String ADMIN_TOKEN = "adm_secret_token_for_helper_test_0123456789";

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Digester digester = new Sha256Digester();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0295")
    @Test
    @DisplayName("requirePrincipal, ownerIdOf, and reverifyPrincipal validate OwnerToken, Device, and OwnerSession principals")
    void principalAndReverificationPaths() {
        InMemoryDeviceStore store = new InMemoryDeviceStore();
        DeviceTokenService deviceService = new DeviceTokenService(store, _ -> { }, digester, clock, new java.security.SecureRandom());
        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(clock);
        AdminRequestHelper helper = helperWith(List.of(), TargetLookup.NotRegistered::new, deviceService, sessionAdapter);

        assertThatThrownBy(() -> helper.requirePrincipal(null))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("UNAUTHENTICATED");

        TestingAuthenticationToken unauth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null);
        unauth.setAuthenticated(false);
        assertAdminApiError(() -> helper.requirePrincipal(unauth), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        TestingAuthenticationToken wrongPrincipal = new TestingAuthenticationToken("not-a-principal", null, "ROLE_OWNER");
        wrongPrincipal.setAuthenticated(true);
        assertAdminApiError(() -> helper.requirePrincipal(wrongPrincipal), HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        // OwnerToken reverify success & failure
        TestingAuthenticationToken ownerTokenAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerToken(), null, "ROLE_OWNER");
        ownerTokenAuth.setAuthenticated(true);
        assertThat(helper.ownerIdOf(ownerTokenAuth).value()).isEqualTo("owner");

        MockHttpServletRequest ownerReq = new MockHttpServletRequest();
        ownerReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN);
        assertThat(helper.reverifyPrincipal(ownerReq, ownerTokenAuth, "OWNER_REAUTH_REQUIRED")).isInstanceOf(AdminPrincipal.OwnerToken.class);

        MockHttpServletRequest duplicateAuthReq = new MockHttpServletRequest();
        duplicateAuthReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + ADMIN_TOKEN);
        duplicateAuthReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer second-token-00000000");
        assertAdminApiError(() -> helper.reverifyPrincipal(duplicateAuthReq, ownerTokenAuth, "OWNER_REAUTH_REQUIRED"),
            HttpStatus.UNAUTHORIZED, "OWNER_REAUTH_REQUIRED");

        HttpServletRequest nullEnumAuthReq = new HttpServletRequestWrapper(new MockHttpServletRequest()) {
            @Override
            public Enumeration<String> getHeaders(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? null : super.getHeaders(name);
            }

            @Override
            public String getHeader(String name) {
                return HttpHeaders.AUTHORIZATION.equalsIgnoreCase(name) ? "Bearer " + ADMIN_TOKEN : super.getHeader(name);
            }
        };
        assertThat(helper.reverifyPrincipal(nullEnumAuthReq, ownerTokenAuth, "OWNER_REAUTH_REQUIRED"))
            .isInstanceOf(AdminPrincipal.OwnerToken.class);

        MockHttpServletRequest badOwnerReq = new MockHttpServletRequest();
        badOwnerReq.addHeader(HttpHeaders.AUTHORIZATION, "Basic abc");
        assertAdminApiError(() -> helper.reverifyPrincipal(badOwnerReq, ownerTokenAuth, "OWNER_REAUTH_REQUIRED"),
            HttpStatus.UNAUTHORIZED, "OWNER_REAUTH_REQUIRED");

        MockHttpServletRequest emptyBearerReq = new MockHttpServletRequest();
        emptyBearerReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer   ");
        assertAdminApiError(() -> helper.reverifyPrincipal(emptyBearerReq, ownerTokenAuth, "OWNER_REAUTH_REQUIRED"),
            HttpStatus.UNAUTHORIZED, "OWNER_REAUTH_REQUIRED");

        // Device reverify valid, wrong token id, and revoked
        IssuedDeviceToken issued1 = deviceService.issue("dev1", "owner");
        IssuedDeviceToken issued2 = deviceService.issue("dev2", "owner");
        TestingAuthenticationToken devAuth = new TestingAuthenticationToken(new AdminPrincipal.Device(issued1.id(), "dev1"), null, "ROLE_DEVICE");
        devAuth.setAuthenticated(true);

        MockHttpServletRequest devReq = new MockHttpServletRequest();
        devReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + issued1.token());
        assertThat(helper.reverifyPrincipal(devReq, devAuth, "ARTIFACT_AUTHORIZATION_CHANGED")).isInstanceOf(AdminPrincipal.Device.class);

        MockHttpServletRequest wrongDevReq = new MockHttpServletRequest();
        wrongDevReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + issued2.token());
        assertAdminApiError(() -> helper.reverifyPrincipal(wrongDevReq, devAuth, "ARTIFACT_AUTHORIZATION_CHANGED"),
            HttpStatus.UNAUTHORIZED, "ARTIFACT_AUTHORIZATION_CHANGED");

        deviceService.revoke(issued1.id(), "owner");
        assertAdminApiError(() -> helper.reverifyPrincipal(devReq, devAuth, "ARTIFACT_AUTHORIZATION_CHANGED"),
            HttpStatus.UNAUTHORIZED, "ARTIFACT_AUTHORIZATION_CHANGED");

        // OwnerSession reverify valid, missing session, and unauthenticated session
        TestingAuthenticationToken sessAuth = new TestingAuthenticationToken(new AdminPrincipal.OwnerSession("sub-1"), null, "ROLE_OWNER");
        sessAuth.setAuthenticated(true);
        MockHttpServletRequest noSessReq = new MockHttpServletRequest();
        assertAdminApiError(() -> helper.reverifyPrincipal(noSessReq, sessAuth, "OWNER_REAUTH_REQUIRED"),
            HttpStatus.UNAUTHORIZED, "OWNER_REAUTH_REQUIRED");

        MockHttpServletRequest validSessReq = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        sessionAdapter.markAuthenticated(session);
        validSessReq.setSession(session);
        assertThat(helper.reverifyPrincipal(validSessReq, sessAuth, "OWNER_REAUTH_REQUIRED")).isInstanceOf(AdminPrincipal.OwnerSession.class);

        // OidcUser with ROLE_OWNER and valid sub resolves to OwnerSession and reverifies active HttpSession
        OidcIdToken validIdToken = OidcIdToken.withTokenValue("id-token-1")
            .claim("sub", " oidc-owner-1 ")
            .issuedAt(NOW)
            .expiresAt(NOW.plusSeconds(300))
            .build();
        OidcUser oidcOwner = new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_OWNER")), validIdToken, "sub");
        TestingAuthenticationToken oidcAuth = new TestingAuthenticationToken(oidcOwner, null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        oidcAuth.setAuthenticated(true);
        assertThat(helper.requirePrincipal(oidcAuth)).isEqualTo(new AdminPrincipal.OwnerSession("oidc-owner-1"));
        assertThat(helper.deviceOwnerOrNull(oidcAuth)).isNull();
        assertThat(helper.ownerIdOf(oidcAuth).value()).isEqualTo("owner");
        assertThat(helper.reverifyPrincipal(validSessReq, oidcAuth, "OWNER_REAUTH_REQUIRED"))
            .isEqualTo(new AdminPrincipal.OwnerSession("oidc-owner-1"));
        assertThatThrownBy(() -> helper.reverifyPrincipal(noSessReq, oidcAuth, "OWNER_REAUTH_REQUIRED"))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("OWNER_REAUTH_REQUIRED");

        // OidcUser without ROLE_OWNER or with blank sub is rejected with UNAUTHENTICATED
        TestingAuthenticationToken oidcNoOwnerRole = new TestingAuthenticationToken(oidcOwner, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        oidcNoOwnerRole.setAuthenticated(true);
        assertThatThrownBy(() -> helper.requirePrincipal(oidcNoOwnerRole))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("UNAUTHENTICATED");

        // Persistent session family revocation is checked live against AdminPersistentSessionService during reverifyPrincipal
        InMemoryAdminSessionStore persistentStore = new InMemoryAdminSessionStore();
        WebSecuritySettings persistentSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test", "", "", null, "", null, "", "", false
        );
        AdminPersistentSessionService persistentService = new AdminPersistentSessionService(
            persistentSettings,
            persistentStore,
            clock,
            new io.github.jaeseongs95.opermand.app.session.AdminSessionPruneService(persistentStore, new org.springframework.transaction.PlatformTransactionManager() {
                @Override public org.springframework.transaction.@NonNull TransactionStatus getTransaction(org.springframework.transaction.TransactionDefinition def) {
                    return new org.springframework.transaction.support.SimpleTransactionStatus();
                }
                @Override public void commit(org.springframework.transaction.@NonNull TransactionStatus status) { }
                @Override public void rollback(org.springframework.transaction.@NonNull TransactionStatus status) { }
            })
        );
        AdminRequestHelper helperWithPersistent = new AdminRequestHelper(
            mapper,
            deviceService,
            sessionAdapter,
            persistentSettings,
            List::of,
            TargetLookup.NotRegistered::new,
            persistentService
        );
        MockHttpServletRequest persistentReq = new MockHttpServletRequest("POST", "/login/token");
        var issuedFamily = persistentService.issueSession(persistentReq, new MockHttpServletResponse(), "token-owner", AdminAuthMode.TOKEN, NOW);
        persistentReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, issuedFamily);
        assertThat(helperWithPersistent.reverifyPrincipal(persistentReq, sessAuth, "OWNER_REAUTH_REQUIRED"))
            .isInstanceOf(AdminPrincipal.OwnerSession.class);
        // Step-up check against persistent AdminSessionFamily: fresh passes, stale throws OWNER_REAUTH_REQUIRED
        helperWithPersistent.requireStepUp(persistentReq, sessAuth);
        var staleFamily = persistentService.issueSession(
            new MockHttpServletRequest("POST", "/login/token"),
            new MockHttpServletResponse(),
            "token-owner",
            AdminAuthMode.TOKEN,
            NOW.minusSeconds(3600)
        );
        MockHttpServletRequest staleFamReq = new MockHttpServletRequest("POST", "/api/rules");
        staleFamReq.setAttribute(AdminPersistentSessionService.REQ_ATTR_SESSION, staleFamily);
        assertThatThrownBy(() -> helperWithPersistent.requireStepUp(staleFamReq, sessAuth))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("OWNER_REAUTH_REQUIRED");

        // OperatorToken and ViewerToken reverifyPrincipal match & mismatch boundaries
        WebSecuritySettings tieredSec = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test", "", "", null, "",
            null, "", "", false, true, false,
            SecretValue.of("viewer-token-1234567"), SecretValue.of("operator-token-12345"),
            java.time.Duration.ofMinutes(15), java.util.Map.of(), java.time.Duration.ofMinutes(30), java.time.Duration.ofHours(24)
        );
        AdminRequestHelper tieredHelper = new AdminRequestHelper(
            mapper, deviceService, sessionAdapter, tieredSec, List::of, TargetLookup.NotRegistered::new
        );
        TestingAuthenticationToken opAuth = new TestingAuthenticationToken(new AdminPrincipal.OperatorToken(), null, List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
        opAuth.setAuthenticated(true);
        MockHttpServletRequest opReqOk = new MockHttpServletRequest();
        opReqOk.addHeader(HttpHeaders.AUTHORIZATION, "Bearer operator-token-12345");
        assertThat(tieredHelper.reverifyPrincipal(opReqOk, opAuth, "UNAUTHENTICATED")).isInstanceOf(AdminPrincipal.OperatorToken.class);
        assertAdminApiError(() -> tieredHelper.reverifyPrincipal(new MockHttpServletRequest(), opAuth, "UNAUTHENTICATED"),
            HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        TestingAuthenticationToken viewAuth = new TestingAuthenticationToken(new AdminPrincipal.ViewerToken(), null, List.of(new SimpleGrantedAuthority("ROLE_VIEWER")));
        viewAuth.setAuthenticated(true);
        MockHttpServletRequest viewReqOk = new MockHttpServletRequest();
        viewReqOk.addHeader(HttpHeaders.AUTHORIZATION, "Bearer viewer-token-1234567");
        assertThat(tieredHelper.reverifyPrincipal(viewReqOk, viewAuth, "UNAUTHENTICATED")).isInstanceOf(AdminPrincipal.ViewerToken.class);
        assertAdminApiError(() -> tieredHelper.reverifyPrincipal(new MockHttpServletRequest(), viewAuth, "UNAUTHENTICATED"),
            HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        persistentService.revokeFamily(issuedFamily.familyId(), null);
        assertThatThrownBy(() -> helperWithPersistent.reverifyPrincipal(persistentReq, sessAuth, "OWNER_REAUTH_REQUIRED"))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("OWNER_REAUTH_REQUIRED");

        AdminRequestHelper helperNullProvider = new AdminRequestHelper(
            mapper,
            deviceService,
            sessionAdapter,
            persistentSettings,
            List::of,
            TargetLookup.NotRegistered::new,
            (org.springframework.beans.factory.ObjectProvider<AdminPersistentSessionService>) null
        );
        // Fail closed when a persistent session record is attached without an injected AdminPersistentSessionService.
        assertAdminApiError(() -> helperNullProvider.reverifyPrincipal(persistentReq, sessAuth, "OWNER_REAUTH_REQUIRED"),
            HttpStatus.UNAUTHORIZED, "OWNER_REAUTH_REQUIRED");

        OidcIdToken blankSubToken = OidcIdToken.withTokenValue("id-token-2")
            .claim("sub", "   ")
            .issuedAt(NOW)
            .expiresAt(NOW.plusSeconds(300))
            .build();
        OidcUser blankSubUser = new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_OWNER")), blankSubToken, "sub");
        TestingAuthenticationToken blankSubAuth = new TestingAuthenticationToken(blankSubUser, null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        blankSubAuth.setAuthenticated(true);
        assertThatThrownBy(() -> helper.requirePrincipal(blankSubAuth))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("UNAUTHENTICATED");

        OidcIdToken missingSubToken = OidcIdToken.withTokenValue("id-token-3")
            .claim("iss", "https://idp.example")
            .issuedAt(NOW)
            .expiresAt(NOW.plusSeconds(300))
            .build();
        OidcUser missingSubUser = new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_OWNER")), missingSubToken, "iss");
        TestingAuthenticationToken missingSubAuth = new TestingAuthenticationToken(missingSubUser, null, List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        missingSubAuth.setAuthenticated(true);
        assertThatThrownBy(() -> helper.requirePrincipal(missingSubAuth))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("UNAUTHENTICATED");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0296")
    @Test
    @DisplayName("query string, Content-Type, Content-Encoding, bounded body, UTF-8 JSON, keys, and waitMs validations")
    void requestParsingAndValidationPaths() {
        AdminRequestHelper helper = defaultHelper(List.of(), TargetLookup.NotRegistered::new);

        // requireNoQueryString
        MockHttpServletRequest clean = new MockHttpServletRequest();
        helper.requireNoQueryString(clean, "BAD_Q");
        MockHttpServletRequest withQuery = new MockHttpServletRequest();
        withQuery.setQueryString("a=1");
        assertThatThrownBy(() -> helper.requireNoQueryString(withQuery, "BAD_Q"))
            .isInstanceOf(AdminApiException.class).extracting(e -> ((AdminApiException) e).code()).isEqualTo("BAD_Q");

        // validateAllowedSingleParams
        MockHttpServletRequest singleParam = new MockHttpServletRequest();
        singleParam.addParameter("limit", "10");
        helper.validateAllowedSingleParams(singleParam, Set.of("limit"), "BAD_P");
        singleParam.addParameter("limit", "20");
        assertAdminApiError(() -> helper.validateAllowedSingleParams(singleParam, Set.of("limit"), "BAD_P"),
            HttpStatus.BAD_REQUEST, "BAD_P");
        MockHttpServletRequest unknownParam = new MockHttpServletRequest();
        unknownParam.addParameter("extra", "1");
        assertAdminApiError(() -> helper.validateAllowedSingleParams(unknownParam, Set.of("limit"), "BAD_P"),
            HttpStatus.BAD_REQUEST, "BAD_P");

        // requireContentTypeAndEncoding (exact & non-exact + identity / gzip / null)
        MockHttpServletRequest exactOk = new MockHttpServletRequest();
        exactOk.setContentType("application/json");
        exactOk.addHeader(HttpHeaders.CONTENT_ENCODING, "identity");
        helper.requireContentTypeAndEncoding(exactOk, "application/json", true, "JSON_REQUIRED");

        MockHttpServletRequest exactWithCharset = new MockHttpServletRequest();
        exactWithCharset.setContentType("application/json; charset=utf-8");
        helper.requireContentTypeAndEncoding(exactWithCharset, "application/json", false, "JSON_REQUIRED");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(exactWithCharset, "application/json", true, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest nonExactBad = new MockHttpServletRequest();
        nonExactBad.setContentType("text/plain; charset=utf-8");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(nonExactBad, "application/json", false, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest noContentType = new MockHttpServletRequest();
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(noContentType, "application/json", false, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest gzipEnc = new MockHttpServletRequest();
        gzipEnc.setContentType("application/json");
        gzipEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(gzipEnc, "application/json", true, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest multiEnc = new MockHttpServletRequest();
        multiEnc.setContentType("application/json");
        multiEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "identity");
        multiEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(multiEnc, "application/json", true, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest dupIdentityEnc = new MockHttpServletRequest();
        dupIdentityEnc.setContentType("application/json");
        dupIdentityEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "identity");
        dupIdentityEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "identity");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(dupIdentityEnc, "application/json", true, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        MockHttpServletRequest ctrlEnc = new MockHttpServletRequest();
        ctrlEnc.setContentType("application/json");
        ctrlEnc.addHeader(HttpHeaders.CONTENT_ENCODING, "identity\u202E");
        assertAdminApiError(() -> helper.requireContentTypeAndEncoding(ctrlEnc, "application/json", true, "JSON_REQUIRED"),
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");

        // Duplicate Content-Type headers via HttpServletRequestWrapper (MockHttpServletRequest.addHeader overwrites Content-Type) -> 415
        for (List<String> dupValues : List.of(
            List.of("application/json", "text/plain"),
            List.of("application/json", "application/json")
        )) {
            HttpServletRequest dupCt = requestWithDuplicateContentType(dupValues);
            assertThat(Collections.list(dupCt.getHeaders(HttpHeaders.CONTENT_TYPE))).hasSize(2);
            assertAdminApiError(() -> helper.requireContentTypeAndEncoding(dupCt, "application/json", false, "JSON_REQUIRED"),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");
            assertAdminApiError(() -> helper.requireContentTypeAndEncoding(dupCt, "application/json", true, "JSON_REQUIRED"),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");
        }

        for (String badCt : List.of(
            "application/json; charset=iso-8859-1",
            "application/json; foo=bar",
            "application/json; charset=utf-8; foo=bar",
            "application/json;"
        )) {
            MockHttpServletRequest badCtReq = new MockHttpServletRequest();
            badCtReq.addHeader(HttpHeaders.CONTENT_TYPE, badCt);
            assertAdminApiError(() -> helper.requireContentTypeAndEncoding(badCtReq, "application/json", false, "JSON_REQUIRED"),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE, "JSON_REQUIRED");
        }

        // readBoundedBytes: Content-Length too large, stream too large, IOException
        MockHttpServletRequest bigHeader = new MockHttpServletRequest();
        bigHeader.setContent("123456".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> helper.readBoundedBytes(bigHeader, 4, "TOO_BIG"))
            .isInstanceOf(AdminApiException.class).extracting(e -> ((AdminApiException) e).code()).isEqualTo("TOO_BIG");

        MockHttpServletRequest streamExceeds = new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        streamExceeds.setContent("1234567890".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> helper.readBoundedBytes(streamExceeds, 4, "TOO_BIG"))
            .isInstanceOf(AdminApiException.class).extracting(e -> ((AdminApiException) e).code()).isEqualTo("TOO_BIG");

        MockHttpServletRequest failingStream = new MockHttpServletRequest() {
            @Override
            public long getContentLengthLong() {
                return -1L;
            }

            @Override
            public @NonNull ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("broken stream");
                    }

                    @Override
                    public boolean isFinished() {
                        return false;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener readListener) {
                    }
                };
            }
        };
        assertThatThrownBy(() -> helper.readBoundedBytes(failingStream, 64, "TOO_BIG"))
            .isInstanceOf(AdminApiException.class).extracting(e -> ((AdminApiException) e).code()).isEqualTo("INVALID_JSON");

        // readJsonObject: valid, malformed UTF-8, invalid JSON, array (not object)
        MockHttpServletRequest okJson = new MockHttpServletRequest();
        okJson.setContent("{\"a\":1,\"b\":2}".getBytes(StandardCharsets.UTF_8));
        JsonNode parsed = helper.readJsonObject(okJson, 64, "TOO_BIG", "BAD_JSON");
        helper.requireExactOrAllowedKeys(parsed, Set.of("a"), Set.of("b"), "BAD_FIELDS");
        assertAdminApiError(() -> helper.requireExactOrAllowedKeys(parsed, Set.of("a", "missing"), Set.of("b"), "BAD_FIELDS"),
            HttpStatus.BAD_REQUEST, "BAD_FIELDS");
        assertAdminApiError(() -> helper.requireExactOrAllowedKeys(parsed, Set.of("a"), Set.of(), "BAD_FIELDS"),
            HttpStatus.BAD_REQUEST, "BAD_FIELDS");

        MockHttpServletRequest badUtf8 = new MockHttpServletRequest();
        badUtf8.setContent(new byte[] {(byte) 0xFF, (byte) 0xFE});
        assertAdminApiError(() -> helper.readJsonObject(badUtf8, 64, "TOO_BIG", "BAD_JSON"),
            HttpStatus.BAD_REQUEST, "BAD_JSON");

        MockHttpServletRequest badJson = new MockHttpServletRequest();
        badJson.setContent("{broken".getBytes(StandardCharsets.UTF_8));
        assertAdminApiError(() -> helper.readJsonObject(badJson, 64, "TOO_BIG", "BAD_JSON"),
            HttpStatus.BAD_REQUEST, "BAD_JSON");

        MockHttpServletRequest jsonArray = new MockHttpServletRequest();
        jsonArray.setContent("[1,2]".getBytes(StandardCharsets.UTF_8));
        assertAdminApiError(() -> helper.readJsonObject(jsonArray, 64, "TOO_BIG", "BAD_JSON"),
            HttpStatus.BAD_REQUEST, "BAD_JSON");

        // Duplicate keys (top-level, nested, inner, unicode-escaped) and trailing tokens must fail closed
        for (String duplicateOrTrailing : List.of(
            "{\"a\":1,\"a\":2}",
            "{\"changes\":{\"SAFE\":\"1\"},\"changes\":{\"BRIDGE_OAUTH_ENABLED\":\"true\"}}",
            "{\"changes\":{\"BRIDGE_OAUTH_ENABLED\":\"true\",\"BRIDGE_OAUTH_ENABLED\":\"false\"}}",
            "{\"expectedVersion\":1,\"\\u0065xpectedVersion\":2}",
            "{\"a\":1} {}"
        )) {
            MockHttpServletRequest dupJsonReq = new MockHttpServletRequest();
            dupJsonReq.setContent(duplicateOrTrailing.getBytes(StandardCharsets.UTF_8));
            assertAdminApiError(() -> helper.readJsonObject(dupJsonReq, 256, "TOO_BIG", "BAD_JSON"),
                HttpStatus.BAD_REQUEST, "BAD_JSON");
            assertAdminApiError(() -> helper.parseJsonObject(duplicateOrTrailing, "BAD_JSON"),
                HttpStatus.BAD_REQUEST, "BAD_JSON");
        }
        JsonNode escapedValid = helper.parseJsonObject("{\"\\u0061\":1}", "BAD_JSON");
        assertThat(escapedValid.get("a").intValue()).isEqualTo(1);

        // parseWaitMs
        assertThat(helper.parseWaitMs(null, "BAD_WAIT")).isZero();
        assertThat(helper.parseWaitMs("0", "BAD_WAIT")).isZero();
        assertThat(helper.parseWaitMs("60000", "BAD_WAIT")).isEqualTo(60_000L);
        assertAdminApiError(() -> helper.parseWaitMs("60001", "BAD_WAIT"), HttpStatus.BAD_REQUEST, "BAD_WAIT");
        assertAdminApiError(() -> helper.parseWaitMs("-1", "BAD_WAIT"), HttpStatus.BAD_REQUEST, "BAD_WAIT");
        assertAdminApiError(() -> helper.parseWaitMs("abc", "BAD_WAIT"), HttpStatus.BAD_REQUEST, "BAD_WAIT");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0297")
    @Test
    @DisplayName("resolveTarget and requireRegisteredTargetId handle empty, single, multi-default, disabled, and revision conflicts")
    void targetResolutionPaths() {
        Target alpha = sampleTarget("alpha");
        Target def = sampleTarget("default");
        ResolvedTarget resolvedAlpha = resolveTargetForTest(alpha);
        ResolvedTarget resolvedDef = resolveTargetForTest(def);
        TargetRevision revAlpha = resolvedAlpha.revision();
        TargetRevision revDefault = resolvedDef.revision();
        TargetSource source = id -> switch (id.value()) {
            case "alpha" -> new TargetLookup.Found(resolvedAlpha);
            case "default" -> new TargetLookup.Found(resolvedDef);
            case "disabled" -> new TargetLookup.Disabled(id);
            default -> new TargetLookup.NotRegistered(id);
        };

        // Empty targets -> null default -> TARGET_UNAVAILABLE
        AdminRequestHelper emptyHelper = defaultHelper(List.of(), source);
        assertThatThrownBy(() -> emptyHelper.resolveTarget(null, null))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code()).isEqualTo(RequestErrorCode.TARGET_UNAVAILABLE);

        // Single target -> resolves automatically as default
        AdminRequestHelper singleHelper = defaultHelper(List.of(alpha), source);
        assertThat(singleHelper.resolveTarget(null, null).target().id().value()).isEqualTo("alpha");

        // Multi target with 'default' -> resolves 'default' when omitted
        AdminRequestHelper multiHelper = defaultHelper(List.of(alpha, def), source);
        assertThat(multiHelper.resolveTarget(null, null).target().id().value()).isEqualTo("default");
        assertThat(multiHelper.resolveTarget("alpha", revAlpha.hex()).revision()).isEqualTo(revAlpha);

        // Multi target without 'default' -> TARGET_UNAVAILABLE when omitted
        AdminRequestHelper noDefaultHelper = defaultHelper(List.of(alpha, sampleTarget("beta")), source);
        assertRequestRefused(() -> noDefaultHelper.resolveTarget(null, null), RequestErrorCode.TARGET_UNAVAILABLE);

        // Revision without targetId -> INVALID_OPERATION_INPUT
        assertRequestRefused(() -> multiHelper.resolveTarget(null, revAlpha.hex()), RequestErrorCode.INVALID_OPERATION_INPUT);

        // Invalid revision hex -> INVALID_OPERATION_INPUT
        assertRequestRefused(() -> multiHelper.resolveTarget("alpha", "not-hex"), RequestErrorCode.INVALID_OPERATION_INPUT);

        // Revision conflict -> TARGET_REVISION_CONFLICT
        assertRequestRefused(() -> multiHelper.resolveTarget("alpha", revDefault.hex()), RequestErrorCode.TARGET_REVISION_CONFLICT);

        // Disabled target -> TARGET_UNAVAILABLE on resolveTarget, allowed on requireRegisteredTargetId
        assertRequestRefused(() -> multiHelper.resolveTarget("disabled", null), RequestErrorCode.TARGET_UNAVAILABLE);
        assertThat(multiHelper.requireRegisteredTargetId("disabled").value()).isEqualTo("disabled");
        assertRequestRefused(() -> multiHelper.requireRegisteredTargetId("unknown"), RequestErrorCode.TARGET_UNAVAILABLE);
        assertRequestRefused(() -> multiHelper.requireRegisteredTargetId("INVALID!!"), RequestErrorCode.TARGET_UNAVAILABLE);
        assertRequestRefused(() -> multiHelper.requireRegisteredTargetId(null), RequestErrorCode.TARGET_UNAVAILABLE);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0298")
    @Test
    @DisplayName("requireStepUpIfHighRisk allows fresh sessions and low-risk ops but rejects stale browser sessions on high-risk ops")
    void enforcesStepUpWindowOnHighRiskApprovals() {
        InMemoryDeviceStore store = new InMemoryDeviceStore();
        DeviceTokenService deviceService = new DeviceTokenService(store, _ -> { }, digester, clock, new java.security.SecureRandom());
        BrowserSessionAdapter sessionAdapter = new BrowserSessionAdapter(clock);
        AdminRequestHelper helper = helperWith(List.of(), TargetLookup.NotRegistered::new, deviceService, sessionAdapter);
        io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier classifier =
            new io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier();

        Target t = sampleTarget("alpha");
        ResolvedTarget resolved = resolveTargetForTest(t);
        var safeNew = io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
            digester,
            new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-safe-op-000001"),
            new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
            t.id(), resolved.revision(), t.writeProfile(),
            new io.github.jaeseongs95.opermand.domain.operation.CommandInput(
                new io.github.jaeseongs95.opermand.domain.text.CommandText("uname -a"),
                new io.github.jaeseongs95.opermand.domain.text.Utf8Text(""),
                new io.github.jaeseongs95.opermand.domain.text.Utf8Text("")
            ),
            new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
            new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
        );
        var highRiskNew = io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
            digester,
            new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-risky-op-00001"),
            new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
            t.id(), resolved.revision(), t.writeProfile(),
            new io.github.jaeseongs95.opermand.domain.operation.CommandInput(
                new io.github.jaeseongs95.opermand.domain.text.CommandText("sudo systemctl restart opermand"),
                new io.github.jaeseongs95.opermand.domain.text.Utf8Text(""),
                new io.github.jaeseongs95.opermand.domain.text.Utf8Text("")
            ),
            new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
            new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
        );
        var admission = io.github.jaeseongs95.opermand.domain.operation.Admission.of(
            io.github.jaeseongs95.opermand.domain.operation.DecisionReason.NO_MATCHING_RULE,
            io.github.jaeseongs95.opermand.domain.operation.OperationKind.COMMAND, 1L
        );
        var safeOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            safeNew, new io.github.jaeseongs95.opermand.domain.id.OperationId("a".repeat(48)), NOW, admission
        );
        var riskyOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            highRiskNew, new io.github.jaeseongs95.opermand.domain.id.OperationId("b".repeat(48)), NOW, admission
        );

        MockHttpSession freshSession = new MockHttpSession();
        sessionAdapter.markAuthenticated(freshSession, NOW);
        MockHttpServletRequest freshReq = new MockHttpServletRequest();
        freshReq.setSession(freshSession);
        TestingAuthenticationToken ownerSessionAuth = new TestingAuthenticationToken(
            new AdminPrincipal.OwnerSession("sub1"), null, "ROLE_OWNER"
        );
        helper.requireStepUpIfHighRisk(freshReq, ownerSessionAuth, riskyOp, classifier);

        MockHttpSession staleSession = new MockHttpSession();
        sessionAdapter.markAuthenticated(staleSession, NOW.minusSeconds(1200));
        MockHttpServletRequest staleReq = new MockHttpServletRequest();
        staleReq.setSession(staleSession);
        // Low-risk op allowed even with stale step-up
        helper.requireStepUpIfHighRisk(staleReq, ownerSessionAuth, safeOp, classifier);
        // High-risk op refused with OWNER_REAUTH_REQUIRED
        assertThatThrownBy(() -> helper.requireStepUpIfHighRisk(staleReq, ownerSessionAuth, riskyOp, classifier))
            .isInstanceOf(AdminApiException.class)
            .extracting(e -> ((AdminApiException) e).code()).isEqualTo("OWNER_REAUTH_REQUIRED");

        // Null operation or null auth is a no-op
        helper.requireStepUpIfHighRisk(staleReq, ownerSessionAuth, null, classifier);
        helper.requireStepUpIfHighRisk(staleReq, null, riskyOp, classifier);

        // SourceInput, UploadInput (REPLACE/SUDO), and DownloadInput (SUDO) all require step-up;
        // safe UploadInput (FAIL_IF_EXISTS + NONE) and DownloadInput (NONE) do not.
        var sampleDigest = digester.digestUtf8("intent");
        var sourceOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
                digester, new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-src-op-000001"),
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
                t.id(), resolved.revision(), t.writeProfile(),
                new io.github.jaeseongs95.opermand.domain.operation.SourceInput(
                    new io.github.jaeseongs95.opermand.domain.text.CommandText("python3 -c 'pass'"),
                    sampleDigest, sampleDigest, 4,
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text("[]"),
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text("/tmp"),
                    io.github.jaeseongs95.opermand.domain.operation.Elevation.NONE,
                    sampleDigest,
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text(""),
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text("")
                ),
                new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
                new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
            ),
            new io.github.jaeseongs95.opermand.domain.id.OperationId("c".repeat(48)), NOW, admission
        );
        var uploadSafeOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
                digester, new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-upl-safe-0001"),
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
                t.id(), resolved.revision(), t.writeProfile(),
                new io.github.jaeseongs95.opermand.domain.operation.UploadInput(
                    new io.github.jaeseongs95.opermand.domain.id.ArtifactId("a".repeat(48)),
                    new io.github.jaeseongs95.opermand.domain.path.PosixRemotePath("/tmp/safe.txt"),
                    new io.github.jaeseongs95.opermand.domain.file.FileName("safe.txt"),
                    12L, sampleDigest,
                    io.github.jaeseongs95.opermand.domain.operation.OverwriteMode.FAIL_IF_EXISTS,
                    io.github.jaeseongs95.opermand.domain.operation.Elevation.NONE,
                    new io.github.jaeseongs95.opermand.domain.file.FileBinding.Unbound(),
                    io.github.jaeseongs95.opermand.domain.operation.UploadProtocol.MCP_JSON_V1
                ),
                new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
                new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
            ),
            new io.github.jaeseongs95.opermand.domain.id.OperationId("e".repeat(48)), NOW, admission
        );
        var uploadReplaceOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
                digester, new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-upl-repl-0001"),
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
                t.id(), resolved.revision(), t.writeProfile(),
                new io.github.jaeseongs95.opermand.domain.operation.UploadInput(
                    new io.github.jaeseongs95.opermand.domain.id.ArtifactId("b".repeat(48)),
                    new io.github.jaeseongs95.opermand.domain.path.PosixRemotePath("/tmp/repl.txt"),
                    new io.github.jaeseongs95.opermand.domain.file.FileName("repl.txt"),
                    12L, sampleDigest,
                    io.github.jaeseongs95.opermand.domain.operation.OverwriteMode.REPLACE,
                    io.github.jaeseongs95.opermand.domain.operation.Elevation.NONE,
                    new io.github.jaeseongs95.opermand.domain.file.FileBinding.Unbound(),
                    io.github.jaeseongs95.opermand.domain.operation.UploadProtocol.MCP_JSON_V1
                ),
                new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
                new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
            ),
            new io.github.jaeseongs95.opermand.domain.id.OperationId("f".repeat(48)), NOW, admission
        );
        var downloadSudoOp = io.github.jaeseongs95.opermand.domain.operation.Operation.admit(
            io.github.jaeseongs95.opermand.domain.operation.NewOperation.of(
                digester, new io.github.jaeseongs95.opermand.domain.id.RequestKey("rk-dnl-sudo-0001"),
                new io.github.jaeseongs95.opermand.domain.id.OwnerId("owner"),
                t.id(), resolved.revision(), t.writeProfile(),
                new io.github.jaeseongs95.opermand.domain.operation.DownloadInput(
                    new io.github.jaeseongs95.opermand.domain.path.PosixRemotePath("/etc/shadow"),
                    io.github.jaeseongs95.opermand.domain.operation.Elevation.SUDO,
                    new io.github.jaeseongs95.opermand.domain.file.FileBinding.Unbound(),
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text(""),
                    new io.github.jaeseongs95.opermand.domain.text.Utf8Text("")
                ),
                new io.github.jaeseongs95.opermand.domain.operation.ConflictKey.None(),
                new io.github.jaeseongs95.opermand.domain.operation.Deadline.None()
            ),
            new io.github.jaeseongs95.opermand.domain.id.OperationId("1".repeat(48)), NOW, admission
        );

        helper.requireStepUpIfHighRisk(staleReq, ownerSessionAuth, uploadSafeOp, classifier);
        for (var highOp : List.of(sourceOp, uploadReplaceOp, downloadSudoOp)) {
            assertThatThrownBy(() -> helper.requireStepUpIfHighRisk(staleReq, ownerSessionAuth, highOp, classifier))
                .isInstanceOf(AdminApiException.class)
                .extracting(e -> ((AdminApiException) e).code()).isEqualTo("OWNER_REAUTH_REQUIRED");
            helper.requireStepUpIfHighRisk(freshReq, ownerSessionAuth, highOp, classifier);
        }

        // OperatorToken and ViewerToken reverifyPrincipal paths
        WebSecuritySettings multiRoleSettings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test",
            "", "", null, "", null, "", "", false, false, false,
            SecretValue.of("viewer_token_for_helper_test_0123456"),
            SecretValue.of("operator_token_for_helper_test_01234"),
            java.time.Duration.ofMinutes(15), Map.of()
        );
        AdminRequestHelper multiRoleHelper = new AdminRequestHelper(mapper, deviceService, sessionAdapter, multiRoleSettings, List::of, TargetLookup.NotRegistered::new);

        TestingAuthenticationToken opAuth = new TestingAuthenticationToken(new AdminPrincipal.OperatorToken(), null, "ROLE_OPERATOR");
        opAuth.setAuthenticated(true);
        MockHttpServletRequest opOkReq = new MockHttpServletRequest();
        opOkReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer operator_token_for_helper_test_01234");
        assertThat(multiRoleHelper.reverifyPrincipal(opOkReq, opAuth, "UNAUTHENTICATED")).isInstanceOf(AdminPrincipal.OperatorToken.class);
        assertAdminApiError(() -> multiRoleHelper.reverifyPrincipal(new MockHttpServletRequest(), opAuth, "UNAUTHENTICATED"),
            HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");

        TestingAuthenticationToken vwAuth = new TestingAuthenticationToken(new AdminPrincipal.ViewerToken(), null, "ROLE_VIEWER");
        vwAuth.setAuthenticated(true);
        MockHttpServletRequest vwOkReq = new MockHttpServletRequest();
        vwOkReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer viewer_token_for_helper_test_0123456");
        assertThat(multiRoleHelper.reverifyPrincipal(vwOkReq, vwAuth, "UNAUTHENTICATED")).isInstanceOf(AdminPrincipal.ViewerToken.class);
        assertAdminApiError(() -> multiRoleHelper.reverifyPrincipal(new MockHttpServletRequest(), vwAuth, "UNAUTHENTICATED"),
            HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
    }

    private static HttpServletRequest requestWithDuplicateContentType(List<String> dupValues) {
        MockHttpServletRequest dupBase = new MockHttpServletRequest();
        dupBase.setContentType(dupValues.getFirst());
        return new HttpServletRequestWrapper(dupBase) {
            @Override
            public Enumeration<String> getHeaders(String name) {
                if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                    return Collections.enumeration(dupValues);
                }
                return super.getHeaders(name);
            }
        };
    }

    private static void assertAdminApiError(ThrowingCallable callable, HttpStatus expectedStatus, String expectedCode) {
        assertThatThrownBy(callable)
            .isInstanceOf(AdminApiException.class)
            .satisfies(ex -> {
                AdminApiException apiEx = (AdminApiException) ex;
                assertThat(apiEx.status()).isEqualTo(expectedStatus);
                assertThat(apiEx.code()).isEqualTo(expectedCode);
            });
    }

    private static void assertRequestRefused(ThrowingCallable callable, RequestErrorCode expectedCode) {
        assertThatThrownBy(callable)
            .isInstanceOf(RequestRefusedException.class)
            .satisfies(ex -> assertThat(((RequestRefusedException) ex).code()).isEqualTo(expectedCode));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0299")
    @Test
    @DisplayName("exactInt and exactLong accept exact integral bounds and reject overflow, floats, NaN/Infinity, and non-numeric nodes")
    void exactIntAndExactLongEnforceStrictIntegralBounds() {
        assertThat(AdminRequestHelper.exactInt(null)).isEmpty();
        assertThat(AdminRequestHelper.exactLong(null)).isEmpty();

        assertThat(AdminRequestHelper.exactInt(mapper.readTree("0"))).hasValue(0);
        assertThat(AdminRequestHelper.exactInt(mapper.readTree(String.valueOf(Integer.MIN_VALUE)))).hasValue(Integer.MIN_VALUE);
        assertThat(AdminRequestHelper.exactInt(mapper.readTree(String.valueOf(Integer.MAX_VALUE)))).hasValue(Integer.MAX_VALUE);

        assertThat(AdminRequestHelper.exactLong(mapper.readTree("0"))).hasValue(0L);
        assertThat(AdminRequestHelper.exactLong(mapper.readTree(String.valueOf(Long.MIN_VALUE)))).hasValue(Long.MIN_VALUE);
        assertThat(AdminRequestHelper.exactLong(mapper.readTree(String.valueOf(Long.MAX_VALUE)))).hasValue(Long.MAX_VALUE);

        for (String outOfIntRange : List.of(
            "2147483648",
            "-2147483649",
            "4294967297",
            "9223372036854775807",
            "18446744073709551617",
            "-18446744073709551617",
            "1.0",
            "1.5",
            "1e2",
            "1e30",
            "\"1\"",
            "true",
            "null",
            "{}",
            "[]"
        )) {
            assertThat(AdminRequestHelper.exactInt(mapper.readTree(outOfIntRange)))
                .as("exactInt should reject %s", outOfIntRange)
                .isEmpty();
        }
        assertThat(AdminRequestHelper.exactInt(mapper.valueToTree(Double.NaN))).isEmpty();
        assertThat(AdminRequestHelper.exactInt(mapper.valueToTree(Double.POSITIVE_INFINITY))).isEmpty();

        for (String outOfLongRange : List.of(
            "9223372036854775808",
            "-9223372036854775809",
            "18446744073709551617",
            "-18446744073709551617",
            "1.0",
            "1.5",
            "1e2",
            "1e30",
            "\"1\"",
            "false",
            "null",
            "{}",
            "[]"
        )) {
            assertThat(AdminRequestHelper.exactLong(mapper.readTree(outOfLongRange)))
                .as("exactLong should reject %s", outOfLongRange)
                .isEmpty();
        }
        assertThat(AdminRequestHelper.exactLong(mapper.valueToTree(Double.NaN))).isEmpty();
        assertThat(AdminRequestHelper.exactLong(mapper.valueToTree(Double.NEGATIVE_INFINITY))).isEmpty();
    }

    private AdminRequestHelper defaultHelper(List<Target> targets, TargetSource source) {
        return helperWith(targets, source, new DeviceTokenService(new InMemoryDeviceStore(), _ -> { }, digester, clock, new java.security.SecureRandom()), new BrowserSessionAdapter(clock));
    }

    private AdminRequestHelper helperWith(List<Target> targets, TargetSource source, DeviceTokenService devices, BrowserSessionAdapter sessionAdapter) {
        WebSecuritySettings settings = new WebSecuritySettings(
            AdminAuthMode.TOKEN, null, SecretValue.of(ADMIN_TOKEN), "https://admin.opermand.test", "", "", null, "", null, "", "", false
        );
        ConfiguredTargets ct = () -> targets;
        return new AdminRequestHelper(mapper, devices, sessionAdapter, settings, ct, source);
    }

    private ResolvedTarget resolveTargetForTest(Target t) {
        ConnectionProfile reader = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile writer = new ConnectionProfile("127.0.0.1", 22, "u", Setting.given("SHA256:test"), Setting.unset(), AuthMethod.KEY, Setting.given("k"), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        return ResolvedTarget.of(t, reader, writer, digester);
    }

    private static Target sampleTarget(String id) {
        return new Target(
            new TargetId(id),
            new TargetDisplayName("Target " + id),
            new ProfileAlias("read"),
            new ProfileAlias("write"),
            new ProfileAlias("rev1"),
            Toggle.ON,
            TargetOs.LINUX,
            WindowsRuntime.none(),
            new CapacityOverride.Inherited(),
            new CapacityOverride.Inherited(),
            new DesktopSettings.NoDesktop()
        );
    }

    private static final class InMemoryDeviceStore implements DeviceTokenStore {

        private final Map<DeviceTokenId, DeviceToken> tokens = new LinkedHashMap<>();

        @Override
        public void insert(DeviceToken token) {
            tokens.put(token.id(), token);
        }

        @Override
        public Optional<DeviceToken> findById(DeviceTokenId id) {
            return Optional.ofNullable(tokens.get(id));
        }

        @Override
        public List<DeviceTokenSummary> listAll() {
            return tokens.values().stream()
                .map(t -> new DeviceTokenSummary(t.id(), t.name(), t.createdAt(), t.revokedAt()))
                .toList();
        }

        @Override
        public boolean appendRevocationIfAbsent(DeviceTokenId id, Instant revokedAt, String revokedBy) {
            DeviceToken cur = tokens.get(id);
            if (cur == null || cur.isRevoked()) {
                return false;
            }
            tokens.put(id, new DeviceToken(cur.id(), cur.name(), cur.secretSha256(), cur.createdAt(), cur.createdBy(), revokedAt, revokedBy));
            return true;
        }
    }
}
