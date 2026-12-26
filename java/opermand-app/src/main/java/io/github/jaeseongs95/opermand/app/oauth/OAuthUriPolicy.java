package io.github.jaeseongs95.opermand.app.oauth;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;


import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

/**
 * OAuth 2.1 redirect URI and RFC 8707 resource URI policy.
 *
 * <ul>
 *   <li>Allows only {@code https://} or loopback {@code http://127.0.0.1}, {@code http://[::1]}, {@code http://localhost}.</li>
 *   <li>Rejects custom URI schemes, userinfo, fragments, dot-segments, and encoded path separators.</li>
 *   <li>Supports RFC 8252 dynamic loopback port matching.</li>
 *   <li>For {@code MANUAL} {@code https://} entries, allows a trailing single-segment {@code /*} wildcard only when at least one
 *       fixed path segment precedes it (forbidding {@code https://host/*}) and matches on undecoded {@code getRawPath()}.</li>
 * </ul>
 */
public final class OAuthUriPolicy {

    private static final String SCHEME_HTTPS = "https";
    private static final String SCHEME_HTTP = "http";
    private static final String WILDCARD_SUFFIX = "/*";
    private static final String LABEL_REDIRECT_URI = "Redirect URI";

    public void validateRedirectUriForRegistration(String rawUri, OAuthRegistrationKind registrationKind) {
        if (rawUri == null) {
            throw new IllegalArgumentException("Redirect URI must be 1..2000 characters");
        }
        rejectInvalidOrHidden(rawUri, LABEL_REDIRECT_URI);
        rejectOuterWhitespace(rawUri, LABEL_REDIRECT_URI);
        if (rawUri.isEmpty() || rawUri.length() > 2000) {
            throw new IllegalArgumentException("Redirect URI must be 1..2000 characters");
        }
        Objects.requireNonNull(registrationKind, "registrationKind");
        boolean wildcard = rawUri.endsWith(WILDCARD_SUFFIX);
        if (wildcard && registrationKind != OAuthRegistrationKind.MANUAL) {
            throw new IllegalArgumentException("Wildcard redirect URIs are allowed only for manual clients");
        }
        String parseTarget = wildcard ? rawUri.substring(0, rawUri.length() - 1) + "wildcard" : rawUri;
        URI uri = parseStrictUri(parseTarget);
        rejectRedirectUserInfoOrFragment(uri);
        rejectUnsafePathSegments(uri.getRawPath(), LABEL_REDIRECT_URI);
        rejectUnsafeQuery(uri.getRawQuery(), LABEL_REDIRECT_URI);

        String scheme = lower(uri.getScheme());
        String host = requireHost(uri, LABEL_REDIRECT_URI);
        if (SCHEME_HTTPS.equals(scheme)) {
            if (wildcard) {
                validateHttpsWildcardPrefix(rawUri, uri);
            }
            return;
        }
        if (SCHEME_HTTP.equals(scheme) && isLoopbackHost(host)) {
            if (wildcard) {
                throw new IllegalArgumentException("Wildcard redirect URIs are allowed only for https://");
            }
            return;
        }
        throw new IllegalArgumentException("Redirect URI must use https:// or loopback http:// (127.0.0.1, [::1], localhost)");
    }

    private static void validateHttpsWildcardPrefix(String rawUri, URI parsedTarget) {
        if (parsedTarget.getRawQuery() != null) {
            throw new IllegalArgumentException("Wildcard redirect URI must not contain a query string");
        }
        String prefixPath = rawUri.substring(0, rawUri.length() - WILDCARD_SUFFIX.length());
        URI prefixUri = parseStrictUri(prefixPath);
        String rawPrefixPath = prefixUri.getRawPath();
        if (rawPrefixPath == null || rawPrefixPath.isEmpty() || "/".equals(rawPrefixPath)) {
            throw new IllegalArgumentException("Root wildcard https://host/* is forbidden; at least one fixed path segment is required");
        }
        rejectUnsafePathSegments(rawPrefixPath, "Wildcard redirect URI prefix");
    }

    public boolean matchesRegisteredRedirectUri(String candidate, List<String> registeredUris, OAuthRegistrationKind kind) {
        if (candidate == null || candidate.isBlank() || registeredUris == null || registeredUris.isEmpty() || kind == null) {
            return false;
        }
        URI candidateUri = tryParseStrictUri(candidate).orElse(null);
        if (candidateUri == null || candidateUri.getRawFragment() != null || candidateUri.getRawUserInfo() != null
            || hasUnsafePathSegments(candidateUri.getRawPath()) || hasUnsafeQuery(candidateUri.getRawQuery())) {
            return false;
        }
        String scheme = lower(candidateUri.getScheme());
        String host = lower(candidateUri.getHost());
        if (host == null || host.isBlank() || host.endsWith(".")
            || (!SCHEME_HTTPS.equals(scheme) && !(SCHEME_HTTP.equals(scheme) && isLoopbackHost(host)))) {
            return false;
        }
        for (String registered : registeredUris) {
            if (registered != null && matchesSingle(candidate, candidateUri, registered, kind)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesSingle(String candidate, URI candidateUri, String registered, OAuthRegistrationKind kind) {
        if (candidate.equals(registered)) {
            return true;
        }
        if (registered.endsWith(WILDCARD_SUFFIX)) {
            return kind == OAuthRegistrationKind.MANUAL && matchesHttpsWildcard(candidateUri, registered);
        }
        return matchesLoopbackDynamicPort(candidateUri, registered);
    }

    private boolean matchesLoopbackDynamicPort(URI candidateUri, String registered) {
        URI regUri = tryParseStrictUri(registered).orElse(null);
        if (regUri == null) {
            return false;
        }
        String regHost = lower(regUri.getHost());
        String candHost = lower(candidateUri.getHost());
        if (!SCHEME_HTTP.equals(lower(regUri.getScheme())) || !SCHEME_HTTP.equals(lower(candidateUri.getScheme()))
            || !isLoopbackHost(regHost) || !regHost.equals(candHost)) {
            return false;
        }
        String regPath = regUri.getRawPath() == null ? "" : regUri.getRawPath();
        String candPath = candidateUri.getRawPath() == null ? "" : candidateUri.getRawPath();
        return regPath.equals(candPath) && Objects.equals(regUri.getRawQuery(), candidateUri.getRawQuery());
    }

    private boolean matchesHttpsWildcard(URI candidateUri, String registeredWildcard) {
        if (!SCHEME_HTTPS.equals(lower(candidateUri.getScheme()))
            || candidateUri.getRawQuery() != null || candidateUri.getRawFragment() != null || candidateUri.getRawUserInfo() != null) {
            return false;
        }
        String prefixBase = registeredWildcard.substring(0, registeredWildcard.length() - WILDCARD_SUFFIX.length());
        URI prefixUri = tryParseStrictUri(prefixBase).orElse(null);
        if (prefixUri == null || !SCHEME_HTTPS.equals(lower(prefixUri.getScheme()))) {
            return false;
        }
        String prefixHost = lower(prefixUri.getHost());
        String candHost = lower(candidateUri.getHost());
        if (prefixHost == null || !prefixHost.equals(candHost) || effectivePort(prefixUri) != effectivePort(candidateUri)) {
            return false;
        }
        return matchesSingleSegmentTail(prefixUri.getRawPath(), candidateUri.getRawPath());
    }

    private static final int MAX_PERCENT_DECODE_PASSES = 16;

    private static boolean matchesSingleSegmentTail(String fixedPrefix, String rawCandPath) {
        if (fixedPrefix == null || fixedPrefix.isEmpty() || "/".equals(fixedPrefix) || rawCandPath == null) {
            return false;
        }
        String expectedStart = fixedPrefix.endsWith("/") ? fixedPrefix : fixedPrefix + "/";
        if (!rawCandPath.startsWith(expectedStart)) {
            return false;
        }
        String tail = rawCandPath.substring(expectedStart.length());
        if (tail.isEmpty() || tail.contains("/") || ".".equals(tail) || "..".equals(tail)) {
            return false;
        }
        return !hasUnsafePathSegments(tail);
    }

    /**
     * A dynamically registered client may redirect only to loopback {@code http://} or to an {@code https://}
     * host on the owner's exact-host allowlist ({@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}); an empty list means loopback only.
     */
    public boolean isAllowedDcrRedirect(String rawUri, OAuthRuntimePolicy policy) {
        if (rawUri == null || policy == null || Utf8Text.hasInvalidOrHiddenCharacters(rawUri)
            || new Utf8Text(rawUri).hasOuterWhitespace()) {
            return false;
        }
        URI uri = tryParseStrictUri(rawUri).orElse(null);
        if (uri == null || uri.getRawFragment() != null || uri.getRawUserInfo() != null
            || rawUri.contains(WILDCARD_SUFFIX)
            || hasUnsafePathSegments(uri.getRawPath()) || hasUnsafeQuery(uri.getRawQuery())) {
            return false;
        }
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if (host == null || host.isBlank() || host.endsWith(".")) {
            return false;
        }
        if (isLoopbackHost(host)) {
            return SCHEME_HTTP.equals(scheme) || SCHEME_HTTPS.equals(scheme);
        }
        return SCHEME_HTTPS.equals(scheme) && policy.allowsDcrRedirectHost(host);
    }

    /**
     * Validates the three OAuth server URLs against required presence for the enabled modes,
     * strict URL syntax, authorization endpoint path, and cross-URL invariants.
     */
    public static void validateConfiguredUrls(
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl,
        boolean mcpEnabled,
        boolean adminEnabled
    ) {
        if (publicUrl != null) {
            rejectInvalidOrHidden(publicUrl, "BRIDGE_OAUTH_PUBLIC_URL");
        }
        if (authorizationUrl != null) {
            rejectInvalidOrHidden(authorizationUrl, "BRIDGE_OAUTH_AUTHORIZATION_URL");
        }
        if (adminMcpResourceUrl != null) {
            rejectInvalidOrHidden(adminMcpResourceUrl, "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");
        }
        String pub = publicUrl == null ? "" : publicUrl;
        String auth = authorizationUrl == null ? "" : authorizationUrl;
        String adminRes = adminMcpResourceUrl == null ? "" : adminMcpResourceUrl;
        if (!pub.isEmpty()) {
            rejectOuterWhitespace(pub, "BRIDGE_OAUTH_PUBLIC_URL");
        }
        if (!auth.isEmpty()) {
            rejectOuterWhitespace(auth, "BRIDGE_OAUTH_AUTHORIZATION_URL");
        }
        if (!adminRes.isEmpty()) {
            rejectOuterWhitespace(adminRes, "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL");
        }
        if (mcpEnabled) {
            if (pub.isEmpty()) {
                throw new IllegalArgumentException("BRIDGE_OAUTH_PUBLIC_URL is required when BRIDGE_OAUTH_ENABLED=true");
            }
            if (auth.isEmpty()) {
                throw new IllegalArgumentException("BRIDGE_OAUTH_AUTHORIZATION_URL is required when BRIDGE_OAUTH_ENABLED=true");
            }
        }
        if (adminEnabled && adminRes.isEmpty()) {
            throw new IllegalArgumentException("BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL is required when BRIDGE_ADMIN_OAUTH_ENABLED=true");
        }
        validateNonEmptyUrlCrossInvariants(pub, auth, adminRes);
    }

    /**
     * Validates syntax and cross-URL invariants for every non-empty OAuth URL.
     * Empty or null values are skipped so partial or cleared configurations remain valid while OAuth is OFF.
     */
    public static void validateNonEmptyUrlCrossInvariants(
        String publicUrl,
        String authorizationUrl,
        String adminMcpResourceUrl
    ) {
        String normPub = normalizeOptionalResourceUrl(publicUrl);
        String normAuth = normalizeOptionalResourceUrl(authorizationUrl);
        String normAdminRes = normalizeOptionalResourceUrl(adminMcpResourceUrl);

        if (normAuth != null) {
            validateAuthorizationEndpointPath(normAuth);
        }
        if (normPub != null && normAdminRes != null && !normPub.equals(normAdminRes)) {
            throw new IllegalArgumentException(
                "BRIDGE_OAUTH_PUBLIC_URL and BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL must refer to the same MCP resource URL"
            );
        }
        String authOrigin = normAuth == null ? null : originOfValue(normAuth);
        if (authOrigin != null && normPub != null && authOrigin.equals(originOfValue(normPub))) {
            throw new IllegalArgumentException(
                "BRIDGE_OAUTH_AUTHORIZATION_URL must not share the same origin as BRIDGE_OAUTH_PUBLIC_URL"
            );
        }
        if (authOrigin != null && normAdminRes != null && authOrigin.equals(originOfValue(normAdminRes))) {
            throw new IllegalArgumentException(
                "BRIDGE_OAUTH_AUTHORIZATION_URL must not share the same origin as BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL"
            );
        }
    }

    private static String normalizeOptionalResourceUrl(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        rejectInvalidOrHidden(raw, "Resource URL");
        rejectOuterWhitespace(raw, "Resource URL");
        return normalizeResourceUrlValue(raw);
    }

    private static void validateAuthorizationEndpointPath(String normalizedAuthUrl) {
        URI authUri = parseStrictUri(normalizedAuthUrl);
        String authPath = normalizeResourcePath(authUri.getRawPath());
        if (!authPath.endsWith("/oauth/authorize")) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_AUTHORIZATION_URL path must end with /oauth/authorize");
        }
    }

    public String normalizeResourceUrl(String raw) {
        return normalizeResourceUrlValue(raw);
    }

    private static String normalizeResourceUrlValue(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Resource URL must not be blank");
        }
        rejectInvalidOrHidden(raw, "Resource URL");
        rejectOuterWhitespace(raw, "Resource URL");
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Resource URL must not be blank");
        }
        URI uri = parseStrictUri(raw);
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if (host == null || host.isBlank() || host.endsWith(".")
            || (!SCHEME_HTTPS.equals(scheme) && !(SCHEME_HTTP.equals(scheme) && isLoopbackHostValue(host)))
            || uri.getRawFragment() != null || uri.getRawUserInfo() != null || uri.getRawQuery() != null) {
            throw new IllegalArgumentException("Invalid OAuth resource URL: " + raw);
        }
        rejectUnsafePathSegments(uri.getRawPath(), "Resource URL");
        String path = normalizeResourcePath(uri.getRawPath());
        return formatOrigin(scheme, host, uri.getPort()) + path;
    }

    public String originOf(String rawUrl) {
        return originOfValue(rawUrl);
    }

    private static String originOfValue(String rawUrl) {
        URI uri = parseNonBlankUrl(rawUrl);
        rejectNonRedirectUserInfo(uri, "URL");
        String scheme = lower(uri.getScheme());
        String host = requireHost(uri, "URL");
        return formatOrigin(scheme, host, uri.getPort());
    }

    public String hostOf(String rawUrl) {
        URI uri = parseNonBlankUrl(rawUrl);
        rejectNonRedirectUserInfo(uri, "URL");
        String host = requireHost(uri, "URL");
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static void rejectNonRedirectUserInfo(URI uri, String label) {
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(label + " must not contain userinfo");
        }
    }

    private static URI parseNonBlankUrl(String rawUrl) {
        if (rawUrl == null) {
            throw new IllegalArgumentException("URL must not be blank");
        }
        rejectInvalidOrHidden(rawUrl, "URL");
        rejectOuterWhitespace(rawUrl, "URL");
        if (rawUrl.isEmpty()) {
            throw new IllegalArgumentException("URL must not be blank");
        }
        return parseStrictUri(rawUrl);
    }

    public boolean isLoopbackHost(String host) {
        return isLoopbackHostValue(host);
    }

    private static boolean isLoopbackHostValue(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(normalized) || "localhost".equals(normalized) || "::1".equals(normalized) || "[::1]".equals(normalized);
    }

    private static String normalizeResourcePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return "";
        }
        String normalized = rawPath;
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return "/".equals(normalized) ? "" : normalized;
    }

    private static String formatOrigin(String scheme, String host, int port) {
        boolean omitPort = (port == -1) || (SCHEME_HTTPS.equals(scheme) && port == 443) || (SCHEME_HTTP.equals(scheme) && port == 80);
        String hostPart = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return scheme + "://" + hostPart + (omitPort ? "" : ":" + port);
    }

    private static String requireHost(URI uri, String label) {
        String host = lower(uri.getHost());
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException(label + " must have a host");
        }
        if (host.endsWith(".")) {
            throw new IllegalArgumentException(label + " host must not end with a trailing dot");
        }
        return host;
    }

    private static void rejectRedirectUserInfoOrFragment(URI uri) {
        if (uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(LABEL_REDIRECT_URI + " must not contain userinfo or fragment");
        }
    }

    private static void rejectUnsafePathSegments(String rawPath, String label) {
        if (hasUnsafePathSegments(rawPath)) {
            throw new IllegalArgumentException(label + " must not contain dot segments, semicolons, backslashes, or encoded path separators");
        }
    }

    private static void rejectUnsafeQuery(String rawQuery, String label) {
        if (hasUnsafeQuery(rawQuery)) {
            throw new IllegalArgumentException(label + " query must not contain control, hidden, malformed UTF-8, semicolons, or encoded path separators");
        }
    }

    private static boolean hasUnsafePathSegments(String rawPath) {
        return hasUnsafeEncodedComponent(rawPath, true);
    }

    private static boolean hasUnsafeQuery(String rawQuery) {
        return hasUnsafeEncodedComponent(rawQuery, false);
    }

    private static boolean hasUnsafeEncodedComponent(String raw, boolean isPath) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        String current = raw;
        for (int pass = 0; pass <= MAX_PERCENT_DECODE_PASSES; pass++) {
            if (Utf8Text.hasInvalidOrHiddenCharacters(current) || containsUnsafeComponentForm(current, isPath, pass)) {
                return true;
            }
            if (current.indexOf('%') < 0) {
                return false;
            }
            String decoded = decodePercentEscapesUtf8StrictOnce(current);
            if (decoded == null) {
                return true;
            }
            if (decoded.equals(current)) {
                return false;
            }
            current = decoded;
        }
        return true;
    }

    private static boolean containsUnsafeComponentForm(String value, boolean isPath, int pass) {
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains(";") || lower.contains("%3b") || containsControlOrEncodedControl(lower)) {
            return true;
        }
        if (!isPath) {
            if (pass == 0) {
                return lower.contains("%252f") || lower.contains("%255c");
            }
            return lower.contains("%2f") || lower.contains("%5c");
        }
        if (lower.contains("\\") || lower.contains("//")
            || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e")) {
            return true;
        }
        String[] segments = value.split("/", -1);
        for (String seg : segments) {
            if (".".equals(seg) || "..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControlOrEncodedControl(String lower) {
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return true;
            }
            if (c == '%' && i + 2 < lower.length()) {
                int hi = hexDigit(lower.charAt(i + 1));
                int lo = hexDigit(lower.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    int decoded = (hi << 4) | lo;
                    if (decoded <= 0x1F || decoded == 0x7F) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String decodePercentEscapesUtf8StrictOnce(String value) {
        StringBuilder sb = null;
        ByteArrayOutputStream run = null;
        int len = value.length();
        int i = 0;
        while (i < len) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = hexDigit(value.charAt(i + 1));
                int lo = hexDigit(value.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    if (sb == null) {
                        sb = new StringBuilder(len);
                        sb.append(value, 0, i);
                    }
                    if (run == null) {
                        run = new ByteArrayOutputStream(16);
                    }
                    run.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            if (run != null && run.size() > 0) {
                if (!appendDecodedUtf8(sb, run.toByteArray())) {
                    return null;
                }
                run.reset();
            }
            if (sb != null) {
                sb.append(c);
            }
            i++;
        }
        if (run != null && run.size() > 0 && !appendDecodedUtf8(sb, run.toByteArray())) {
            return null;
        }
        return sb == null ? value : sb.toString();
    }

    private static boolean appendDecodedUtf8(StringBuilder sb, byte[] bytes) {
        try {
            sb.append(StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static int hexDigit(char c) {
        return c < 128 ? Character.digit(c, 16) : -1;
    }

    private static void rejectInvalidOrHidden(String raw, String label) {
        if (Utf8Text.hasInvalidOrHiddenCharacters(raw)) {
            throw new IllegalArgumentException(label + " must not contain control, format, or invalid Unicode characters");
        }
    }

    private static void rejectOuterWhitespace(String raw, String label) {
        if (new Utf8Text(raw).hasOuterWhitespace()) {
            throw new IllegalArgumentException(label + " must not have leading or trailing whitespace");
        }
    }

    private static URI parseStrictUri(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("URI must not be blank");
        }
        rejectInvalidOrHidden(raw, "URI");
        rejectOuterWhitespace(raw, "URI");
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("URI must not be blank");
        }
        try {
            URI uri = new URI(raw);
            if (!uri.isAbsolute() || uri.isOpaque()) {
                throw new IllegalArgumentException("URI must be absolute and hierarchical");
            }
            validateRawAuthorityPort(uri.getRawAuthority());
            int port = uri.getPort();
            if (port != -1 && (port < 1 || port > 65535)) {
                throw new IllegalArgumentException("URI port must be between 1 and 65535");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Malformed URI: " + e.getMessage(), e);
        }
    }

    private static void validateRawAuthorityPort(String rawAuthority) {
        String portText = extractRawPort(rawAuthority);
        if (portText == null) {
            return;
        }
        if (portText.isEmpty()) {
            throw new IllegalArgumentException("URI port must not be empty");
        }
        if (portText.charAt(0) == '0') {
            throw new IllegalArgumentException("URI port must not have leading zeros");
        }
        for (int i = 0; i < portText.length(); i++) {
            char c = portText.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("URI port must contain only ASCII digits");
            }
        }
    }

    private static String extractRawPort(String rawAuthority) {
        if (rawAuthority == null || rawAuthority.isEmpty()) {
            return null;
        }
        int at = rawAuthority.lastIndexOf('@');
        String hostPort = at >= 0 ? rawAuthority.substring(at + 1) : rawAuthority;
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            return (close >= 0 && close + 1 < hostPort.length() && hostPort.charAt(close + 1) == ':')
                ? hostPort.substring(close + 2)
                : null;
        }
        int colon = hostPort.indexOf(':');
        return colon >= 0 ? hostPort.substring(colon + 1) : null;
    }

    private static Optional<URI> tryParseStrictUri(String raw) {
        try {
            return Optional.of(parseStrictUri(raw));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return SCHEME_HTTPS.equals(lower(uri.getScheme())) ? 443 : 80;
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
