package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ed25519 ({@code EdDSA}) JWT access-token codec ({@code typ: at+jwt}) using JDK 25 native Ed25519 and Jackson 3.
 */
@Component
public final class OAuthAccessTokenCodec {

    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final JsonMapper jsonMapper;

    public OAuthAccessTokenCodec(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    public record AccessTokenClaims(
        String jti,
        OAuthFamilyId familyId,
        OAuthClientId clientId,
        OwnerId ownerId,
        String issuer,
        String audience,
        Set<OAuthScope> scopes,
        Instant issuedAt,
        Instant expiresAt
    ) {
    }

    public sealed interface VerifyResult permits VerifyResult.Valid, VerifyResult.ExpiredValidSignature, VerifyResult.InsufficientScope, VerifyResult.Invalid {
        record Valid(AccessTokenClaims claims) implements VerifyResult {
        }

        /** Signature and issuer/audience matched, but {@code exp} elapsed — excluded from {@code LoginThrottle} failure counts. */
        record ExpiredValidSignature() implements VerifyResult {
        }

        record InsufficientScope() implements VerifyResult {
        }

        record Invalid(String reason) implements VerifyResult {
        }
    }

    public String sign(
        LoadedSigningKey signingKey,
        String issuer,
        String audience,
        OwnerId ownerId,
        OAuthClientId clientId,
        OAuthFamilyId familyId,
        Set<OAuthScope> scopes,
        Instant issuedAt,
        Instant expiresAt
    ) {
        Objects.requireNonNull(signingKey, "signingKey");
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "EdDSA");
        header.put("typ", "at+jwt");
        header.put("kid", signingKey.keyId().value());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", issuer);
        payload.put("aud", audience);
        payload.put("sub", ownerId.value());
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("fam", familyId.value());
        payload.put("client_id", clientId.value());
        payload.put("scope", OAuthScope.formatSpaceDelimited(scopes));
        payload.put("iat", issuedAt.getEpochSecond());
        payload.put("nbf", issuedAt.getEpochSecond());
        payload.put("exp", expiresAt.getEpochSecond());

        String headerPart = B64_URL.encodeToString(jsonMapper.writeValueAsBytes(header));
        String payloadPart = B64_URL.encodeToString(jsonMapper.writeValueAsBytes(payload));
        String signingInput = headerPart + "." + payloadPart;
        try {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(signingKey.privateKey());
            sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            String sigPart = B64_URL.encodeToString(sig.sign());
            return signingInput + "." + sigPart;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to sign OAuth access token with Ed25519", e);
        }
    }

    public VerifyResult verify(
        String jwt,
        OAuthKeyRingSnapshot keyRing,
        String expectedIssuer,
        String expectedAudience,
        Instant now,
        boolean requireMcpToolsScope
    ) {
        if (jwt == null || jwt.isBlank() || jwt.length() > 8192) {
            return new VerifyResult.Invalid("malformed_jwt");
        }
        String[] parts = jwt.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            return new VerifyResult.Invalid("malformed_jwt");
        }
        Map<String, Object> header;
        Map<String, Object> payload;
        byte[] sigBytes;
        try {
            header = jsonMapper.readValue(B64_URL_DEC.decode(parts[0]), MAP_TYPE);
            payload = jsonMapper.readValue(B64_URL_DEC.decode(parts[1]), MAP_TYPE);
            sigBytes = B64_URL_DEC.decode(parts[2]);
        } catch (RuntimeException e) {
            return new VerifyResult.Invalid("decode_failed");
        }
        if (!"EdDSA".equals(header.get("alg")) || !"at+jwt".equals(header.get("typ"))) {
            return new VerifyResult.Invalid("invalid_header");
        }
        Object kidObj = header.get("kid");
        if (!(kidObj instanceof String kid) || kid.isBlank()) {
            return new VerifyResult.Invalid("missing_kid");
        }
        LoadedSigningKey key = keyRing.verificationKey(kid).orElse(null);
        if (key == null) {
            return new VerifyResult.Invalid("unknown_kid");
        }
        String signingInput = parts[0] + "." + parts[1];
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key.publicKey());
            verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(sigBytes)) {
                return new VerifyResult.Invalid("invalid_signature");
            }
        } catch (GeneralSecurityException e) {
            return new VerifyResult.Invalid("signature_error");
        }

        String iss = asString(payload.get("iss"));
        String aud = asString(payload.get("aud"));
        if (!expectedIssuer.equals(iss) || !expectedAudience.equals(aud)) {
            return new VerifyResult.Invalid("invalid_iss_or_aud");
        }
        Long expSec = asLong(payload.get("exp"));
        Long nbfSec = asLong(payload.get("nbf"));
        Long iatSec = asLong(payload.get("iat"));
        if (expSec == null || nbfSec == null || iatSec == null) {
            return new VerifyResult.Invalid("missing_time_claims");
        }
        long nowSec = now.getEpochSecond();
        if (nowSec < nbfSec - 5L) {
            return new VerifyResult.Invalid("not_yet_valid");
        }
        if (nowSec >= expSec) {
            return new VerifyResult.ExpiredValidSignature();
        }
        String sub = asString(payload.get("sub"));
        String fam = asString(payload.get("fam"));
        String clientId = asString(payload.get("client_id"));
        String jti = asString(payload.get("jti"));
        String scopeRaw = asString(payload.get("scope"));
        if (sub == null || fam == null || clientId == null || jti == null) {
            return new VerifyResult.Invalid("missing_claims");
        }
        try {
            OwnerId ownerId = OAuthOwnerIdFormat.parse(sub);
            OAuthFamilyId familyId = new OAuthFamilyId(fam);
            OAuthClientId parsedClientId = new OAuthClientId(clientId);
            Set<OAuthScope> scopes = OAuthScope.parseSpaceDelimited(scopeRaw);
            if (requireMcpToolsScope && !scopes.contains(OAuthScope.MCP_TOOLS)) {
                return new VerifyResult.InsufficientScope();
            }
            return new VerifyResult.Valid(new AccessTokenClaims(
                jti, familyId, parsedClientId, ownerId, iss, aud, scopes,
                Instant.ofEpochSecond(iatSec), Instant.ofEpochSecond(expSec)
            ));
        } catch (IllegalArgumentException e) {
            return new VerifyResult.Invalid("invalid_claim_shape");
        }
    }

    private static String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static Long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return null;
    }
}
