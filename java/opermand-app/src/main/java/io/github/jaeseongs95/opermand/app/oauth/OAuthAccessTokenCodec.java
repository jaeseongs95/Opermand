package io.github.jaeseongs95.opermand.app.oauth;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;


import org.jspecify.annotations.NonNull;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthClientId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthFamilyId;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.oauth.OAuthScope;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ed25519 ({@code EdDSA}) JWT access-token codec ({@code typ: at+jwt}) using JDK 25 native Ed25519 and Jackson 3.
 */
public final class OAuthAccessTokenCodec {

    private static final String ALG_EDDSA = "EdDSA";
    private static final String TYP_AT_JWT = "at+jwt";
    private static final String JCA_ED25519 = "Ed25519";
    private static final int MAX_JWT_LENGTH = 8192;
    private static final long CLOCK_SKEW_SECONDS = 5L;

    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final JsonMapper jsonMapper;

    public OAuthAccessTokenCodec(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    public record AccessTokenSubject(
        OwnerId ownerId,
        OAuthClientId clientId,
        OAuthFamilyId familyId,
        Set<OAuthScope> scopes
    ) {
        public AccessTokenSubject {
            Objects.requireNonNull(ownerId, "ownerId");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(familyId, "familyId");
            scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes"));
        }
    }

    public record AccessTokenIssueRequest(
        LoadedSigningKey signingKey,
        String issuer,
        String audience,
        AccessTokenSubject subject,
        Instant issuedAt,
        Instant expiresAt
    ) {
        public AccessTokenIssueRequest {
            Objects.requireNonNull(signingKey, "signingKey");
            Objects.requireNonNull(issuer, "issuer");
            Objects.requireNonNull(audience, "audience");
            Objects.requireNonNull(subject, "subject");
            Objects.requireNonNull(issuedAt, "issuedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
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

    private record DecodedJwt(Map<String, Object> header, Map<String, Object> payload, String signingInput, byte[] signatureBytes) {
        @Override
        public boolean equals(Object other) {
            return other instanceof DecodedJwt(var otherHeader, var otherPayload, var otherInput, var otherSig)
                && Objects.equals(header, otherHeader)
                && Objects.equals(payload, otherPayload)
                && Objects.equals(signingInput, otherInput)
                && Arrays.equals(signatureBytes, otherSig);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(header, payload, signingInput);
            return 31 * result + Arrays.hashCode(signatureBytes);
        }

        @Override
        public @NonNull String toString() {
            return "DecodedJwt[redacted]";
        }
    }

    public String sign(AccessTokenIssueRequest req) {
        Objects.requireNonNull(req, "req");
        LoadedSigningKey signingKey = req.signingKey();
        AccessTokenSubject subject = req.subject();

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", ALG_EDDSA);
        header.put("typ", TYP_AT_JWT);
        header.put("kid", signingKey.keyId().value());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("iss", req.issuer());
        payload.put("aud", req.audience());
        payload.put("sub", subject.ownerId().value());
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("fam", subject.familyId().value());
        payload.put("client_id", subject.clientId().value());
        payload.put("scope", OAuthScope.formatSpaceDelimited(subject.scopes()));
        payload.put("iat", req.issuedAt().getEpochSecond());
        payload.put("nbf", req.issuedAt().getEpochSecond());
        payload.put("exp", req.expiresAt().getEpochSecond());

        String headerPart = B64_URL.encodeToString(jsonMapper.writeValueAsBytes(header));
        String payloadPart = B64_URL.encodeToString(jsonMapper.writeValueAsBytes(payload));
        String signingInput = headerPart + "." + payloadPart;
        try {
            Signature sig = Signature.getInstance(JCA_ED25519);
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
        DecodedJwt decoded = decodeJwt(jwt).orElse(null);
        if (decoded == null) {
            return new VerifyResult.Invalid("malformed_jwt");
        }
        VerifyResult sigError = verifyHeaderAndSignature(decoded, keyRing);
        if (sigError != null) {
            return sigError;
        }
        return verifyPayloadClaims(decoded.payload, expectedIssuer, expectedAudience, now, requireMcpToolsScope);
    }

    /**
     * Verifies signature, issuer, audience, {@code nbf}, and claim shapes while ignoring {@code exp}
     * so RFC 7009 revocation can revoke the owning token family even after access-token expiry.
     */
    public Optional<AccessTokenClaims> verifyClaimsIgnoringExpiry(
        String jwt,
        OAuthKeyRingSnapshot keyRing,
        String expectedIssuer,
        String expectedAudience,
        Instant now
    ) {
        DecodedJwt decoded = decodeJwt(jwt).orElse(null);
        if (decoded == null || verifyHeaderAndSignature(decoded, keyRing) != null) {
            return Optional.empty();
        }
        String iss = asString(decoded.payload.get("iss"));
        String aud = asString(decoded.payload.get("aud"));
        if (!expectedIssuer.equals(iss) || !expectedAudience.equals(aud)) {
            return Optional.empty();
        }
        Long expSec = asLong(decoded.payload.get("exp"));
        Long nbfSec = asLong(decoded.payload.get("nbf"));
        Long iatSec = asLong(decoded.payload.get("iat"));
        if (expSec == null || nbfSec == null || iatSec == null || now.getEpochSecond() < nbfSec - CLOCK_SKEW_SECONDS) {
            return Optional.empty();
        }
        return parseSubjectClaims(decoded.payload, iss, aud, iatSec, expSec, false) instanceof VerifyResult.Valid(AccessTokenClaims claims)
            ? Optional.of(claims)
            : Optional.empty();
    }

    private Optional<DecodedJwt> decodeJwt(String jwt) {
        if (jwt == null || jwt.isBlank() || jwt.length() > MAX_JWT_LENGTH) {
            return Optional.empty();
        }
        String[] parts = jwt.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> header = jsonMapper.readValue(decodeCanonicalBase64Url(parts[0]), MAP_TYPE);
            Map<String, Object> payload = jsonMapper.readValue(decodeCanonicalBase64Url(parts[1]), MAP_TYPE);
            if (header == null || payload == null) {
                return Optional.empty();
            }
            byte[] signatureBytes = decodeCanonicalBase64Url(parts[2]);
            return Optional.of(new DecodedJwt(header, payload, parts[0] + "." + parts[1], signatureBytes));
        } catch (JacksonException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static byte[] decodeCanonicalBase64Url(String part) {
        if (part.indexOf('=') >= 0) {
            throw new IllegalArgumentException("Base64URL padding is not permitted");
        }
        byte[] decoded = B64_URL_DEC.decode(part);
        if (!B64_URL.encodeToString(decoded).equals(part)) {
            throw new IllegalArgumentException("Non-canonical Base64URL encoding");
        }
        return decoded;
    }

    private static VerifyResult verifyHeaderAndSignature(DecodedJwt decoded, OAuthKeyRingSnapshot keyRing) {
        Map<String, Object> header = decoded.header;
        if (!ALG_EDDSA.equals(header.get("alg")) || !TYP_AT_JWT.equals(header.get("typ"))) {
            return new VerifyResult.Invalid("invalid_header");
        }
        String kid = asString(header.get("kid"));
        if (kid == null) {
            return new VerifyResult.Invalid("missing_kid");
        }
        LoadedSigningKey key = keyRing.verificationKey(kid).orElse(null);
        if (key == null) {
            return new VerifyResult.Invalid("unknown_kid");
        }
        try {
            Signature verifier = Signature.getInstance(JCA_ED25519);
            verifier.initVerify(key.publicKey());
            verifier.update(decoded.signingInput.getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(decoded.signatureBytes)) {
                return new VerifyResult.Invalid("invalid_signature");
            }
            return null;
        } catch (GeneralSecurityException e) {
            return new VerifyResult.Invalid("signature_error");
        }
    }

    private static VerifyResult verifyPayloadClaims(
        Map<String, Object> payload,
        String expectedIssuer,
        String expectedAudience,
        Instant now,
        boolean requireMcpToolsScope
    ) {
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
        if (nowSec < nbfSec - CLOCK_SKEW_SECONDS) {
            return new VerifyResult.Invalid("not_yet_valid");
        }
        if (nowSec >= expSec) {
            return new VerifyResult.ExpiredValidSignature();
        }
        return parseSubjectClaims(payload, iss, aud, iatSec, expSec, requireMcpToolsScope);
    }

    private static VerifyResult parseSubjectClaims(
        Map<String, Object> payload,
        String iss,
        String aud,
        long iatSec,
        long expSec,
        boolean requireMcpToolsScope
    ) {
        String sub = asString(payload.get("sub"));
        String fam = asString(payload.get("fam"));
        String clientId = asString(payload.get("client_id"));
        String jti = asString(payload.get("jti"));
        String scopeRaw = asString(payload.get("scope"));
        if (sub == null || fam == null || clientId == null || jti == null) {
            return new VerifyResult.Invalid("missing_claims");
        }
        if (Utf8Text.hasInvalidOrHiddenCharacters(jti) || new Utf8Text(jti).hasOuterWhitespace()) {
            return new VerifyResult.Invalid("invalid_claim_shape");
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
        return switch (value) {
            case Integer i -> i.longValue();
            case Long l -> l;
            case Short s -> s.longValue();
            case Byte b -> b.longValue();
            case BigInteger bi -> {
                try {
                    yield bi.longValueExact();
                } catch (ArithmeticException e) {
                    yield null;
                }
            }
            case null, default -> null;
        };
    }
}
