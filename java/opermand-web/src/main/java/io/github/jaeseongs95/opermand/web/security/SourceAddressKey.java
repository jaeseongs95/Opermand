package io.github.jaeseongs95.opermand.web.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

/**
 * Normalized client source key derived from {@code ServletRequest.getRemoteAddr()} for {@link LoginThrottle} and {@code audit_refusal_streak}
 * (stage 4 design B-4a). IPv6 addresses are masked to their leading 64-bit prefix so rotating interface identifiers cannot bypass throttling.
 */
public record SourceAddressKey(String value) {

    public static final int MAX_LENGTH = 64;

    public SourceAddressKey {
        Objects.requireNonNull(value, "value");
        if (value.isBlank() || value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("SourceAddressKey must be 1.." + MAX_LENGTH + " characters");
        }
    }

    /** Normalizes a servlet remote address into a bounded source key (IPv6 -> /64 prefix). */
    public static SourceAddressKey fromRemoteAddr(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return new SourceAddressKey("unknown");
        }
        String trimmed = remoteAddr.trim();
        int zoneIndex = trimmed.indexOf('%');
        String host = zoneIndex >= 0 ? trimmed.substring(0, zoneIndex) : trimmed;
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
            } catch (UnknownHostException ignored) {
                // Fall back to truncated raw string when address is non-numeric.
            }
        }
        return new SourceAddressKey(truncate(host));
    }

    private static String truncate(String raw) {
        return raw.length() <= MAX_LENGTH ? raw : raw.substring(0, MAX_LENGTH);
    }
}
