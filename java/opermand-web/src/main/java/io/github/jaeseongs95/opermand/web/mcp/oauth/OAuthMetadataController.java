package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthProtocolConstants;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientAuthMethod;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;

/**
 * MCP-port OAuth 2.1 discovery metadata endpoints: RFC 9728 Protected Resource Metadata,
 * RFC 8414 Authorization Server Metadata, and Ed25519 JWKS.
 * All URLs are derived strictly from server configuration, never from request {@code Host} headers.
 */
@RestController
public final class OAuthMetadataController {

    private static final List<String> SUPPORTED_SCOPES = List.of(OAuthScope.MCP_TOOLS.wire(), OAuthScope.OFFLINE_ACCESS.wire());
    private static final List<String> SUPPORTED_AUTH_METHODS = List.of(
        OAuthClientAuthMethod.NONE.wire(),
        OAuthClientAuthMethod.CLIENT_SECRET_POST.wire(),
        OAuthClientAuthMethod.CLIENT_SECRET_BASIC.wire()
    );

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthServerSettings.KeyRingHolder keyRingHolder;
    private final OAuthUriPolicy uriPolicy;

    public OAuthMetadataController(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthUriPolicy uriPolicy
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.keyRingHolder = Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        this.uriPolicy = Objects.requireNonNull(uriPolicy, "uriPolicy");
    }

    public record ProtectedResourceMetadata(
        String resource,
        @JsonProperty("authorization_servers") List<String> authorizationServers,
        @JsonProperty("scopes_supported") List<String> scopesSupported,
        @JsonProperty("bearer_methods_supported") List<String> bearerMethodsSupported
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthorizationServerMetadata(
        String issuer,
        @JsonProperty("authorization_endpoint") String authorizationEndpoint,
        @JsonProperty("token_endpoint") String tokenEndpoint,
        @JsonProperty("jwks_uri") String jwksUri,
        @JsonProperty("revocation_endpoint") String revocationEndpoint,
        @JsonProperty("registration_endpoint") String registrationEndpoint,
        @JsonProperty("response_types_supported") List<String> responseTypesSupported,
        @JsonProperty("grant_types_supported") List<String> grantTypesSupported,
        @JsonProperty("code_challenge_methods_supported") List<String> codeChallengeMethodsSupported,
        @JsonProperty("token_endpoint_auth_methods_supported") List<String> tokenEndpointAuthMethodsSupported,
        @JsonProperty("scopes_supported") List<String> scopesSupported
    ) {
    }

    public record JwkKey(
        String kty,
        String crv,
        String use,
        String alg,
        String kid,
        String x
    ) {
    }

    public record JwksDocument(List<JwkKey> keys) {
    }

    @GetMapping(
        path = { "/.well-known/oauth-protected-resource", "/.well-known/oauth-protected-resource/**" },
        produces = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<ProtectedResourceMetadata> protectedResourceMetadata() {
        String resource = uriPolicy.normalizeResourceUrl(settings.publicUrl());
        String issuer = uriPolicy.originOf(settings.publicUrl());
        ProtectedResourceMetadata body = new ProtectedResourceMetadata(
            resource,
            List.of(issuer),
            SUPPORTED_SCOPES,
            List.of("header")
        );
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(body);
    }

    @GetMapping(path = "/.well-known/oauth-authorization-server", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AuthorizationServerMetadata> authorizationServerMetadata() {
        String issuer = uriPolicy.originOf(settings.publicUrl());
        String registrationEndpoint = policyHolder.current().dcrEnabled() ? issuer + "/oauth/register" : null;
        AuthorizationServerMetadata meta = new AuthorizationServerMetadata(
            issuer,
            settings.authorizationUrl(),
            issuer + "/oauth/token",
            issuer + "/.well-known/jwks.json",
            issuer + "/oauth/revoke",
            registrationEndpoint,
            List.of(OAuthProtocolConstants.RESPONSE_TYPE_CODE),
            List.of(OAuthProtocolConstants.GRANT_TYPE_AUTHORIZATION_CODE, OAuthProtocolConstants.GRANT_TYPE_REFRESH_TOKEN),
            List.of(OAuthProtocolConstants.PKCE_METHOD_S256),
            SUPPORTED_AUTH_METHODS,
            SUPPORTED_SCOPES
        );
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(meta);
    }

    @GetMapping(path = "/.well-known/jwks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JwksDocument> jwks() {
        List<JwkKey> keys = new ArrayList<>();
        for (LoadedSigningKey key : keyRingHolder.current().jwksKeys()) {
            keys.add(new JwkKey("OKP", "Ed25519", "sig", "EdDSA", key.keyId().value(), key.rawPublicKeyBase64Url()));
        }
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(new JwksDocument(keys));
    }
}
