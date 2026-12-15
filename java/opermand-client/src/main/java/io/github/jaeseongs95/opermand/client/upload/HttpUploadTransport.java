package io.github.jaeseongs95.opermand.client.upload;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.BearerTokens;
import io.github.jaeseongs95.opermand.domain.file.FileName;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;

/**
 * JDK {@link HttpClient} implementation of {@link UploadTransport} talking to the B-2a {@code /api/artifacts} endpoints.
 */
public final class HttpUploadTransport implements UploadTransport {

    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final String HEADER_CHUNK_SHA256 = "X-Chunk-SHA256";
    private static final int OK_MIN = 200;
    private static final int OK_MAX_EXCLUSIVE = 300;

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Function<URI, Map<String, String>> extraHeadersProvider;
    private final Duration requestTimeout;

    public HttpUploadTransport(HttpClient httpClient, JsonMapper jsonMapper) {
        this(httpClient, jsonMapper, origin -> Map.of(), DEFAULT_REQUEST_TIMEOUT);
    }

    public HttpUploadTransport(
        HttpClient httpClient,
        JsonMapper jsonMapper,
        Function<URI, Map<String, String>> extraHeadersProvider
    ) {
        this(httpClient, jsonMapper, extraHeadersProvider, DEFAULT_REQUEST_TIMEOUT);
    }

    public HttpUploadTransport(
        HttpClient httpClient,
        JsonMapper jsonMapper,
        Function<URI, Map<String, String>> extraHeadersProvider,
        Duration requestTimeout
    ) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.extraHeadersProvider = Objects.requireNonNull(extraHeadersProvider, "extraHeadersProvider");
        Objects.requireNonNull(requestTimeout, "requestTimeout");
        if (requestTimeout.isNegative() || requestTimeout.isZero()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        this.requestTimeout = requestTimeout;
    }

    @Override
    public ArtifactUuid begin(URI adminOrigin, String authorizationHeader, RequestKey operationKey, FileName fileName, long size, Digest sha256) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        Objects.requireNonNull(operationKey, "operationKey");
        Objects.requireNonNull(fileName, "fileName");
        Objects.requireNonNull(sha256, "sha256");

        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("operationKey", operationKey.value());
        bodyMap.put("fileName", fileName.value());
        bodyMap.put("size", size);
        bodyMap.put("sha256", sha256.hex());

        JsonNode json = sendJson(adminOrigin, "POST", resolveEndpoint(adminOrigin, "/api/artifacts"), validAuth, serialize(bodyMap));
        return ArtifactUuid.parse(requireString(json, "uuid"));
    }

    @Override
    public ChunkAck putChunk(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid, int sequence, byte[] bytes, Digest chunkSha256) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        Objects.requireNonNull(uuid, "uuid");
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(chunkSha256, "chunkSha256");

        URI uri = resolveEndpoint(adminOrigin, "/api/artifacts/" + uuid.text() + "/chunks/" + sequence);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(requestTimeout)
            .header("Content-Type", "application/octet-stream")
            .header(HEADER_CHUNK_SHA256, chunkSha256.hex());
        applyAuthorizationHeader(builder, validAuth);
        applyExtraHeaders(builder, adminOrigin);
        HttpRequest request = builder.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        JsonNode json = executeAndParse(request);
        ArtifactUuid responseUuid = ArtifactUuid.parse(requireString(json, "uuid"));
        int sequenceAck = requireInt(json, "sequence");
        long receivedBytes = requireLong(json, "received");
        return new ChunkAck(responseUuid, sequenceAck, receivedBytes);
    }

    @Override
    public ArtifactUuid complete(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        Objects.requireNonNull(uuid, "uuid");

        URI uri = resolveEndpoint(adminOrigin, "/api/artifacts/" + uuid.text() + "/complete");
        JsonNode json = sendJson(adminOrigin, "POST", uri, validAuth, "{}");
        return ArtifactUuid.parse(requireString(json, "uuid"));
    }

    @Override
    public StagedStatus stat(URI adminOrigin, String authorizationHeader, ArtifactUuid uuid) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        Objects.requireNonNull(uuid, "uuid");

        URI uri = resolveEndpoint(adminOrigin, "/api/artifacts/" + uuid.text());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(requestTimeout);
        applyAuthorizationHeader(builder, validAuth);
        applyExtraHeaders(builder, adminOrigin);
        HttpRequest request = builder.GET().build();
        JsonNode json = executeAndParse(request);
        ArtifactUuid responseUuid = ArtifactUuid.parse(requireString(json, "uuid"));
        String state = requireString(json, "state");
        long declaredBytes = requireLong(json, "size");
        long receivedBytes = requireLong(json, "received");
        Digest sha256 = new Digest(requireString(json, "sha256"));
        return new StagedStatus(responseUuid, state, declaredBytes, receivedBytes, sha256);
    }

    private JsonNode sendJson(URI adminOrigin, String method, URI uri, String authorizationHeader, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .timeout(requestTimeout)
            .header("Content-Type", "application/json");
        applyAuthorizationHeader(builder, authorizationHeader);
        applyExtraHeaders(builder, adminOrigin);
        HttpRequest request = builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        return executeAndParse(request);
    }

    private static void applyAuthorizationHeader(HttpRequest.Builder builder, String authorizationHeader) {
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        try {
            builder.header("Authorization", validAuth);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid Authorization header");
        }
    }

    private void applyExtraHeaders(HttpRequest.Builder builder, URI adminOrigin) {
        Map<String, String> extraHeaders = extraHeadersProvider.apply(adminOrigin);
        if (extraHeaders != null) {
            for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
                BearerTokens.requireValidHeader(entry.getKey(), entry.getValue());
                try {
                    builder.header(entry.getKey(), entry.getValue());
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("Invalid HTTP header: " + entry.getKey());
                }
            }
        }
    }

    private JsonNode executeAndParse(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new UncheckedIOException("Upload HTTP request failed: " + request.uri(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Upload HTTP request interrupted: " + request.uri(), ex);
        }
        int status = response.statusCode();
        if (status < OK_MIN || status >= OK_MAX_EXCLUSIVE) {
            throw new IllegalStateException("Upload HTTP endpoint returned status " + status);
        }
        try {
            return jsonMapper.readTree(response.body());
        } catch (JacksonException ex) {
            throw new IllegalStateException("Invalid JSON response from upload endpoint", ex);
        }
    }

    private String serialize(Map<String, Object> bodyMap) {
        try {
            return jsonMapper.writeValueAsString(bodyMap);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed serializing upload request JSON", ex);
        }
    }

    private static void requireHttpOrigin(URI origin) {
        Objects.requireNonNull(origin, "adminOrigin");
        String scheme = origin.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            String host = origin.getHost();
            if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host)) {
                return;
            }
            throw new IllegalArgumentException("Non-loopback origins must use https: " + origin);
        }
        throw new IllegalArgumentException("adminOrigin must use http (loopback only) or https scheme");
    }

    private static URI resolveEndpoint(URI origin, String path) {
        String base = origin.toString();
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return URI.create(trimmed + path);
    }

    private static String requireString(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isString()) {
            throw new IllegalStateException("Missing string field '" + field + "' in upload response");
        }
        return child.asString();
    }

    private static int requireInt(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isIntegralNumber()) {
            throw new IllegalStateException("Missing integer field '" + field + "' in upload response");
        }
        return child.intValue();
    }

    private static long requireLong(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isIntegralNumber()) {
            throw new IllegalStateException("Missing integer field '" + field + "' in upload response");
        }
        return child.longValue();
    }
}
