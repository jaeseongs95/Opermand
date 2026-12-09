package io.github.jaeseongs95.opermand.web.mcp.oauth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.oauth.LoadedSigningKey;
import io.github.jaeseongs95.opermand.app.oauth.OAuthServerSettings;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;

/**
 * MCP-port OAuth 2.1 discovery metadata endpoints: RFC 9728 Protected Resource Metadata,
 * RFC 8414 Authorization Server Metadata, and Ed25519 JWKS.
 * All URLs are derived strictly from server configuration, never from request {@code Host} headers.
 */
@RestController
public final class OAuthMetadataController {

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
        List<String> authorization_servers,
        List<String> scopes_supported,
        List<String> bearer_methods_supported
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
            List.of(OAuthScope.MCP_TOOLS.wire(), OAuthScope.OFFLINE_ACCESS.wire()),
            List.of("header")
        );
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(body);
    }

    @GetMapping(path = "/.well-known/oauth-authorization-server", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> authorizationServerMetadata() {
        String issuer = uriPolicy.originOf(settings.publicUrl());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("issuer", issuer);
        meta.put("authorization_endpoint", settings.authorizationUrl());
        meta.put("token_endpoint", issuer + "/oauth/token");
        meta.put("jwks_uri", issuer + "/.well-known/jwks.json");
        meta.put("revocation_endpoint", issuer + "/oauth/revoke");
        if (policyHolder.current().dcrEnabled()) {
            meta.put("registration_endpoint", issuer + "/oauth/register");
        }
        meta.put("response_types_supported", List.of("code"));
        meta.put("grant_types_supported", List.of("authorization_code", "refresh_token"));
        meta.put("code_challenge_methods_supported", List.of("S256"));
        meta.put("token_endpoint_auth_methods_supported", List.of("none", "client_secret_post", "client_secret_basic"));
        meta.put("scopes_supported", List.of(OAuthScope.MCP_TOOLS.wire(), OAuthScope.OFFLINE_ACCESS.wire()));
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
