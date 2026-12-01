package io.github.jaeseongs95.opermand.web.security;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Immutable security and session metadata settings provided by the server assembly to {@code opermand-web} (preserves A-DIR).
 * Secrets remain wrapped in {@link SecretValue} so {@link #toString()} never exposes token or key material.
 */
public record WebSecuritySettings(
    AdminAuthMode authMode,
    SecretValue mcpToken,
    SecretValue adminToken,
    String adminOrigin,
    String oidcIssuer,
    String oidcClientId,
    SecretValue oidcClientSecret,
    String oidcOwnerSubject,
    SecretValue uiTicketKey,
    String bridgeDisplayName,
    String targetDisplayName,
    boolean multiTarget,
    boolean uiEnabled,
    boolean trustProxy
) {

    public static final int MIN_TOKEN_LENGTH = 16;

    public WebSecuritySettings(
        AdminAuthMode authMode,
        SecretValue mcpToken,
        SecretValue adminToken,
        String adminOrigin,
        String oidcIssuer,
        String oidcClientId,
        SecretValue oidcClientSecret,
        String oidcOwnerSubject,
        SecretValue uiTicketKey,
        String bridgeDisplayName,
        String targetDisplayName,
        boolean multiTarget
    ) {
        this(
            authMode,
            mcpToken,
            adminToken,
            adminOrigin,
            oidcIssuer,
            oidcClientId,
            oidcClientSecret,
            oidcOwnerSubject,
            uiTicketKey,
            bridgeDisplayName,
            targetDisplayName,
            multiTarget,
            false,
            false
        );
    }

    public WebSecuritySettings(
        AdminAuthMode authMode,
        SecretValue mcpToken,
        SecretValue adminToken,
        String adminOrigin,
        String oidcIssuer,
        String oidcClientId,
        SecretValue oidcClientSecret,
        String oidcOwnerSubject,
        SecretValue uiTicketKey,
        String bridgeDisplayName,
        String targetDisplayName,
        boolean multiTarget,
        boolean uiEnabled
    ) {
        this(
            authMode,
            mcpToken,
            adminToken,
            adminOrigin,
            oidcIssuer,
            oidcClientId,
            oidcClientSecret,
            oidcOwnerSubject,
            uiTicketKey,
            bridgeDisplayName,
            targetDisplayName,
            multiTarget,
            uiEnabled,
            false
        );
    }

    public WebSecuritySettings {
        Objects.requireNonNull(authMode, "authMode");
        if (mcpToken != null && mcpToken.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException("BRIDGE_MCP_TOKEN must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        if (adminToken != null && adminToken.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException("BRIDGE_ADMIN_TOKEN must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
        if (mcpToken != null && adminToken != null && constantTimeEquals(mcpToken, adminToken)) {
            throw new IllegalArgumentException("BRIDGE_MCP_TOKEN and BRIDGE_ADMIN_TOKEN must be distinct");
        }
        adminOrigin = adminOrigin == null ? "" : adminOrigin.trim();
        oidcIssuer = oidcIssuer == null ? "" : oidcIssuer.trim();
        oidcClientId = oidcClientId == null ? "" : oidcClientId.trim();
        oidcOwnerSubject = oidcOwnerSubject == null ? "" : oidcOwnerSubject.trim();
        bridgeDisplayName = bridgeDisplayName == null ? "" : bridgeDisplayName;
        targetDisplayName = targetDisplayName == null ? "" : targetDisplayName;
    }

    private static boolean constantTimeEquals(SecretValue first, SecretValue second) {
        char[] c1 = first.reveal();
        char[] c2 = second.reveal();
        try {
            byte[] b1 = encodeUtf8(c1);
            byte[] b2 = encodeUtf8(c2);
            try {
                return MessageDigest.isEqual(b1, b2);
            } finally {
                Arrays.fill(b1, (byte) 0);
                Arrays.fill(b2, (byte) 0);
            }
        } finally {
            Arrays.fill(c1, '\0');
            Arrays.fill(c2, '\0');
        }
    }

    private static byte[] encodeUtf8(char[] chars) {
        ByteBuffer buf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }

    /** Fixed OIDC callback redirect URI derived strictly from {@code BRIDGE_ADMIN_ORIGIN}, never from request headers (B-8a). */
    public String oidcRedirectUri() {
        return adminOrigin + "/login/oauth2/code/oidc";
    }

    /** Constant-time comparison against {@code BRIDGE_MCP_TOKEN}. */
    public boolean matchesMcpToken(String presented) {
        return constantTimeEquals(mcpToken, presented);
    }

    /** Constant-time comparison against {@code BRIDGE_ADMIN_TOKEN}. */
    public boolean matchesAdminToken(String presented) {
        return constantTimeEquals(adminToken, presented);
    }

    private static boolean constantTimeEquals(SecretValue expected, String presented) {
        if (expected == null || presented == null || presented.isEmpty()) {
            return false;
        }
        char[] revealed = expected.reveal();
        try {
            ByteBuffer expectedBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(revealed));
            byte[] expectedBytes = new byte[expectedBuf.remaining()];
            expectedBuf.get(expectedBytes);
            byte[] presentedBytes = presented.getBytes(StandardCharsets.UTF_8);
            try {
                return MessageDigest.isEqual(expectedBytes, presentedBytes);
            } finally {
                Arrays.fill(expectedBytes, (byte) 0);
            }
        } finally {
            Arrays.fill(revealed, '\0');
        }
    }
}
