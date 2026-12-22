package io.github.jaeseongs95.opermand.web.release;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

import io.github.jaeseongs95.opermand.web.admin.AdminApiConfiguration;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckPort;
import io.github.jaeseongs95.opermand.web.admin.ReleaseCheckStatus;

/**
 * {@link ReleaseCheckPort} querying the GitHub Releases API over Spring {@link RestClient} with TTL caching and
 * explicit {@code refresh=1} bypass.
 * Never throws or fabricates an {@code up_to_date} result when upstream cannot be reached.
 */
public class PortalReleaseChecker implements ReleaseCheckPort, DisposableBean, AutoCloseable {

    public static final String DEFAULT_RELEASE_API_URL = "https://api.github.com/repos/jaeseongs95/Opermand/releases/latest";
    public static final String ALLOWED_RELEASE_URL_PREFIX = DEFAULT_RELEASE_URL + "/";
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(15);

    private static final String ALLOWED_RELEASE_HOST = "github.com";
    private static final Pattern SAFE_RELEASE_PATH = Pattern.compile("^/jaeseongs95/Opermand/releases(?:/tag/[A-Za-z0-9][A-Za-z0-9._-]{0,127})?$");
    private static final Pattern SEMVER = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)$");
    private static final int MAX_RESPONSE_BYTES = 512 * 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(8);
    private static final Logger LOG = LoggerFactory.getLogger(PortalReleaseChecker.class);
    private static final JsonFactory JSON = JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build();

    private final RestClient restClient;
    private final HttpClient ownedHttpClient;
    private final Clock clock;
    private final String releaseApiUrl;
    private final String currentVersion;
    private final Duration cacheTtl;

    private volatile CachedCheck cached;
    final AtomicReference<CompletableFuture<ReleaseStatusView>> inFlight = new AtomicReference<>();

    public PortalReleaseChecker(RestClient.Builder restClientBuilder, Clock clock) {
        this(
            Objects.requireNonNull(restClientBuilder, "restClientBuilder"),
            newDefaultHttpClient(),
            clock
        );
    }

    private PortalReleaseChecker(RestClient.Builder restClientBuilder, HttpClient ownedHttpClient, Clock clock) {
        this(
            restClientBuilder.clone().requestFactory(requestFactoryFor(ownedHttpClient)).build(),
            ownedHttpClient,
            clock,
            DEFAULT_RELEASE_API_URL,
            AdminApiConfiguration.CURRENT_VERSION,
            DEFAULT_CACHE_TTL
        );
    }

    /** Creates an HTTP client request factory with bounded connect and read timeouts (&lt;= 10s). */
    public static JdkClientHttpRequestFactory defaultRequestFactory() {
        return requestFactoryFor(newDefaultHttpClient());
    }

    private static HttpClient newDefaultHttpClient() {
        return HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
    }

    private static JdkClientHttpRequestFactory requestFactoryFor(HttpClient httpClient) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(READ_TIMEOUT);
        return factory;
    }

    public PortalReleaseChecker(
        RestClient restClient,
        Clock clock,
        String releaseApiUrl,
        String currentVersion,
        Duration cacheTtl
    ) {
        this(restClient, null, clock, releaseApiUrl, currentVersion, cacheTtl);
    }

    private PortalReleaseChecker(
        RestClient restClient,
        HttpClient ownedHttpClient,
        Clock clock,
        String releaseApiUrl,
        String currentVersion,
        Duration cacheTtl
    ) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.ownedHttpClient = ownedHttpClient;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.releaseApiUrl = Objects.requireNonNull(releaseApiUrl, "releaseApiUrl");
        this.currentVersion = Objects.requireNonNull(currentVersion, "currentVersion");
        this.cacheTtl = Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must not be negative");
        }
    }

    @Override
    public void close() {
        if (ownedHttpClient != null) {
            ownedHttpClient.close();
        }
    }

    @Override
    public void destroy() {
        close();
    }

    @Override
    public ReleaseStatusView check(boolean refresh) {
        Instant now = clock.instant();
        CachedCheck existing = cached;
        if (!refresh && existing != null && now.isBefore(existing.expiresAt())) {
            return existing.view();
        }
        CompletableFuture<ReleaseStatusView> created = new CompletableFuture<>();
        if (inFlight.compareAndSet(null, created)) {
            try {
                ReleaseStatusView live = fetchLatest(now);
                if (live.status() != ReleaseCheckStatus.UNAVAILABLE) {
                    cached = new CachedCheck(live, now.plus(cacheTtl));
                }
                created.complete(live);
                return live;
            } catch (RuntimeException ex) {
                ReleaseStatusView fallback = unavailable(now);
                created.complete(fallback);
                throw ex;
            } finally {
                inFlight.compareAndSet(created, null);
            }
        }
        CompletableFuture<ReleaseStatusView> shared = inFlight.get();
        if (shared == null) {
            return refresh ? fetchLatest(clock.instant()) : check(false);
        }
        try {
            return shared.get(CONNECT_TIMEOUT.plus(READ_TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return unavailable(clock.instant());
        } catch (ExecutionException | TimeoutException ex) {
            LOG.warn("Waiting for in-flight release check against {} failed", releaseApiUrl, ex);
            return unavailable(clock.instant());
        }
    }

    private ReleaseStatusView fetchLatest(Instant now) {
        try {
            byte[] body = restClient.get()
                .uri(URI.create(releaseApiUrl))
                .header(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .header(HttpHeaders.USER_AGENT, "Opermand/" + currentVersion)
                .exchange((_, res) -> {
                    if (!res.getStatusCode().is2xxSuccessful()) {
                        return null;
                    }
                    return readBounded(res.getBody());
                });
            if (body == null || body.length == 0) {
                return unavailable(now);
            }
            ReleasePayload payload = parseReleasePayload(body);
            if (payload == null || payload.draft() || payload.prerelease()) {
                return unavailable(now);
            }
            String latest = normalizeTag(payload.tagName());
            if (latest == null) {
                return unavailable(now);
            }
            boolean updateAvailable = compareSemver(latest, currentVersion) > 0;
            ReleaseCheckStatus status = updateAvailable
                ? ReleaseCheckStatus.UPDATE_AVAILABLE
                : ReleaseCheckStatus.UP_TO_DATE;
            String releaseUrl = sanitizeReleaseUrl(payload.htmlUrl());
            return new ReleaseStatusView(
                currentVersion,
                latest,
                updateAvailable,
                status,
                releaseUrl,
                payload.publishedAt(),
                now.toEpochMilli()
            );
        } catch (RestClientException | JacksonException | IllegalArgumentException ex) {
            LOG.warn("Release check against {} failed", releaseApiUrl, ex);
            return unavailable(now);
        }
    }

    static String sanitizeReleaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return DEFAULT_RELEASE_URL;
        }
        String trimmed = rawUrl.trim();
        if (!trimmed.equals(DEFAULT_RELEASE_URL) && !trimmed.startsWith(ALLOWED_RELEASE_URL_PREFIX)) {
            return DEFAULT_RELEASE_URL;
        }
        try {
            URI parsed = URI.create(trimmed);
            if (!"https".equalsIgnoreCase(parsed.getScheme())
                || !ALLOWED_RELEASE_HOST.equalsIgnoreCase(parsed.getHost())
                || parsed.getUserInfo() != null
                || parsed.getPort() != -1
                || parsed.getRawQuery() != null
                || parsed.getRawFragment() != null) {
                return DEFAULT_RELEASE_URL;
            }
            String rawPath = parsed.getRawPath();
            String decodedPath = parsed.getPath();
            if (rawPath == null
                || !rawPath.equals(decodedPath)
                || !SAFE_RELEASE_PATH.matcher(rawPath).matches()
                || !hasOnlySafePathSegments(rawPath)) {
                return DEFAULT_RELEASE_URL;
            }
            String normalizedPath = parsed.normalize().getPath();
            if (!rawPath.equals(normalizedPath)) {
                return DEFAULT_RELEASE_URL;
            }
            return "https://" + ALLOWED_RELEASE_HOST + rawPath;
        } catch (IllegalArgumentException ex) {
            return DEFAULT_RELEASE_URL;
        }
    }

    private static boolean hasOnlySafePathSegments(String path) {
        for (String segment : path.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    private ReleaseStatusView unavailable(Instant now) {
        return new ReleaseStatusView(
            currentVersion,
            null,
            false,
            ReleaseCheckStatus.UNAVAILABLE,
            DEFAULT_RELEASE_URL,
            null,
            now.toEpochMilli()
        );
    }

    private static ReleasePayload parseReleasePayload(byte[] jsonBytes) {
        String tagName = null;
        String htmlUrl = null;
        String publishedAt = null;
        boolean draft = false;
        boolean prerelease = false;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), jsonBytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                switch (field) {
                    case "tag_name" -> tagName = token == JsonToken.VALUE_STRING ? parser.getString() : null;
                    case "html_url" -> htmlUrl = token == JsonToken.VALUE_STRING ? parser.getString() : null;
                    case "published_at" -> publishedAt = token == JsonToken.VALUE_STRING ? parser.getString() : null;
                    case "draft" -> draft = token == JsonToken.VALUE_TRUE;
                    case "prerelease" -> prerelease = token == JsonToken.VALUE_TRUE;
                    default -> parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) {
                return null;
            }
        }
        if (tagName == null || tagName.isBlank()) {
            return null;
        }
        return new ReleasePayload(tagName.trim(), htmlUrl != null ? htmlUrl.trim() : null, publishedAt, draft, prerelease);
    }

    private static byte[] readBounded(InputStream in) throws IOException {
        if (in == null) {
            return null;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(8192);
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) >= 0) {
            total += read;
            if (total > MAX_RESPONSE_BYTES) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static String normalizeTag(String tag) {
        if (tag == null) {
            return null;
        }
        String trimmed = tag.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        return SEMVER.matcher(trimmed).matches() ? trimmed : null;
    }

    private static int compareSemver(String left, String right) {
        int[] a = parseSemverParts(left);
        int[] b = parseSemverParts(right);
        for (int i = 0; i < 3; i++) {
            int cmp = Integer.compare(a[i], b[i]);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static int[] parseSemverParts(String version) {
        Matcher m = SEMVER.matcher(version);
        if (!m.matches()) {
            throw new IllegalArgumentException("Invalid semver: " + version);
        }
        return new int[]{
            Integer.parseInt(m.group(1)),
            Integer.parseInt(m.group(2)),
            Integer.parseInt(m.group(3))
        };
    }

    private record ReleasePayload(String tagName, String htmlUrl, String publishedAt, boolean draft, boolean prerelease) {
    }

    private record CachedCheck(ReleaseStatusView view, Instant expiresAt) {
    }
}
