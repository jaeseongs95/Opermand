package io.github.jaeseongs95.opermand.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Function;

/**
 * Shared HTTP origin validation, bounded response body reading, and safe extra-header application
 * across {@code opermand-client} CLI, upload, and watch transports.
 */
public final class ClientHttpSupport {

    public static final int DEFAULT_MAX_RESPONSE_BYTES = 1_048_576;

    private static final Set<String> RESERVED_EXTRA_HEADERS = Set.of(
        "authorization",
        "proxy-authorization",
        "host",
        "content-length",
        "content-type",
        "transfer-encoding",
        "accept",
        "connection",
        "cookie",
        "x-chunk-sha256"
    );

    public ClientHttpSupport() {
    }

    /** Parses and strictly validates an HTTP(S) origin string without echoing credentials on failure. */
    public URI parseHttpOrigin(String rawOrigin) {
        Objects.requireNonNull(rawOrigin, "origin");
        URI uri;
        try {
            uri = URI.create(rawOrigin.trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Origin is not a valid URI");
        }
        return requireHttpOrigin(uri);
    }

    /** Validates an already-parsed HTTP(S) origin URI, rejecting userinfo, query, fragment, missing host, and non-loopback HTTP. */
    public URI requireHttpOrigin(URI origin) {
        Objects.requireNonNull(origin, "adminOrigin");
        if (origin.getUserInfo() != null || origin.getQuery() != null || origin.getFragment() != null) {
            throw new IllegalArgumentException("Origin must not contain userinfo, query, or fragment");
        }
        String scheme = origin.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            if (origin.getHost() == null || origin.getHost().isBlank()) {
                throw new IllegalArgumentException("Origin must include a host");
            }
            return origin;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            if (isLoopbackHost(origin.getHost())) {
                return origin;
            }
            throw new IllegalArgumentException("Non-loopback origins must use https");
        }
        throw new IllegalArgumentException("Origin must use https (or http for loopback)");
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        return "localhost".equalsIgnoreCase(host)
            || "127.0.0.1".equals(host)
            || "::1".equals(host)
            || "[::1]".equals(host);
    }

    /**
     * Validates and applies caller-supplied extra headers (such as Cloudflare Access headers),
     * preventing overrides of reserved protocol/authentication headers and case-insensitive duplicates.
     */
    public void applySafeExtraHeaders(
        HttpRequest.Builder builder,
        URI origin,
        Function<URI, Map<String, String>> extraHeadersProvider
    ) {
        Map<String, String> extraHeaders = extraHeadersProvider.apply(origin);
        if (extraHeaders == null || extraHeaders.isEmpty()) {
            return;
        }
        Set<String> seenLower = new HashSet<>();
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            BearerTokens.requireValidHeader(name, value);
            String lower = name.toLowerCase(Locale.ROOT);
            if (RESERVED_EXTRA_HEADERS.contains(lower)) {
                throw new IllegalArgumentException("Invalid HTTP header: " + name);
            }
            if (!seenLower.add(lower)) {
                throw new IllegalArgumentException("Duplicate HTTP header: " + name);
            }
            try {
                builder.header(name, value);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid HTTP header: " + name);
            }
        }
    }

    /** Returns a strict UTF-8 {@link HttpResponse.BodyHandler} enforcing a hard byte limit before full buffering. */
    public HttpResponse.BodyHandler<String> boundedUtf8BodyHandler(int maxBytes) {
        if (maxBytes < 1) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        return _ -> new BoundedUtf8BodySubscriber(maxBytes);
    }

    private static final class BoundedUtf8BodySubscriber implements HttpResponse.BodySubscriber<String> {

        private final int maxBytes;
        private final CompletableFuture<String> bodyFuture = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private long totalBytes;
        private boolean failed;

        private BoundedUtf8BodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public CompletionStage<String> getBody() {
            return bodyFuture;
        }

        @Override
        public void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            sub.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (failed) {
                return;
            }
            for (ByteBuffer chunk : items) {
                int remaining = chunk.remaining();
                if (remaining == 0) {
                    continue;
                }
                if (totalBytes + remaining > maxBytes) {
                    failed = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    bodyFuture.completeExceptionally(
                        new IOException("HTTP response body exceeds maximum allowed size of " + maxBytes + " bytes")
                    );
                    return;
                }
                if (chunk.hasArray()) {
                    buffer.write(chunk.array(), chunk.arrayOffset() + chunk.position(), remaining);
                    chunk.position(chunk.position() + remaining);
                } else {
                    byte[] copy = new byte[remaining];
                    chunk.get(copy);
                    buffer.write(copy, 0, remaining);
                }
                totalBytes += remaining;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!failed) {
                failed = true;
                bodyFuture.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (failed) {
                return;
            }
            try {
                String decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buffer.toByteArray()))
                    .toString();
                bodyFuture.complete(decoded);
            } catch (IOException ex) {
                bodyFuture.completeExceptionally(ex);
            }
        }
    }
}
