package io.github.jaeseongs95.opermand.web.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Objects;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Normalized client source key derived from {@code ServletRequest.getRemoteAddr()} (with trusted-loopback
 * reverse-proxy extraction from {@code X-Forwarded-For} / {@code Forwarded} when behind {@code 127.0.0.1} / {@code ::1})
 * for {@link LoginThrottle} and {@code audit_refusal_streak} (stage 4 design B-4a).
 */
public record SourceAddressKey(String value) {

    private static final Logger LOG = LoggerFactory.getLogger(SourceAddressKey.class);
    public static final int MAX_LENGTH = 64;

    public SourceAddressKey {
        Objects.requireNonNull(value, "value");
        if (value.isBlank() || value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("SourceAddressKey must be 1.." + MAX_LENGTH + " characters");
        }
    }

    /**
     * Resolves the client source key from {@code request} ignoring forwarding headers unless explicitly opted in.
     */
    public static SourceAddressKey fromRequest(HttpServletRequest request) {
        return fromRequest(request, false);
    }

    /**
     * Resolves the client source key from {@code request}, trusting the rightmost valid IP literal in
     * {@code X-Forwarded-For} or {@code Forwarded} only when {@code trustProxyHeaders} is true and the direct peer {@code remoteAddr} is loopback.
     */
    public static SourceAddressKey fromRequest(HttpServletRequest request, boolean trustProxyHeaders) {
        if (request == null) {
            return fromRemoteAddr(null);
        }
        String remoteAddr = request.getRemoteAddr();
        if (trustProxyHeaders && isLoopbackLiteral(remoteAddr)) {
            String forwarded = extractRightmostForwardedIp(request);
            if (forwarded != null) {
                return fromRemoteAddr(forwarded);
            }
        }
        return fromRemoteAddr(remoteAddr);
    }

    /** Scopes this source key to an independent throttling bucket (e.g. {@code login}, {@code bearer}, {@code mcp}). */
    public SourceAddressKey scoped(String scopePrefix) {
        Objects.requireNonNull(scopePrefix, "scopePrefix");
        return new SourceAddressKey(truncate(scopePrefix + ":" + value));
    }

    /** Normalizes a servlet remote address into a bounded source key (IPv6 -> /64 prefix). */
    public static SourceAddressKey fromRemoteAddr(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return new SourceAddressKey("unknown");
        }
        String host = stripZone(remoteAddr.trim());
        if (host.indexOf(':') >= 0) {
            try {
                InetAddress addr = InetAddress.getByName(host);
                if (addr instanceof Inet6Address) {
                    byte[] raw = addr.getAddress();
                    for (int i = 8; i < raw.length; i++) {
                        raw[i] = 0;
                    }
                    String prefix = InetAddress.getByAddress(raw).getHostAddress() + "/64";
                    return new SourceAddressKey(truncate(prefix));
                }
            } catch (UnknownHostException ex) {
                LOG.debug("Non-numeric remote address kept as raw truncated key", ex);
            }
        }
        return new SourceAddressKey(truncate(host));
    }

    private static String extractRightmostForwardedIp(HttpServletRequest request) {
        String xff = lastHeaderValue(request, "X-Forwarded-For");
        if (xff != null) {
            String candidate = rightmostValidIpFromCsv(xff, false);
            if (candidate != null) {
                return candidate;
            }
        }
        String forwarded = lastHeaderValue(request, "Forwarded");
        if (forwarded != null) {
            return rightmostValidIpFromCsv(forwarded, true);
        }
        return null;
    }

    private static String lastHeaderValue(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        String last = null;
        while (values != null && values.hasMoreElements()) {
            String v = values.nextElement();
            if (v != null && !v.isBlank()) {
                last = v;
            }
        }
        return last;
    }

    private static String rightmostValidIpFromCsv(String header, boolean rfcForwarded) {
        String[] parts = header.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = rfcForwarded ? extractForwardedForParam(parts[i]) : parts[i].trim();
            if (isValidIpLiteral(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String extractForwardedForParam(String element) {
        for (String param : element.split(";")) {
            String trimmed = param.trim();
            if (trimmed.regionMatches(true, 0, "for=", 0, 4)) {
                String val = trimmed.substring(4).trim();
                if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                    val = val.substring(1, val.length() - 1);
                }
                return stripBracketsAndPort(val);
            }
        }
        return "";
    }

    private static String stripBracketsAndPort(String val) {
        if (val.startsWith("[")) {
            int close = val.indexOf(']');
            return close > 1 ? val.substring(1, close) : "";
        }
        int colon = val.indexOf(':');
        if (colon > 0 && val.indexOf(':', colon + 1) < 0) {
            return val.substring(0, colon);
        }
        return val;
    }

    private static boolean isLoopbackLiteral(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        String host = stripZone(remoteAddr.trim());
        if (!isValidIpLiteral(host)) {
            return false;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static boolean isValidIpLiteral(String candidate) {
        if (candidate == null || candidate.isBlank() || candidate.length() > MAX_LENGTH) {
            return false;
        }
        String clean = stripZone(candidate.trim()).toLowerCase(Locale.ROOT);
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            boolean hexOrSep = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == '.' || c == ':';
            if (!hexOrSep) {
                return false;
            }
        }
        try {
            InetAddress.getByName(clean);
            return clean.indexOf('.') >= 0 || clean.indexOf(':') >= 0;
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static String stripZone(String host) {
        int zoneIndex = host.indexOf('%');
        return zoneIndex >= 0 ? host.substring(0, zoneIndex) : host;
    }

    private static String truncate(String raw) {
        return raw.length() <= MAX_LENGTH ? raw : raw.substring(0, MAX_LENGTH);
    }
}
