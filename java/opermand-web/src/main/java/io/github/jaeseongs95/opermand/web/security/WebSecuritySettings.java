package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;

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
    boolean trustProxy,
    SecretValue viewerToken,
    SecretValue operatorToken,
    Duration stepUpWindow,
    Map<String, SecretValue> mcpAgentTokens,
    Duration adminSessionIdleTimeout,
    Duration adminSessionMaxLifetime
) {

    public static final int MIN_TOKEN_LENGTH = 16;
    public static final Duration DEFAULT_STEP_UP_WINDOW = Duration.ofMinutes(15);
    public static final Duration DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT = Duration.ofMinutes(30);
    public static final Duration DEFAULT_ADMIN_SESSION_MAX_LIFETIME = Duration.ofHours(24);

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
            authMode, mcpToken, adminToken, adminOrigin, oidcIssuer, oidcClientId,
            oidcClientSecret, oidcOwnerSubject, uiTicketKey, bridgeDisplayName, targetDisplayName,
            multiTarget, false, false, null, null, DEFAULT_STEP_UP_WINDOW, Map.of(),
            DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT, DEFAULT_ADMIN_SESSION_MAX_LIFETIME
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
            authMode, mcpToken, adminToken, adminOrigin, oidcIssuer, oidcClientId,
            oidcClientSecret, oidcOwnerSubject, uiTicketKey, bridgeDisplayName, targetDisplayName,
            multiTarget, uiEnabled, false, null, null, DEFAULT_STEP_UP_WINDOW, Map.of(),
            DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT, DEFAULT_ADMIN_SESSION_MAX_LIFETIME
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
        boolean uiEnabled,
        boolean trustProxy
    ) {
        this(
            authMode, mcpToken, adminToken, adminOrigin, oidcIssuer, oidcClientId,
            oidcClientSecret, oidcOwnerSubject, uiTicketKey, bridgeDisplayName, targetDisplayName,
            multiTarget, uiEnabled, trustProxy, null, null, DEFAULT_STEP_UP_WINDOW, Map.of(),
            DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT, DEFAULT_ADMIN_SESSION_MAX_LIFETIME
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
        boolean uiEnabled,
        boolean trustProxy,
        SecretValue viewerToken,
        SecretValue operatorToken,
        Duration stepUpWindow,
        Map<String, SecretValue> mcpAgentTokens
    ) {
        this(
            authMode, mcpToken, adminToken, adminOrigin, oidcIssuer, oidcClientId,
            oidcClientSecret, oidcOwnerSubject, uiTicketKey, bridgeDisplayName, targetDisplayName,
            multiTarget, uiEnabled, trustProxy, viewerToken, operatorToken, stepUpWindow, mcpAgentTokens,
            DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT, DEFAULT_ADMIN_SESSION_MAX_LIFETIME
        );
    }

    public WebSecuritySettings {
        Objects.requireNonNull(authMode, "authMode");
        validateTokenLength("BRIDGE_MCP_TOKEN", mcpToken);
        validateTokenLength("BRIDGE_ADMIN_TOKEN", adminToken);
        validateTokenLength("BRIDGE_VIEWER_TOKEN", viewerToken);
        validateTokenLength("BRIDGE_OPERATOR_TOKEN", operatorToken);
        stepUpWindow = stepUpWindow == null ? DEFAULT_STEP_UP_WINDOW : stepUpWindow;
        if (stepUpWindow.isNegative()) {
            throw new IllegalArgumentException("stepUpWindow must not be negative");
        }
        mcpAgentTokens = mcpAgentTokens == null ? Map.of() : Map.copyOf(mcpAgentTokens);
        for (Map.Entry<String, SecretValue> entry : mcpAgentTokens.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank() || "owner".equalsIgnoreCase(key)
                || key.indexOf(':') >= 0 || key.toLowerCase(java.util.Locale.ROOT).startsWith("oauth:")) {
                throw new IllegalArgumentException("Invalid MCP agent id");
            }
            validateTokenLength("BRIDGE_MCP_AGENT_TOKENS", entry.getValue());
        }
        validateDistinctTokens(mcpToken, adminToken, viewerToken, operatorToken, mcpAgentTokens);
        adminOrigin = adminOrigin == null ? "" : adminOrigin.trim();
        oidcIssuer = oidcIssuer == null ? "" : oidcIssuer.trim();
        oidcClientId = oidcClientId == null ? "" : oidcClientId.trim();
        oidcOwnerSubject = oidcOwnerSubject == null ? "" : oidcOwnerSubject.trim();
        bridgeDisplayName = bridgeDisplayName == null ? "" : bridgeDisplayName;
        targetDisplayName = targetDisplayName == null ? "" : targetDisplayName;
        adminSessionIdleTimeout = adminSessionIdleTimeout == null ? DEFAULT_ADMIN_SESSION_IDLE_TIMEOUT : adminSessionIdleTimeout;
        adminSessionMaxLifetime = adminSessionMaxLifetime == null ? DEFAULT_ADMIN_SESSION_MAX_LIFETIME : adminSessionMaxLifetime;
        if (adminSessionIdleTimeout.toSeconds() < 60L || adminSessionIdleTimeout.toSeconds() > 2_592_000L) {
            throw new IllegalArgumentException("adminSessionIdleTimeout must be between 60s and 2592000s");
        }
        if (adminSessionMaxLifetime.toSeconds() < 60L || adminSessionMaxLifetime.toSeconds() > 2_592_000L) {
            throw new IllegalArgumentException("adminSessionMaxLifetime must be between 60s and 2592000s");
        }
        if (adminSessionIdleTimeout.compareTo(adminSessionMaxLifetime) > 0) {
            throw new IllegalArgumentException("adminSessionIdleTimeout must not exceed adminSessionMaxLifetime");
        }
    }

    private static void validateTokenLength(String name, SecretValue token) {
        if (token != null && token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException(name + " must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
    }

    private static void validateDistinctTokens(
        SecretValue mcpToken,
        SecretValue adminToken,
        SecretValue viewerToken,
        SecretValue operatorToken,
        Map<String, SecretValue> agentTokens
    ) {
        List<SecretValue> seen = new ArrayList<>();
        recordToken(seen, mcpToken);
        recordToken(seen, adminToken);
        recordToken(seen, viewerToken);
        recordToken(seen, operatorToken);
        for (SecretValue token : agentTokens.values()) {
            recordToken(seen, token);
        }
    }

    private static void recordToken(List<SecretValue> seen, SecretValue candidate) {
        if (candidate == null) {
            return;
        }
        for (SecretValue existing : seen) {
            if (constantTimeEquals(existing, candidate)) {
                throw new IllegalArgumentException("Configured bearer tokens must be distinct");
            }
        }
        seen.add(candidate);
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

    /** Resolves an MCP bearer token against the legacy owner token or {@code BRIDGE_MCP_AGENT_TOKENS}. */
    public Optional<OwnerId> authenticateMcpCaller(String presented) {
        if (presented == null || presented.isEmpty()) {
            return Optional.empty();
        }
        if (constantTimeEquals(mcpToken, presented)) {
            return Optional.of(new OwnerId("owner"));
        }
        for (Map.Entry<String, SecretValue> entry : mcpAgentTokens.entrySet()) {
            if (constantTimeEquals(entry.getValue(), presented)) {
                return Optional.of(new OwnerId("mcp:" + entry.getKey()));
            }
        }
        return Optional.empty();
    }

    /** Constant-time comparison against {@code BRIDGE_ADMIN_TOKEN}. */
    public boolean matchesAdminToken(String presented) {
        return constantTimeEquals(adminToken, presented);
    }

    /** Constant-time comparison against {@code BRIDGE_VIEWER_TOKEN}. */
    public boolean matchesViewerToken(String presented) {
        return constantTimeEquals(viewerToken, presented);
    }

    /** Constant-time comparison against {@code BRIDGE_OPERATOR_TOKEN}. */
    public boolean matchesOperatorToken(String presented) {
        return constantTimeEquals(operatorToken, presented);
    }

    /**
     * SHA-256 fingerprint of the active admin authentication mode and owner credentials.
     * Rotating {@code BRIDGE_ADMIN_TOKEN} or switching {@code BRIDGE_OIDC_OWNER_SUBJECT} changes this digest and invalidates existing browser JWTs.
     */
    public String ownerConfigFingerprint() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((authMode.wire() + "|").getBytes(StandardCharsets.UTF_8));
            if (authMode == AdminAuthMode.OIDC) {
                md.update((oidcIssuer + "|" + oidcClientId + "|" + oidcOwnerSubject).getBytes(StandardCharsets.UTF_8));
            } else if (adminToken != null) {
                char[] revealed = adminToken.reveal();
                try {
                    byte[] bytes = encodeUtf8(revealed);
                    try {
                        md.update(bytes);
                    } finally {
                        Arrays.fill(bytes, (byte) 0);
                    }
                } finally {
                    Arrays.fill(revealed, '\0');
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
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
