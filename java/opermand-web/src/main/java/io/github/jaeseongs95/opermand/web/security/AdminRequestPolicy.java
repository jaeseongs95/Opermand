package io.github.jaeseongs95.opermand.web.security;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * Enforces {@code Origin == BRIDGE_ADMIN_ORIGIN} rules for browser mutations, token login, and Bearer requests carrying an {@code Origin} header,
 * and applies standard admin response headers ({@code Cache-Control: no-store}, {@code X-Content-Type-Options: nosniff}).
 */
public class AdminRequestPolicy {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    private static final int MAX_BODY_BUFFER_BYTES = 8192;

    private final WebSecuritySettings settings;

    public AdminRequestPolicy(WebSecuritySettings settings) {
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /** Parsed outcome of inspecting all {@code Origin} headers on a request. */
    sealed interface OriginHeader permits OriginHeader.Absent, OriginHeader.Single, OriginHeader.Invalid {
        record Absent() implements OriginHeader {
        }

        record Single(String value) implements OriginHeader {
        }

        record Invalid() implements OriginHeader {
        }
    }

    /**
     * Reads all {@code Origin} header values and fails closed ({@link OriginHeader.Invalid})
     * when multiple {@code Origin} headers, comma-delimited lists, whitespace, or blank values are present.
     */
    static OriginHeader readOriginHeader(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders(HttpHeaders.ORIGIN);
        if (headers == null) {
            String single = request.getHeader(HttpHeaders.ORIGIN);
            if (single == null) {
                return new OriginHeader.Absent();
            }
            return isAmbiguousOriginValue(single) ? new OriginHeader.Invalid() : new OriginHeader.Single(single);
        }
        String first = null;
        int count = 0;
        while (headers.hasMoreElements()) {
            String value = headers.nextElement();
            count++;
            if (count > 1 || value == null || isAmbiguousOriginValue(value)) {
                return new OriginHeader.Invalid();
            }
            first = value;
        }
        if (count == 0) {
            return new OriginHeader.Absent();
        }
        return new OriginHeader.Single(first);
    }

    private static boolean isAmbiguousOriginValue(String value) {
        if (Utf8Text.hasInvalidOrHiddenCharacters(value) || value.isBlank()) {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ',' || Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                return true;
            }
        }
        return false;
    }

    /** Returns {@code true} if {@code method} is an HTTP state-changing method requiring an exact Origin match in the browser chain. */
    public boolean isUnsafeMethod(String method) {
        return method != null && !SAFE_METHODS.contains(method.toUpperCase(Locale.ROOT));
    }

    /** Checks whether a mandatory single {@code Origin} header is present and strictly equals {@code BRIDGE_ADMIN_ORIGIN}. */
    public boolean hasMatchingRequiredOrigin(HttpServletRequest request) {
        String configured = settings.adminOrigin();
        if (configured.isEmpty()) {
            return false;
        }
        return readOriginHeader(request) instanceof OriginHeader.Single(String value) && configured.equals(value);
    }

    /** Checks whether an optional {@code Origin} header (e.g. on Bearer requests or GETs) is either absent or a single header equal to {@code BRIDGE_ADMIN_ORIGIN}. */
    public boolean isOptionalOriginAllowed(HttpServletRequest request) {
        return switch (readOriginHeader(request)) {
            case OriginHeader.Absent ignored -> true;
            case OriginHeader.Single single -> {
                String configured = settings.adminOrigin();
                yield !configured.isEmpty() && configured.equals(single.value());
            }
            case OriginHeader.Invalid ignored -> false;
        };
    }

    /** Applies standard non-cacheable, no-sniff headers to every response. */
    public void applyStandardHeaders(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
    }

    /** Outcome of inspecting all occurrences of a single-valued HTTP header. */
    public sealed interface HeaderValue permits HeaderValue.Absent, HeaderValue.Single, HeaderValue.Duplicate {
        record Absent() implements HeaderValue {
        }

        record Single(String value) implements HeaderValue {
        }

        record Duplicate() implements HeaderValue {
        }
    }

    /** Reads a header value while distinguishing absent, single, and duplicated occurrences. */
    public static HeaderValue readHeaderValue(HttpServletRequest request, String headerName) {
        Enumeration<String> headers = request.getHeaders(headerName);
        if (headers == null) {
            String single = request.getHeader(headerName);
            return single == null ? new HeaderValue.Absent() : new HeaderValue.Single(single);
        }
        String single = null;
        int count = 0;
        while (headers.hasMoreElements()) {
            single = headers.nextElement();
            count++;
            if (count > 1) {
                return new HeaderValue.Duplicate();
            }
        }
        if (count == 0) {
            return new HeaderValue.Absent();
        }
        return single == null ? new HeaderValue.Duplicate() : new HeaderValue.Single(single);
    }

    /** Reads a header value only when it appears at most once; returns {@code null} when absent or duplicated. */
    public static String readSingleHeader(HttpServletRequest request, String headerName) {
        return readHeaderValue(request, headerName) instanceof HeaderValue.Single(String value) ? value : null;
    }

    /** Returns {@code true} when {@code Content-Encoding} is absent or a single safe blank/{@code identity} value without control or hidden characters. */
    public static boolean hasAllowedContentEncoding(HttpServletRequest request) {
        return switch (readHeaderValue(request, HttpHeaders.CONTENT_ENCODING)) {
            case HeaderValue.Absent ignored -> true;
            case HeaderValue.Duplicate ignored -> false;
            case HeaderValue.Single(String value) -> isAllowedContentEncoding(value);
        };
    }

    private static boolean isAllowedContentEncoding(String contentEncoding) {
        if (contentEncoding == null) {
            return true;
        }
        if (Utf8Text.hasInvalidOrHiddenCharacters(contentEncoding)) {
            return false;
        }
        return contentEncoding.isBlank() || "identity".equalsIgnoreCase(contentEncoding.trim());
    }

    /**
     * Checks that a single {@code Content-Type} header is present (rejecting duplicate headers and control/hidden characters)
     * and matches {@code expectedMediaType}. When {@code exact} is {@code true}, no parameters are permitted; otherwise only
     * a single {@code charset=utf-8} parameter is permitted.
     */
    public static boolean hasMediaType(HttpServletRequest request, String expectedMediaType, boolean exact) {
        String contentType = readSingleHeader(request, HttpHeaders.CONTENT_TYPE);
        if (contentType == null || Utf8Text.hasInvalidOrHiddenCharacters(contentType)) {
            return false;
        }
        String normalized = contentType.trim().toLowerCase(Locale.ROOT);
        String expected = expectedMediaType.toLowerCase(Locale.ROOT);
        if (exact) {
            return normalized.equals(expected);
        }
        int semi = normalized.indexOf(';');
        if (semi < 0) {
            return normalized.equals(expected);
        }
        if (normalized.indexOf(';', semi + 1) >= 0) {
            return false;
        }
        String base = normalized.substring(0, semi).trim();
        if (!base.equals(expected)) {
            return false;
        }
        String param = normalized.substring(semi + 1).trim();
        int eq = param.indexOf('=');
        if (eq < 0 || param.indexOf('=', eq + 1) >= 0) {
            return false;
        }
        String key = param.substring(0, eq).trim();
        String val = param.substring(eq + 1).trim();
        return "charset".equals(key) && "utf-8".equals(val);
    }

    /** Decodes raw bytes strictly as UTF-8, throwing {@link CharacterCodingException} on malformed or unmappable sequences. */
    public static String decodeUtf8Strict(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    }

    /** Strictly decodes UTF-8 bytes without replacement characters; returns empty on malformed sequences. */
    public static Optional<String> decodeStrictUtf8Optional(byte[] bytes) {
        try {
            return Optional.of(decodeUtf8Strict(bytes));
        } catch (CharacterCodingException ex) {
            return Optional.empty();
        }
    }

    /**
     * Reads up to {@code maxBytes} from {@code request}, checking declared {@code Content-Length} first.
     * Returns {@code null} when the body exceeds {@code maxBytes}.
     */
    public static byte[] readBoundedBytes(HttpServletRequest request, int maxBytes) throws IOException {
        Objects.requireNonNull(request, "request");
        validateMaxBytes(maxBytes);
        if (request.getContentLengthLong() > maxBytes) {
            return null;
        }
        try (InputStream in = request.getInputStream()) {
            return readBoundedBytes(in, maxBytes);
        }
    }

    /**
     * Reads up to {@code maxBytes} from {@code in} without closing it.
     * Returns {@code null} when the stream yields more than {@code maxBytes}.
     */
    public static byte[] readBoundedBytes(InputStream in, long maxBytes) throws IOException {
        Objects.requireNonNull(in, "in");
        validateMaxBytes(maxBytes);
        int bufSize = (int) Math.max(512L, Math.min(maxBytes, MAX_BODY_BUFFER_BYTES));
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(maxBytes, 4096L));
        byte[] buf = new byte[bufSize];
        long total = 0L;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static void validateMaxBytes(long maxBytes) {
        if (maxBytes < 0L) {
            throw new IllegalArgumentException("maxBytes must be non-negative");
        }
    }

    /** Returns {@code true} if {@code value} contains any Unicode whitespace or space separator character. */
    public static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                return true;
            }
        }
        return false;
    }

    /** Extracts a single non-empty {@code Authorization: Bearer <token>} value, rejecting duplicate, hidden/control, or whitespace-containing tokens. */
    public static String extractBearerToken(HttpServletRequest request) {
        String header = readSingleHeader(request, HttpHeaders.AUTHORIZATION);
        if (header == null || Utf8Text.hasInvalidOrHiddenCharacters(header) || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7);
        if (token.isEmpty() || containsWhitespace(token)) {
            return null;
        }
        return token;
    }
}
