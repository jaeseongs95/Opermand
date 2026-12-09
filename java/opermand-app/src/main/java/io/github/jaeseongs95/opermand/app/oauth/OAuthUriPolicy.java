package io.github.jaeseongs95.opermand.app.oauth;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.oauth.OAuthRegistrationKind;

/**
 * OAuth 2.1 redirect URI and RFC 8707 resource URI policy.
 *
 * <ul>
 *   <li>Allows only {@code https://} or loopback {@code http://127.0.0.1}, {@code http://[::1]}, {@code http://localhost}.</li>
 *   <li>Rejects custom URI schemes, userinfo, and fragments.</li>
 *   <li>Supports RFC 8252 dynamic loopback port matching.</li>
 *   <li>For {@code MANUAL} {@code https://} entries, allows a trailing single-segment {@code /*} wildcard only when at least one
 *       fixed path segment precedes it (forbidding {@code https://host/*}) and matches on undecoded {@code getRawPath()}, rejecting
 *       encoded slashes ({@code %2f}/{@code %5c}), dot segments, semicolons, queries, and fragments.</li>
 * </ul>
 */
@Component
public final class OAuthUriPolicy {

    public void validateRedirectUriForRegistration(String rawUri, OAuthRegistrationKind registrationKind) {
        if (rawUri == null || rawUri.isBlank() || rawUri.length() > 2000) {
            throw new IllegalArgumentException("Redirect URI must be 1..2000 characters");
        }
        boolean wildcard = rawUri.endsWith("/*");
        if (wildcard && registrationKind != OAuthRegistrationKind.MANUAL) {
            throw new IllegalArgumentException("Wildcard redirect URIs are allowed only for manual clients");
        }
        String parseTarget = wildcard ? rawUri.substring(0, rawUri.length() - 1) + "wildcard" : rawUri;
        URI uri = parseStrictUri(parseTarget);
        if (uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Redirect URI must not contain userinfo or fragment");
        }
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Redirect URI must have a host");
        }
        if ("https".equals(scheme)) {
            if (wildcard) {
                if (uri.getRawQuery() != null) {
                    throw new IllegalArgumentException("Wildcard redirect URI must not contain a query string");
                }
                String prefixPath = rawUri.substring(0, rawUri.length() - 2);
                URI prefixUri = parseStrictUri(prefixPath);
                String rawPrefixPath = prefixUri.getRawPath();
                if (rawPrefixPath == null || rawPrefixPath.isEmpty() || "/".equals(rawPrefixPath)) {
                    throw new IllegalArgumentException("Root wildcard https://host/* is forbidden; at least one fixed path segment is required");
                }
            }
            return;
        }
        if ("http".equals(scheme) && isLoopbackHost(host)) {
            if (wildcard) {
                throw new IllegalArgumentException("Wildcard redirect URIs are allowed only for https://");
            }
            return;
        }
        throw new IllegalArgumentException("Redirect URI must use https:// or loopback http:// (127.0.0.1, [::1], localhost)");
    }

    public boolean matchesRegisteredRedirectUri(String candidate, List<String> registeredUris, OAuthRegistrationKind kind) {
        if (candidate == null || candidate.isBlank() || registeredUris == null || registeredUris.isEmpty()) {
            return false;
        }
        URI candidateUri;
        try {
            candidateUri = parseStrictUri(candidate);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (candidateUri.getRawFragment() != null || candidateUri.getRawUserInfo() != null) {
            return false;
        }
        for (String registered : registeredUris) {
            if (matchesSingle(candidate, candidateUri, registered, kind)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesSingle(String candidate, URI candidateUri, String registered, OAuthRegistrationKind kind) {
        if (candidate.equals(registered)) {
            return true;
        }
        if (registered.endsWith("/*")) {
            if (kind != OAuthRegistrationKind.MANUAL) {
                return false;
            }
            return matchesHttpsWildcard(candidateUri, registered);
        }
        URI regUri;
        try {
            regUri = parseStrictUri(registered);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if ("http".equals(lower(regUri.getScheme())) && isLoopbackHost(lower(regUri.getHost()))
            && "http".equals(lower(candidateUri.getScheme())) && lower(regUri.getHost()).equals(lower(candidateUri.getHost()))) {
            // RFC 8252 §7.3: loopback redirect URIs allow dynamic port differences when path and query match exactly.
            String regPath = regUri.getRawPath() == null ? "" : regUri.getRawPath();
            String candPath = candidateUri.getRawPath() == null ? "" : candidateUri.getRawPath();
            String regQuery = regUri.getRawQuery();
            String candQuery = candidateUri.getRawQuery();
            return regPath.equals(candPath) && java.util.Objects.equals(regQuery, candQuery);
        }
        return false;
    }

    private boolean matchesHttpsWildcard(URI candidateUri, String registeredWildcard) {
        if (!"https".equals(lower(candidateUri.getScheme()))) {
            return false;
        }
        if (candidateUri.getRawQuery() != null || candidateUri.getRawFragment() != null || candidateUri.getRawUserInfo() != null) {
            return false;
        }
        String prefixBase = registeredWildcard.substring(0, registeredWildcard.length() - 2);
        URI prefixUri;
        try {
            prefixUri = parseStrictUri(prefixBase);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!"https".equals(lower(prefixUri.getScheme()))) {
            return false;
        }
        if (!lower(prefixUri.getHost()).equals(lower(candidateUri.getHost()))) {
            return false;
        }
        if (effectivePort(prefixUri) != effectivePort(candidateUri)) {
            return false;
        }
        String fixedPrefix = prefixUri.getRawPath();
        if (fixedPrefix == null || fixedPrefix.isEmpty() || "/".equals(fixedPrefix)) {
            return false;
        }
        String expectedStart = fixedPrefix.endsWith("/") ? fixedPrefix : fixedPrefix + "/";
        String rawCandPath = candidateUri.getRawPath();
        if (rawCandPath == null || !rawCandPath.startsWith(expectedStart)) {
            return false;
        }
        String tail = rawCandPath.substring(expectedStart.length());
        if (tail.isEmpty() || tail.contains("/") || tail.contains("\\") || tail.contains(";")) {
            return false;
        }
        if (".".equals(tail) || "..".equals(tail)) {
            return false;
        }
        String lowerTail = tail.toLowerCase(Locale.ROOT);
        if (lowerTail.contains("%2f") || lowerTail.contains("%5c") || lowerTail.contains("%2e")) {
            return false;
        }
        return true;
    }

    public String normalizeResourceUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Resource URL must not be blank");
        }
        URI uri = parseStrictUri(raw.trim());
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        if ((!"https".equals(scheme) && !("http".equals(scheme) && isLoopbackHost(host)))
            || host == null || uri.getRawFragment() != null || uri.getRawUserInfo() != null || uri.getRawQuery() != null) {
            throw new IllegalArgumentException("Invalid OAuth resource URL: " + raw);
        }
        int port = uri.getPort();
        boolean omitPort = (port == -1) || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            path = "";
        } else if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        String hostPart = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return scheme + "://" + hostPart + (omitPort ? "" : ":" + port) + path;
    }

    public String originOf(String rawUrl) {
        URI uri = parseStrictUri(rawUrl.trim());
        String scheme = lower(uri.getScheme());
        String host = lower(uri.getHost());
        int port = uri.getPort();
        boolean omitPort = (port == -1) || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
        String hostPart = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return scheme + "://" + hostPart + (omitPort ? "" : ":" + port);
    }

    public String hostOf(String rawUrl) {
        URI uri = parseStrictUri(rawUrl.trim());
        String host = lower(uri.getHost());
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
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

    private static URI parseStrictUri(String raw) {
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

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equals(lower(uri.getScheme())) ? 443 : 80;
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
