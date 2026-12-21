package io.github.jaeseongs95.opermand.web.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Objects;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Normalized client source key derived from {@code ServletRequest.getRemoteAddr()} (with trusted-loopback
 * reverse-proxy extraction from {@code X-Forwarded-For} / {@code Forwarded} when behind {@code 127.0.0.1} / {@code ::1})
 * for {@link LoginThrottle} and {@code audit_refusal_streak} (stage 4 design B-4a).
 */
public record SourceAddressKey(String value) {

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

    /** Normalizes a servlet remote address into a bounded source key (IPv4 dotted-quad, IPv6 -> /64 prefix). */
    public static SourceAddressKey fromRemoteAddr(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return new SourceAddressKey("unknown");
        }
        String trimmed = remoteAddr.trim();
        InetAddress addr = parseIpLiteral(trimmed).orElse(null);
        if (addr instanceof Inet6Address) {
            return new SourceAddressKey(truncate(formatIpv6Prefix64(addr.getAddress())));
        }
        if (addr != null) {
            return new SourceAddressKey(truncate(addr.getHostAddress()));
        }
        return new SourceAddressKey(truncate(stripZone(trimmed)));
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
        return parseIpLiteral(remoteAddr).map(InetAddress::isLoopbackAddress).orElse(false);
    }

    private static boolean isValidIpLiteral(String candidate) {
        return parseIpLiteral(candidate).isPresent();
    }

    private static Optional<InetAddress> parseIpLiteral(String candidate) {
        if (candidate == null || candidate.isBlank() || candidate.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        String clean = stripZone(candidate.trim());
        if (clean.isEmpty() || clean.indexOf('[') >= 0 || clean.indexOf(']') >= 0) {
            return Optional.empty();
        }
        int lastColon = clean.lastIndexOf(':');
        if (lastColon < 0) {
            if (!isStrictDottedQuadIpv4(clean)) {
                return Optional.empty();
            }
        } else {
            String suffix = clean.substring(lastColon + 1);
            if (suffix.indexOf('.') >= 0 && !isStrictDottedQuadIpv4(suffix)) {
                return Optional.empty();
            }
        }
        try {
            return Optional.of(InetAddress.ofLiteral(clean));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static boolean isStrictDottedQuadIpv4(String text) {
        int len = text.length();
        if (len < 7 || len > 15) {
            return false;
        }
        int octets = 0;
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || text.charAt(i) == '.') {
                int partLen = i - start;
                if (partLen < 1 || partLen > 3) {
                    return false;
                }
                if (partLen > 1 && text.charAt(start) == '0') {
                    return false;
                }
                octets++;
                start = i + 1;
            } else {
                char c = text.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
            }
        }
        return octets == 4;
    }

    private static String formatIpv6Prefix64(byte[] raw) {
        int g0 = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
        int g1 = ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
        int g2 = ((raw[4] & 0xFF) << 8) | (raw[5] & 0xFF);
        int g3 = ((raw[6] & 0xFF) << 8) | (raw[7] & 0xFF);
        return Integer.toHexString(g0) + ":" + Integer.toHexString(g1) + ":"
            + Integer.toHexString(g2) + ":" + Integer.toHexString(g3) + ":0:0:0:0/64";
    }

    private static String stripZone(String host) {
        int zoneIndex = host.indexOf('%');
        return (zoneIndex >= 0 && host.indexOf(':') >= 0) ? host.substring(0, zoneIndex) : host;
    }

    private static String truncate(String raw) {
        return raw.length() <= MAX_LENGTH ? raw : raw.substring(0, MAX_LENGTH);
    }
}
