package io.github.jaeseongs95.opermand.app.oauth;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;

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
@Component
public final class OAuthUriPolicy {

    private static final String SCHEME_HTTPS = "https";
    private static final String SCHEME_HTTP = "http";
    private static final String WILDCARD_SUFFIX = "/*";
    private static final String LABEL_REDIRECT_URI = "Redirect URI";

    public void validateRedirectUriForRegistration(String rawUri, OAuthRegistrationKind registrationKind) {
        if (rawUri == null || rawUri.isBlank() || rawUri.length() > 2000) {
            throw new IllegalArgumentException("Redirect URI must be 1..2000 characters");
        }
        Objects.requireNonNull(registrationKind, "registrationKind");
        boolean wildcard = rawUri.endsWith(WILDCARD_SUFFIX);
        if (wildcard && registrationKind != OAuthRegistrationKind.MANUAL) {
            throw new IllegalArgumentException("Wildcard redirect URIs are allowed only for manual clients");
        }
        String parseTarget = wildcard ? rawUri.substring(0, rawUri.length() - 1) + "wildcard" : rawUri;
        URI uri = parseStrictUri(parseTarget);
        rejectUserInfoOrFragment(uri, LABEL_REDIRECT_URI);
        rejectUnsafePathSegments(uri.getRawPath(), LABEL_REDIRECT_URI);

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
        URI candidateUri = tryParseStrictUri(candidate);
        if (candidateUri == null || candidateUri.getRawFragment() != null || candidateUri.getRawUserInfo() != null
            || hasUnsafePathSegments(candidateUri.getRawPath())) {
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
        URI regUri = tryParseStrictUri(registered);
        if (regUri == null) {
            return false;
        }
        String regHost = lower(regUri.getHost());
        String candHost = lower(candidateUri.getHost());
        if (!SCHEME_HTTP.equals(lower(regUri.getScheme())) || !SCHEME_HTTP.equals(lower(candidateUri.getScheme()))
            || regHost == null || !isLoopbackHost(regHost) || !regHost.equals(candHost)) {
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
        URI prefixUri = tryParseStrictUri(prefixBase);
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

    private static boolean matchesSingleSegmentTail(String fixedPrefix, String rawCandPath) {
        if (fixedPrefix == null || fixedPrefix.isEmpty() || "/".equals(fixedPrefix) || rawCandPath == null) {
            return false;
        }
        String expectedStart = fixedPrefix.endsWith("/") ? fixedPrefix : fixedPrefix + "/";
        if (!rawCandPath.startsWith(expectedStart)) {
            return false;
        }
        String tail = rawCandPath.substring(expectedStart.length());
        if (tail.isEmpty() || tail.contains("/") || tail.contains("\\") || tail.contains(";")
            || ".".equals(tail) || "..".equals(tail)) {
            return false;
        }
        String lowerTail = tail.toLowerCase(Locale.ROOT);
        return !lowerTail.contains("%2f") && !lowerTail.contains("%5c") && !lowerTail.contains("%2e");
    }

    /**
     * ADR-0014 2: a dynamically registered client may redirect only to loopback {@code http://} or to an {@code https://}
     * host on the owner's exact-host allowlist ({@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}); an empty list means loopback only.
     */
    public boolean isAllowedDcrRedirect(String rawUri, OAuthRuntimePolicy policy) {
        URI uri = tryParseStrictUri(rawUri == null ? "" : rawUri.trim());
        if (uri == null || policy == null) {
            return false;
        }
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if (host == null || host.isBlank()) {
            return false;
        }
        if (isLoopbackHost(host)) {
            return SCHEME_HTTP.equals(scheme) || SCHEME_HTTPS.equals(scheme);
        }
        return SCHEME_HTTPS.equals(scheme) && policy.allowsDcrRedirectHost(host);
    }

    public String normalizeResourceUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Resource URL must not be blank");
        }
        URI uri = parseStrictUri(raw.trim());
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if (host == null || host.isBlank()
            || (!SCHEME_HTTPS.equals(scheme) && !(SCHEME_HTTP.equals(scheme) && isLoopbackHost(host)))
            || uri.getRawFragment() != null || uri.getRawUserInfo() != null || uri.getRawQuery() != null) {
            throw new IllegalArgumentException("Invalid OAuth resource URL: " + raw);
        }
        rejectUnsafePathSegments(uri.getRawPath(), "Resource URL");
        String path = normalizeResourcePath(uri.getRawPath());
        return formatOrigin(scheme, host, uri.getPort()) + path;
    }

    public String originOf(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL must not be blank");
        }
        URI uri = parseStrictUri(rawUrl.trim());
        String scheme = lower(uri.getScheme());
        String host = requireHost(uri, "URL");
        return formatOrigin(scheme, host, uri.getPort());
    }

    public String hostOf(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL must not be blank");
        }
        URI uri = parseStrictUri(rawUrl.trim());
        String host = requireHost(uri, "URL");
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    public boolean isLoopbackHost(String host) {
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
        return host;
    }

    private static void rejectUserInfoOrFragment(URI uri, String label) {
        if (uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(label + " must not contain userinfo or fragment");
        }
    }

    private static void rejectUnsafePathSegments(String rawPath, String label) {
        if (hasUnsafePathSegments(rawPath)) {
            throw new IllegalArgumentException(label + " must not contain dot segments, backslashes, or encoded path separators");
        }
    }

    private static boolean hasUnsafePathSegments(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String lower = rawPath.toLowerCase(Locale.ROOT);
        if (lower.contains("\\") || lower.contains("//") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e")) {
            return true;
        }
        String[] segments = rawPath.split("/", -1);
        for (String seg : segments) {
            if (".".equals(seg) || "..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    private static URI parseStrictUri(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("URI must not be blank");
        }
        try {
            URI uri = new URI(raw);
            if (!uri.isAbsolute() || uri.isOpaque()) {
                throw new IllegalArgumentException("URI must be absolute and hierarchical");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Malformed URI: " + e.getMessage(), e);
        }
    }

    private static URI tryParseStrictUri(String raw) {
        try {
            return parseStrictUri(raw);
        } catch (IllegalArgumentException e) {
            return null;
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
