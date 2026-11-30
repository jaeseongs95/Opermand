package io.github.jaeseongs95.opermand.web.security;

import java.io.Serial;

import org.springframework.security.core.AuthenticationException;

/**
 * Raised during OIDC login when the authenticated user's {@code iss} or {@code sub} does not match the single configured
 * owner account ({@code BRIDGE_OIDC_ISSUER} + {@code BRIDGE_OIDC_OWNER_SUBJECT}, stage 4 design A.3, S4-SE-05, S4-SE-06).
 */
public final class OwnerSubjectRejectedException extends AuthenticationException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String issuer;
    private final String subject;

    public OwnerSubjectRejectedException(String issuer, String subject) {
        super("OIDC account is not the configured owner");
        this.issuer = issuer == null ? "" : issuer;
        this.subject = subject == null ? "" : subject;
    }

    public String issuer() {
        return issuer;
    }

    public String subject() {
        return subject;
    }
}
