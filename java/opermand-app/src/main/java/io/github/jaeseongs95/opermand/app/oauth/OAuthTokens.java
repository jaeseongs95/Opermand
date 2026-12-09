package io.github.jaeseongs95.opermand.app.oauth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Cryptographic token generation, SHA-256 hashing, constant-time comparison, and PKCE S256 verification. */
public final class OAuthTokens {

    private static final Pattern PKCE_VERIFIER_SHAPE = Pattern.compile("^[A-Za-z0-9\\-._~]{43,128}$");
    private static final Pattern PKCE_CHALLENGE_SHAPE = Pattern.compile("^[A-Za-z0-9\\-_]{43}$");
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    public OAuthTokens() {
    }

    public String hashSha256Hex(String value) {
        return sha256Hex(value);
    }

    public static String randomOpaqueToken(SecureRandom random, int numBytes) {
        byte[] bytes = new byte[numBytes];
        random.nextBytes(bytes);
        return B64_URL.encodeToString(bytes);
    }

    public static String sha256Hex(String value) {
        if (value == null) {
            return null;
        }
        return HEX.formatHex(sha256Bytes(value.getBytes(StandardCharsets.UTF_8)));
    }

    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            actual.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static boolean isValidPkceChallenge(String challenge) {
        return challenge != null && PKCE_CHALLENGE_SHAPE.matcher(challenge).matches();
    }

    public static boolean verifyPkceS256(String codeVerifier, String expectedChallenge) {
        if (codeVerifier == null || expectedChallenge == null) {
            return false;
        }
        if (!PKCE_VERIFIER_SHAPE.matcher(codeVerifier).matches() || !isValidPkceChallenge(expectedChallenge)) {
            return false;
        }
        String computed = B64_URL.encodeToString(sha256Bytes(codeVerifier.getBytes(StandardCharsets.US_ASCII)));
        return constantTimeEquals(expectedChallenge, computed);
    }

    private static byte[] sha256Bytes(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
