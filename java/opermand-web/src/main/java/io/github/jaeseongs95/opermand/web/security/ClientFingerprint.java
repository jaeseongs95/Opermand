package io.github.jaeseongs95.opermand.web.security;

import java.util.Locale;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;

/**
 * Coarse client-family classifier ({@code <Browser> / <OS>}) built from {@code User-Agent} without regular expressions
 * so session binding catches cross-device/cross-tool replay while surviving benign browser minor-version upgrades.
 */
public record ClientFingerprint(String family) {

    private static final int MAX_UA_CHARS = 512;

    public static ClientFingerprint fromRequest(HttpServletRequest request) {
        return new ClientFingerprint(classify(request));
    }

    public static String classify(HttpServletRequest request) {
        if (request == null) {
            return "Other / Other";
        }
        return switch (AdminRequestPolicy.readHeaderValue(request, HttpHeaders.USER_AGENT)) {
            case AdminRequestPolicy.HeaderValue.Single(String raw) -> classifyUserAgent(raw);
            case AdminRequestPolicy.HeaderValue.Absent ignored -> "Other / Other";
            case AdminRequestPolicy.HeaderValue.Duplicate ignored -> "Other / Other";
        };
    }

    public static String classifyUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "Other / Other";
        }
        String trimmed = userAgent.length() > MAX_UA_CHARS ? userAgent.substring(0, MAX_UA_CHARS) : userAgent;
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String browser = classifyBrowser(lower);
        String os = classifyOs(lower);
        return browser + " / " + os;
    }

    private static String classifyBrowser(String lower) {
        if (lower.contains("edg/") || lower.contains("edga/") || lower.contains("edgios/")) {
            return "Edge";
        }
        if (lower.contains("opr/") || lower.contains("opera")) {
            return "Opera";
        }
        if (lower.contains("chrome/") || lower.contains("crios/") || lower.contains("chromium/")) {
            return "Chrome";
        }
        if (lower.contains("firefox/") || lower.contains("fxios/")) {
            return "Firefox";
        }
        if (lower.contains("safari/") && !lower.contains("chrome/")) {
            return "Safari";
        }
        if ((lower.contains("iphone") || lower.contains("ipad") || lower.contains("ipod"))
            && lower.contains("applewebkit/")) {
            return "Safari";
        }
        if (lower.contains("java-http-client")) {
            return "Java-HttpClient";
        }
        if (lower.contains("curl/")) {
            return "Curl";
        }
        return "Other";
    }

    private static String classifyOs(String lower) {
        if (lower.contains("iphone") || lower.contains("ipad") || lower.contains("ipod")) {
            return "iOS";
        }
        if (lower.contains("android")) {
            return "Android";
        }
        if (lower.contains("windows")) {
            return "Windows";
        }
        if (lower.contains("macintosh") || lower.contains("mac os x")) {
            return "macOS";
        }
        if (lower.contains("linux") || lower.contains("x11")) {
            return "Linux";
        }
        return "Other";
    }
}
