package io.github.jaeseongs95.opermand.web.security;

import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

import java.util.Objects;

import org.springframework.stereotype.Component;

/**
 * Single-owner OIDC account policy.
 * Grants {@code OWNER} authority if and only if the ID token's {@code iss} matches {@code BRIDGE_OIDC_ISSUER}
 * and {@code sub} matches {@code BRIDGE_OIDC_OWNER_SUBJECT} exactly.
 */
@Component
public class OwnerSubjectPolicy {

    private final String expectedIssuer;
    private final String expectedSubject;

    public OwnerSubjectPolicy(WebSecuritySettings settings) {
        Objects.requireNonNull(settings, "settings");
        this.expectedIssuer = normalizeIssuer(settings.oidcIssuer());
        this.expectedSubject = settings.oidcOwnerSubject();
        if (settings.authMode() == AdminAuthMode.OIDC) {
            if (this.expectedIssuer.isEmpty()) {
                throw new IllegalStateException("BRIDGE_OIDC_ISSUER must be configured when BRIDGE_ADMIN_AUTH_MODE=oidc");
            }
            if (this.expectedSubject.isEmpty()) {
                throw new IllegalStateException("BRIDGE_OIDC_OWNER_SUBJECT must be configured when BRIDGE_ADMIN_AUTH_MODE=oidc");
            }
            for (int i = 0; i < this.expectedSubject.length(); i++) {
                char c = this.expectedSubject.charAt(i);
                if (c == ',' || Character.isWhitespace(c)) {
                    throw new IllegalStateException("BRIDGE_OIDC_OWNER_SUBJECT must identify a single account");
                }
            }
        }
    }

    /** Returns {@code true} only when both {@code issuer} and {@code subject} match the single configured owner account. */
    public boolean isAllowedOwner(String issuer, String subject) {
        if (expectedIssuer.isEmpty() || expectedSubject.isEmpty()) {
            return false;
        }
        if (issuer == null || subject == null) {
            return false;
        }
        return expectedIssuer.equals(normalizeIssuer(issuer)) && expectedSubject.equals(subject);
    }

    private static String normalizeIssuer(String issuer) {
        if (issuer == null) {
            return "";
        }
        String trimmed = issuer.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
