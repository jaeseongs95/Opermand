package io.github.jaeseongs95.opermand.web.security;

import java.io.Serial;
import java.util.Collection;
import java.util.Objects;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;

/**
 * Authentication token for admin-port Bearer credentials (fixed admin token or {@code pdt1.*} device token).
 */
public final class BearerTokenAuthenticationToken extends AbstractAuthenticationToken {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient AdminPrincipal principal;
    private transient String credentials;
    private final transient SourceAddressKey sourceAddress;

    private BearerTokenAuthenticationToken(String rawToken, SourceAddressKey sourceAddress) {
        super(java.util.List.of());
        this.principal = null;
        this.credentials = Objects.requireNonNull(rawToken, "rawToken");
        this.sourceAddress = Objects.requireNonNull(sourceAddress, "sourceAddress");
        setAuthenticated(false);
    }

    private BearerTokenAuthenticationToken(AdminPrincipal principal, SourceAddressKey sourceAddress, Collection<? extends GrantedAuthority> authorities) {
        super(authorities);
        this.principal = Objects.requireNonNull(principal, "principal");
        this.credentials = null;
        this.sourceAddress = Objects.requireNonNull(sourceAddress, "sourceAddress");
        setAuthenticated(true);
    }

    public static BearerTokenAuthenticationToken unauthenticated(String rawToken, SourceAddressKey sourceAddress) {
        return new BearerTokenAuthenticationToken(rawToken, sourceAddress);
    }

    public static BearerTokenAuthenticationToken authenticated(
        AdminPrincipal principal,
        SourceAddressKey sourceAddress,
        Collection<? extends GrantedAuthority> authorities
    ) {
        return new BearerTokenAuthenticationToken(principal, sourceAddress, authorities);
    }

    @Override
    public Object getCredentials() {
        return credentials;
    }

    @Override
    public Object getPrincipal() {
        return principal;
    }

    public SourceAddressKey sourceAddress() {
        return sourceAddress;
    }

    @Override
    public void eraseCredentials() {
        super.eraseCredentials();
        this.credentials = null;
    }
}
