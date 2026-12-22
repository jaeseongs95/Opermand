package io.github.jaeseongs95.opermand.client;

import java.util.Locale;

import org.jspecify.annotations.NonNull;

/**
 * Validates HTTP Bearer tokens and {@code Authorization} header values before they reach
 * {@code java.net.http.HttpRequest.Builder}, and sanitizes exception messages so raw tokens
 * are never echoed into CLI error JSON or daemon logs.
 */
public record BearerTokens(String value) {

    private static final String INVALID_TOKEN_MESSAGE =
        "Authentication token contains invalid characters (whitespace or control characters are forbidden)";
    private static final String INVALID_AUTH_HEADER_MESSAGE =
        "Authorization header contains invalid characters";
    private static final String REDACTED_MESSAGE =
        "Authentication or HTTP header validation failed";

    public BearerTokens {
        value = requireValidToken(value);
    }

    /** Formats this validated token as an HTTP {@code Authorization} header value. */
    public String authorizationHeader() {
        return "Bearer " + value;
    }

    @Override
    public @NonNull String toString() {
        return "BearerTokens[REDACTED]";
    }

    /**
     * Strips surrounding ASCII spaces and validates a raw bearer token.
     * Rejects all control characters (including leading or trailing NUL, BEL, ESC, CR, LF, and TAB),
     * internal spaces, and non-ASCII bytes without echoing the token value in the exception message.
     */
    public static String requireValidToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw new IllegalArgumentException("Authentication token must not be blank");
        }
        String stripped = stripAsciiSpaces(rawToken);
        if (!isValidTokenValue(stripped)) {
            throw new IllegalArgumentException(INVALID_TOKEN_MESSAGE);
        }
        return stripped;
    }

    /**
     * Removes a single trailing line ending ({@code \r\n}, {@code \n}, or {@code \r}) from text
     * read from a token file or stdin without stripping leading newlines or other control characters
     * such as NUL, BEL, or ESC.
     */
    public static String stripTrailingLineEndings(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int end = raw.length();
        if (raw.charAt(end - 1) == '\n') {
            end--;
            if (end > 0 && raw.charAt(end - 1) == '\r') {
                end--;
            }
        } else if (raw.charAt(end - 1) == '\r') {
            end--;
        }
        return raw.substring(0, end);
    }

    /**
     * Trims leading and trailing ASCII space ({@code 0x20}) characters only, preserving all other
     * whitespace and control characters so callers can reject them explicitly.
     */
    public static String stripAsciiSpaces(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == ' ') {
            start++;
        }
        while (end > start && text.charAt(end - 1) == ' ') {
            end--;
        }
        return text.substring(start, end);
    }

    /** Returns {@code true} when {@code token} consists solely of visible ASCII characters ({@code 0x21..0x7E}). */
    public static boolean isValidTokenValue(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /** Formats a validated {@code Authorization: Bearer <token>} header value. */
    public static String formatBearerHeader(String rawToken) {
        return "Bearer " + requireValidToken(rawToken);
    }

    /**
     * Validates an HTTP {@code Authorization} header value before passing it to {@link java.net.http.HttpRequest.Builder},
     * rejecting control characters, non-ASCII characters, and malformed Bearer tokens without echoing the header.
     */
    public static String requireValidAuthorizationHeader(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new IllegalArgumentException("Authorization header must not be blank");
        }
        for (int i = 0; i < authorizationHeader.length(); i++) {
            char c = authorizationHeader.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new IllegalArgumentException(INVALID_AUTH_HEADER_MESSAGE);
            }
        }
        String lower = authorizationHeader.toLowerCase(Locale.ROOT);
        if (lower.startsWith("bearer ")) {
            String tokenPart = authorizationHeader.substring(7);
            if (tokenPart.isEmpty() || !isValidTokenValue(tokenPart)) {
                throw new IllegalArgumentException(INVALID_TOKEN_MESSAGE);
            }
        }
        return authorizationHeader;
    }

    /**
     * Validates an arbitrary HTTP header name and value so JDK {@code HttpRequest.Builder} never
     * throws an exception echoing a sensitive header value.
     */
    public static void requireValidHeader(String name, String value) {
        if (name == null || name.isBlank() || value == null) {
            throw new IllegalArgumentException("HTTP header name and value must not be null or blank");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new IllegalArgumentException("HTTP header name contains invalid characters");
            }
        }
        if ("authorization".equalsIgnoreCase(name)) {
            requireValidAuthorizationHeader(value);
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c > 0x7E) {
                throw new IllegalArgumentException("HTTP header '" + name + "' contains invalid characters");
            }
        }
    }

    /**
     * Sanitizes an exception message before external output or logging so accidental JDK header
     * validation messages containing raw Bearer credentials are never emitted.
     */
    public static String sanitizeExceptionMessage(String message) {
        if (message == null || message.isBlank()) {
            return message;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("bearer ")
            || lower.contains("invalid header value")
            || lower.contains("authorization:")) {
            return REDACTED_MESSAGE;
        }
        return stripControlChars(message);
    }

    private static String stripControlChars(String text) {
        StringBuilder cleaned = null;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp)
                || type == Character.FORMAT
                || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR) {
                if (cleaned == null) {
                    cleaned = new StringBuilder(text.length());
                    cleaned.append(text, 0, i);
                }
                cleaned.append(' ');
            } else if (cleaned != null) {
                cleaned.appendCodePoint(cp);
            }
            i += charCount;
        }
        return cleaned == null ? text : cleaned.toString();
    }
}
