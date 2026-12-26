package io.github.jaeseongs95.opermand.app.oauth;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable snapshot of admin-configurable OAuth 2.1 runtime policies (token TTLs, DCR limits, prune retention).
 * Held in a parent-context {@code AtomicReference<OAuthRuntimePolicy>} so updates from the admin page take effect
 * immediately for newly issued tokens, authorization codes, browser handoffs, and DCR checks without restarting.
 *
 * <p>{@code dcrRedirectHosts} is the exact-host allowlist for {@code https://} redirect URIs of dynamically registered
 * clients ({@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}). An empty list allows only loopback redirects for DCR clients, so an
 * unauthenticated registration cannot point the owner's consent screen at an arbitrary site.</p>
 */
public record OAuthRuntimePolicy(
    Duration accessTokenTtl,
    Duration refreshTokenTtl,
    Duration authCodeTtl,
    Duration handoffTtl,
    boolean dcrEnabled,
    int dcrMaxClients,
    Duration pruneRetention,
    List<String> dcrRedirectHosts
) {

    public static final long MIN_ACCESS_TOKEN_TTL_SECONDS = 60L;
    public static final long MAX_ACCESS_TOKEN_TTL_SECONDS = 86_400L;
    public static final long DEFAULT_ACCESS_TOKEN_TTL_SECONDS = 900L;

    public static final long MIN_REFRESH_TOKEN_TTL_SECONDS = 300L;
    public static final long MAX_REFRESH_TOKEN_TTL_SECONDS = 31_536_000L;
    public static final long DEFAULT_REFRESH_TOKEN_TTL_SECONDS = 2_592_000L;

    public static final long MIN_AUTH_CODE_TTL_SECONDS = 30L;
    public static final long MAX_AUTH_CODE_TTL_SECONDS = 600L;
    public static final long DEFAULT_AUTH_CODE_TTL_SECONDS = 120L;

    public static final long MIN_HANDOFF_TTL_SECONDS = 60L;
    public static final long MAX_HANDOFF_TTL_SECONDS = 900L;
    public static final long DEFAULT_HANDOFF_TTL_SECONDS = 300L;

    public static final int MIN_DCR_MAX_CLIENTS = 1;
    public static final int MAX_DCR_MAX_CLIENTS = 10_000;
    public static final int DEFAULT_DCR_MAX_CLIENTS = 100;

    public static final long MIN_PRUNE_RETENTION_SECONDS = 3_600L;
    public static final long MAX_PRUNE_RETENTION_SECONDS = 7_776_000L;
    public static final long DEFAULT_PRUNE_RETENTION_SECONDS = 604_800L;

    public static final int MAX_DCR_REDIRECT_HOSTS = 32;
    public static final int MAX_DCR_REDIRECT_HOST_LENGTH = 253;
    private static final int MAX_DNS_LABEL_LENGTH = 63;
    private static final Pattern HOST_LIST_DELIMITER = Pattern.compile("[,\\s]+");
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9-]+");
    private static final String INVALID_HOST_MESSAGE =
        "BRIDGE_OAUTH_DCR_REDIRECT_HOSTS entry must be an exact host name without scheme, port, path or wildcard: ";

    /** Compatibility constructor for callers that do not set the DCR redirect host allowlist (empty: loopback only). */
    public OAuthRuntimePolicy(
        Duration accessTokenTtl,
        Duration refreshTokenTtl,
        Duration authCodeTtl,
        Duration handoffTtl,
        boolean dcrEnabled,
        int dcrMaxClients,
        Duration pruneRetention
    ) {
        this(accessTokenTtl, refreshTokenTtl, authCodeTtl, handoffTtl, dcrEnabled, dcrMaxClients, pruneRetention, List.of());
    }

    public OAuthRuntimePolicy {
        Objects.requireNonNull(accessTokenTtl, "accessTokenTtl");
        Objects.requireNonNull(refreshTokenTtl, "refreshTokenTtl");
        Objects.requireNonNull(authCodeTtl, "authCodeTtl");
        Objects.requireNonNull(handoffTtl, "handoffTtl");
        Objects.requireNonNull(pruneRetention, "pruneRetention");
        validateBounds("accessTokenTtl", accessTokenTtl, MIN_ACCESS_TOKEN_TTL_SECONDS, MAX_ACCESS_TOKEN_TTL_SECONDS);
        validateBounds("refreshTokenTtl", refreshTokenTtl, MIN_REFRESH_TOKEN_TTL_SECONDS, MAX_REFRESH_TOKEN_TTL_SECONDS);
        if (accessTokenTtl.compareTo(refreshTokenTtl) > 0) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_ACCESS_TOKEN_TTL_SECONDS must not exceed BRIDGE_OAUTH_REFRESH_TOKEN_TTL_SECONDS");
        }
        validateBounds("authCodeTtl", authCodeTtl, MIN_AUTH_CODE_TTL_SECONDS, MAX_AUTH_CODE_TTL_SECONDS);
        validateBounds("handoffTtl", handoffTtl, MIN_HANDOFF_TTL_SECONDS, MAX_HANDOFF_TTL_SECONDS);
        if (dcrMaxClients < MIN_DCR_MAX_CLIENTS || dcrMaxClients > MAX_DCR_MAX_CLIENTS) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_MAX_CLIENTS must be between " + MIN_DCR_MAX_CLIENTS + " and " + MAX_DCR_MAX_CLIENTS);
        }
        validateBounds("pruneRetention", pruneRetention, MIN_PRUNE_RETENTION_SECONDS, MAX_PRUNE_RETENTION_SECONDS);
        dcrRedirectHosts = normalizeHosts(dcrRedirectHosts);
    }

    /** Returns a copy of this policy with a different DCR redirect host allowlist. */
    public OAuthRuntimePolicy withDcrRedirectHosts(List<String> hosts) {
        return new OAuthRuntimePolicy(accessTokenTtl, refreshTokenTtl, authCodeTtl, handoffTtl, dcrEnabled, dcrMaxClients, pruneRetention, hosts);
    }

    /** True when {@code host} (already lower-cased, brackets removed for IPv6) is on the DCR redirect allowlist. */
    public boolean allowsDcrRedirectHost(String host) {
        if (host == null || OAuthTokenService.containsControlOrFormatChar(host) || host.isBlank()) {
            return false;
        }
        String normalized = stripBrackets(host.trim().toLowerCase(Locale.ROOT));
        return dcrRedirectHosts.contains(normalized);
    }

    /** Wire form of the allowlist ({@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}): comma-separated, no spaces. */
    public String dcrRedirectHostsCsv() {
        return String.join(",", dcrRedirectHosts);
    }

    /**
     * Parses {@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}: a comma- or whitespace-separated list of exact host names or IP
     * literals. Blank input yields an empty list. Invalid entries throw {@link IllegalArgumentException}.
     */
    public static List<String> parseHostList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : HOST_LIST_DELIMITER.split(raw)) {
            if (!part.isBlank()) {
                out.add(part);
            }
        }
        return normalizeHosts(out);
    }

    private static List<String> normalizeHosts(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String raw : hosts) {
            if (raw == null) {
                throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS must not contain empty entries");
            }
            if (OAuthTokenService.containsControlOrFormatChar(raw)) {
                throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS entries must not contain control or format characters");
            }
            String host = stripBrackets(raw.trim().toLowerCase(Locale.ROOT));
            validateHost(host);
            unique.add(host);
        }
        if (unique.size() > MAX_DCR_REDIRECT_HOSTS) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS must list at most " + MAX_DCR_REDIRECT_HOSTS + " hosts");
        }
        return List.copyOf(unique);
    }

    private static void validateHost(String host) {
        if (host.isEmpty() || host.length() > MAX_DCR_REDIRECT_HOST_LENGTH) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS entries must be 1.." + MAX_DCR_REDIRECT_HOST_LENGTH + " characters");
        }
        if (host.contains(":")) {
            validateIpv6Literal(host);
            return;
        }
        validateDnsHost(host);
    }

    private static void validateIpv6Literal(String host) {
        InetAddress parsed;
        try {
            parsed = InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS entry is not a valid IPv6 literal: " + host, e);
        }
        if (!(parsed instanceof Inet6Address)) {
            throw new IllegalArgumentException("BRIDGE_OAUTH_DCR_REDIRECT_HOSTS entry is not a valid IPv6 literal: " + host);
        }
    }

    private static void validateDnsHost(String host) {
        if (host.startsWith(".") || host.endsWith(".")) {
            throw new IllegalArgumentException(INVALID_HOST_MESSAGE + host);
        }
        for (String label : host.split("\\.", -1)) {
            if (!isValidDnsLabel(label)) {
                throw new IllegalArgumentException(INVALID_HOST_MESSAGE + host);
            }
        }
    }

    private static boolean isValidDnsLabel(String label) {
        return !label.isEmpty()
            && label.length() <= MAX_DNS_LABEL_LENGTH
            && !label.startsWith("-")
            && !label.endsWith("-")
            && DNS_LABEL.matcher(label).matches();
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2 && host.contains(":")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    public static OAuthRuntimePolicy defaults() {
        return new OAuthRuntimePolicy(
            Duration.ofSeconds(DEFAULT_ACCESS_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(DEFAULT_REFRESH_TOKEN_TTL_SECONDS),
            Duration.ofSeconds(DEFAULT_AUTH_CODE_TTL_SECONDS),
            Duration.ofSeconds(DEFAULT_HANDOFF_TTL_SECONDS),
            false,
            DEFAULT_DCR_MAX_CLIENTS,
            Duration.ofSeconds(DEFAULT_PRUNE_RETENTION_SECONDS)
        );
    }

    private static void validateBounds(String name, Duration value, long min, long max) {
        if (value.compareTo(Duration.ofSeconds(min)) < 0 || value.compareTo(Duration.ofSeconds(max)) > 0) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max + " seconds");
        }
    }
}
