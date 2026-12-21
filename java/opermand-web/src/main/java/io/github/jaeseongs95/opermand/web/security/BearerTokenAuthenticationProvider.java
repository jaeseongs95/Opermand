package io.github.jaeseongs95.opermand.web.security;

import java.util.List;
import java.util.Objects;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import io.github.jaeseongs95.opermand.app.device.DeviceTokenService;
import io.github.jaeseongs95.opermand.app.device.DeviceTokenVerification;

/**
 * Authenticates admin-port Bearer tokens without {@code oauth2-resource-server} (stage 4 design A.3, B-2, D.2).
 * Grants {@code ROLE_OWNER} + {@code ROLE_OWNER_TOKEN} for {@code BRIDGE_ADMIN_TOKEN}, or {@code ROLE_DEVICE}
 * for an active {@code pdt1.<id>.<secret>} device token. Revoked device tokens fold into {@code DEVICE_TOKEN_REFUSED};
 * malformed or unknown tokens return 401 with no audit write.
 */
public class BearerTokenAuthenticationProvider implements AuthenticationProvider {

    public static final String ROLE_OWNER = "ROLE_OWNER";
    public static final String ROLE_OWNER_TOKEN = "ROLE_OWNER_TOKEN";
    public static final String ROLE_OPERATOR = "ROLE_OPERATOR";
    public static final String ROLE_VIEWER = "ROLE_VIEWER";
    public static final String ROLE_DEVICE = "ROLE_DEVICE";

    private static final List<SimpleGrantedAuthority> OWNER_TOKEN_AUTHORITIES = List.of(
        new SimpleGrantedAuthority(ROLE_OWNER),
        new SimpleGrantedAuthority(ROLE_OWNER_TOKEN)
    );
    private static final List<SimpleGrantedAuthority> OPERATOR_AUTHORITIES = List.of(
        new SimpleGrantedAuthority(ROLE_OPERATOR)
    );
    private static final List<SimpleGrantedAuthority> VIEWER_AUTHORITIES = List.of(
        new SimpleGrantedAuthority(ROLE_VIEWER)
    );
    private static final List<SimpleGrantedAuthority> DEVICE_AUTHORITIES = List.of(
        new SimpleGrantedAuthority(ROLE_DEVICE)
    );

    private final WebSecuritySettings settings;
    private final DeviceTokenService deviceTokenService;
    private final LoginRefusalRecorder refusalRecorder;

    public BearerTokenAuthenticationProvider(
        WebSecuritySettings settings,
        DeviceTokenService deviceTokenService,
        LoginRefusalRecorder refusalRecorder
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.deviceTokenService = Objects.requireNonNull(deviceTokenService, "deviceTokenService");
        this.refusalRecorder = Objects.requireNonNull(refusalRecorder, "refusalRecorder");
    }

    @Override
    public @Nullable Authentication authenticate(@NonNull Authentication authentication) throws AuthenticationException {
        if (!(authentication instanceof BearerTokenAuthenticationToken token)) {
            return null;
        }
        String raw = token.getCredentials() instanceof String s ? s : "";
        if (settings.matchesAdminToken(raw)) {
            return BearerTokenAuthenticationToken.authenticated(new AdminPrincipal.OwnerToken(), token.sourceAddress(), OWNER_TOKEN_AUTHORITIES);
        }
        if (settings.matchesOperatorToken(raw)) {
            return BearerTokenAuthenticationToken.authenticated(new AdminPrincipal.OperatorToken(), token.sourceAddress(), OPERATOR_AUTHORITIES);
        }
        if (settings.matchesViewerToken(raw)) {
            return BearerTokenAuthenticationToken.authenticated(new AdminPrincipal.ViewerToken(), token.sourceAddress(), VIEWER_AUTHORITIES);
        }
        if (deviceTokenService.looksLikeDeviceToken(raw)) {
            return switch (deviceTokenService.verify(raw)) {
                case DeviceTokenVerification.Valid valid -> BearerTokenAuthenticationToken.authenticated(
                    new AdminPrincipal.Device(valid.id(), valid.name()),
                    token.sourceAddress(),
                    DEVICE_AUTHORITIES
                );
                case DeviceTokenVerification.Revoked revoked -> {
                    refusalRecorder.recordDeviceTokenRevoked(token.sourceAddress(), revoked.id());
                    throw new BadCredentialsException("Device token revoked");
                }
                case DeviceTokenVerification.InvalidFormat ignored -> throw new BadCredentialsException("Invalid device token format");
                case DeviceTokenVerification.NotFound ignored -> throw new BadCredentialsException("Unknown device token");
                case DeviceTokenVerification.SecretMismatch ignored -> throw new BadCredentialsException("Invalid device token secret");
            };
        }
        throw new BadCredentialsException("Invalid bearer token");
    }

    @Override
    public boolean supports(@NonNull Class<?> authentication) {
        return BearerTokenAuthenticationToken.class.isAssignableFrom(authentication);
    }
}
