package io.github.jaeseongs95.opermand.client.watch;

import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.client.autostart.CommandRunner;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;

/**
 * Resolves optional Cloudflare Access request headers ({@code cf-access-token} via a pinned {@code cloudflared}
 * executable's existing user login cache, or Service Token {@code CF-Access-Client-Id}/{@code CF-Access-Client-Secret})
 * without ever logging, persisting, or passing token values on process command lines.
 */
public final class CloudflareAccessHeaderProvider implements Function<URI, Map<String, String>> {

    private static final Logger LOG = LoggerFactory.getLogger(CloudflareAccessHeaderProvider.class);
    public static final int MAX_TOKEN_BYTES = 16_386;
    public static final Duration CACHE_TTL = Duration.ofMinutes(5);

    private final Path cloudflaredPath;
    private final String serviceTokenId;
    private final String serviceTokenSecret;
    private final CommandRunner commandRunner;
    private final Clock clock;
    private final ConcurrentHashMap<String, CachedToken> cache = new ConcurrentHashMap<>();

    public CloudflareAccessHeaderProvider(
        Path cloudflaredPath,
        String serviceTokenId,
        String serviceTokenSecret,
        CommandRunner commandRunner,
        Clock clock
    ) {
        this.cloudflaredPath = cloudflaredPath == null ? null : validateCloudflaredBinary(cloudflaredPath);
        this.serviceTokenId = sanitizeHeaderValue(serviceTokenId);
        this.serviceTokenSecret = sanitizeHeaderValue(serviceTokenSecret);
        this.commandRunner = Objects.requireNonNull(commandRunner, "commandRunner");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public boolean isConfigured() {
        return cloudflaredPath != null || (serviceTokenId != null && serviceTokenSecret != null);
    }

    public Path cloudflaredPath() {
        return cloudflaredPath;
    }

    public void invalidate(URI origin) {
        if (origin != null) {
            cache.remove(normalizeOriginKey(origin));
        }
    }

    @Override
    public Map<String, String> apply(URI origin) {
        if (origin == null || !isConfigured()) {
            return Map.of();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (serviceTokenId != null && serviceTokenSecret != null) {
            headers.put("CF-Access-Client-Id", serviceTokenId);
            headers.put("CF-Access-Client-Secret", serviceTokenSecret);
        }
        if (cloudflaredPath != null) {
            String jwt = resolveCloudflaredToken(origin);
            if (jwt != null) {
                headers.put("cf-access-token", jwt);
            }
        }
        return headers.isEmpty() ? Map.of() : Map.copyOf(headers);
    }

    private String resolveCloudflaredToken(URI origin) {
        String key = normalizeOriginKey(origin);
        Instant now = Instant.now(clock);
        CachedToken cached = cache.get(key);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.token();
        }
        CommandRunner.CommandResult result;
        try {
            result = commandRunner.run(List.of(
                cloudflaredPath.toString(),
                "access",
                "token",
                "-app",
                key
            ));
        } catch (UncheckedIOException | IllegalStateException ex) {
            LOG.debug("Failed acquiring Cloudflare Access token for origin '{}': {}", key, ex.getClass().getSimpleName());
            return null;
        }
        if (result.exitCode() != 0) {
            LOG.debug("cloudflared access token exited with status {} for origin '{}'", result.exitCode(), key);
            return null;
        }
        String raw = result.stdout();
        if (raw == null) {
            LOG.debug("cloudflared access token returned null output for origin '{}'", key);
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.getBytes(StandardCharsets.UTF_8).length > MAX_TOKEN_BYTES) {
            LOG.debug("cloudflared access token output was empty or exceeded size limit for origin '{}'", key);
            return null;
        }
        String safe = sanitizeHeaderValue(trimmed);
        if (safe == null) {
            LOG.debug("cloudflared access token output contained disallowed header characters for origin '{}'", key);
            return null;
        }
        cache.put(key, new CachedToken(safe, now.plus(CACHE_TTL)));
        return safe;
    }

    private static final SafeFilesystem SAFE_FS = new SafeFilesystem();

    public static Path validateCloudflaredBinary(Path path) {
        return SAFE_FS.validateExecutableFile(Objects.requireNonNull(path, "cloudflaredPath"));
    }

    private static String normalizeOriginKey(URI origin) {
        String scheme = origin.getScheme();
        String host = origin.getHost();
        int port = origin.getPort();
        if (scheme == null || host == null) {
            return origin.toString();
        }
        return port > 0 ? scheme + "://" + host + ":" + port : scheme + "://" + host;
    }

    private static String sanitizeHeaderValue(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return null;
            }
        }
        return trimmed;
    }

    private record CachedToken(String token, Instant expiresAt) {
    }
}
