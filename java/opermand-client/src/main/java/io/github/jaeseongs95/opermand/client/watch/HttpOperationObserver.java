package io.github.jaeseongs95.opermand.client.watch;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.client.BearerTokens;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDK {@link HttpClient} implementation of {@link OperationObserver} talking to
 * {@code POST /api/operations/watch}, {@code GET /api/{id}?observe=1&waitMs=...}, and
 * {@code GET /api/operations/by-key?operationKey=...&waitMs=...}.
 */
public final class HttpOperationObserver implements OperationObserver {

    public static final long MAX_SERVER_WAIT_MS = 60_000L;
    private static final long REQUEST_TIMEOUT_BUFFER_MS = 15_000L;
    private static final Pattern HEX48 = Pattern.compile("^[a-f0-9]{48}$");
    private static final Pattern OPERATION_KEY = Pattern.compile("^[A-Za-z0-9_.:-]{16,128}$");

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final Function<URI, Map<String, String>> extraHeadersProvider;

    public HttpOperationObserver(HttpClient httpClient, JsonMapper jsonMapper) {
        this(httpClient, jsonMapper, origin -> Map.of());
    }

    public HttpOperationObserver(
        HttpClient httpClient,
        JsonMapper jsonMapper,
        Function<URI, Map<String, String>> extraHeadersProvider
    ) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.extraHeadersProvider = Objects.requireNonNull(extraHeadersProvider, "extraHeadersProvider");
    }

    @Override
    public ObservedOperation observeById(URI adminOrigin, String authorizationHeader, String requestId, long waitMs) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        if (requestId == null || !HEX48.matcher(requestId).matches()) {
            throw new IllegalArgumentException("Operation id must be 48 lowercase hex characters: " + requestId);
        }
        long clampedWait = Math.clamp(waitMs, 0L, MAX_SERVER_WAIT_MS);
        URI uri = resolveEndpoint(adminOrigin, "/api/" + requestId + "?observe=1&waitMs=" + clampedWait);
        return executeObserve(adminOrigin, uri, validAuth, clampedWait);
    }

    @Override
    public ObservedOperation observeByKey(URI adminOrigin, String authorizationHeader, String operationKey, long waitMs) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        if (operationKey == null || !OPERATION_KEY.matcher(operationKey).matches()) {
            throw new IllegalArgumentException("Invalid operationKey format: " + operationKey);
        }
        long clampedWait = Math.clamp(waitMs, 0L, MAX_SERVER_WAIT_MS);
        String encodedKey = URLEncoder.encode(operationKey, StandardCharsets.UTF_8);
        URI uri = resolveEndpoint(adminOrigin, "/api/operations/by-key?operationKey=" + encodedKey + "&waitMs=" + clampedWait);
        return executeObserve(adminOrigin, uri, validAuth, clampedWait);
    }

    @Override
    public BatchWatchResult watchBatch(
        URI adminOrigin,
        String authorizationHeader,
        List<BatchWatchTarget> targets,
        long waitMs
    ) {
        requireHttpOrigin(adminOrigin);
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        Objects.requireNonNull(targets, "targets");
        if (targets.isEmpty()) {
            return new BatchWatchResult(true, List.of(), false);
        }
        long clampedWait = Math.clamp(waitMs, 0L, MAX_SERVER_WAIT_MS);
        URI uri = resolveEndpoint(adminOrigin, "/api/operations/watch");
        List<Map<String, Object>> payloadItems = new ArrayList<>(targets.size());
        for (BatchWatchTarget target : targets) {
            Map<String, Object> item = new LinkedHashMap<>();
            if (target.id() != null && !target.id().isBlank()) {
                item.put("id", target.id());
            } else {
                item.put("operationKey", target.operationKey());
            }
            item.put("afterVersion", Math.max(0L, target.afterVersion()));
            payloadItems.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", payloadItems);
        body.put("waitMs", clampedWait);
        String jsonBody = jsonMapper.writeValueAsString(body);

        HttpResponse<String> response = sendRequestWithCfRefresh(adminOrigin, uri, validAuth, clampedWait, jsonBody);
        int status = response.statusCode();
        if (status == 404 || status == 405) {
            return new BatchWatchResult(false, List.of(), false);
        }
        JsonNode root = tryParseJson(response.body());
        if (status < 200 || status >= 300) {
            String errorCode = status == 302 ? "CLOUDFLARE_ACCESS_AUTH_REQUIRED" : extractErrorCode(root, status);
            boolean retryable = status == 302 || status == 429 || status >= 500;
            throw new OperationObserveException(status, errorCode, retryable,
                "Batch watch endpoint returned HTTP " + status + " (" + errorCode + ")");
        }
        if (root == null || !root.isObject()) {
            throw new OperationObserveException(status, "INVALID_RESPONSE", true, "Invalid JSON response from batch watch endpoint");
        }
        if (root.has("ok") && root.path("ok").isBoolean() && !root.path("ok").booleanValue()) {
            JsonNode errNode = root.path("error");
            String code = textOrNull(errNode, "code");
            boolean retryable = errNode.has("retryable") && errNode.path("retryable").isBoolean()
                && errNode.path("retryable").booleanValue();
            throw new OperationObserveException(status, code == null ? "REQUEST_REFUSED" : code, retryable,
                "Batch watch refused: " + (code == null ? "REQUEST_REFUSED" : code));
        }

        JsonNode data = root.has("data") && root.path("data").isObject() ? root.path("data") : root;
        boolean timedOut = data.has("timedOut") && data.path("timedOut").isBoolean() && data.path("timedOut").booleanValue();
        List<BatchWatchItemResult> parsedItems = new ArrayList<>();
        JsonNode itemsNode = data.path("items");
        if (itemsNode.isArray()) {
            for (JsonNode itemNode : itemsNode) {
                String id = textOrNull(itemNode, "id");
                String operationKey = textOrNull(itemNode, "operationKey");
                String itemStatus = textOrNull(itemNode, "status");
                Long version = itemNode.has("version") && itemNode.path("version").isIntegralNumber()
                    ? itemNode.path("version").longValue()
                    : null;
                ObservedOperation op = itemNode.has("operation") && itemNode.path("operation").isObject()
                    ? parseObservedOperation(itemNode.path("operation"))
                    : null;
                parsedItems.add(new BatchWatchItemResult(
                    id, operationKey, BatchWatchItemStatus.fromWireValueOrUnknown(itemStatus), version, op));
            }
        }
        return new BatchWatchResult(true, List.copyOf(parsedItems), timedOut);
    }

    private ObservedOperation executeObserve(URI adminOrigin, URI uri, String authorizationHeader, long waitMs) {
        HttpResponse<String> response = sendRequestWithCfRefresh(adminOrigin, uri, authorizationHeader, waitMs, null);
        int status = response.statusCode();
        JsonNode root = tryParseJson(response.body());
        if (status < 200 || status >= 300) {
            String errorCode = status == 302 ? "CLOUDFLARE_ACCESS_AUTH_REQUIRED" : extractErrorCode(root, status);
            boolean retryable = status == 302 || status == 429 || status >= 500;
            throw new OperationObserveException(status, errorCode, retryable,
                "Observe endpoint returned HTTP " + status + " (" + errorCode + ")");
        }
        if (root == null || !root.isObject()) {
            throw new OperationObserveException(status, "INVALID_RESPONSE", true, "Invalid JSON response from observe endpoint");
        }
        if (root.has("ok") && root.path("ok").isBoolean() && !root.path("ok").booleanValue()) {
            JsonNode errNode = root.path("error");
            String code = textOrNull(errNode, "code");
            boolean retryable = errNode.has("retryable") && errNode.path("retryable").isBoolean()
                && errNode.path("retryable").booleanValue();
            throw new OperationObserveException(status, code == null ? "REQUEST_REFUSED" : code, retryable,
                "Observe request refused: " + (code == null ? "REQUEST_REFUSED" : code));
        }
        JsonNode data = root.has("data") && root.path("data").isObject() ? root.path("data") : root;
        return parseObservedOperation(data);
    }

    private ObservedOperation parseObservedOperation(JsonNode data) {
        String id = textOrNull(data, "id");
        String state = textOrNull(data, "state");
        if (id == null || state == null) {
            throw new OperationObserveException(200, "INVALID_RESPONSE", true,
                "Observe response missing required 'id' or 'state' field");
        }
        String operationKey = textOrNull(data, "operationKey");
        String targetId = textOrNull(data, "targetId");
        Boolean failed = data.has("failed") && data.path("failed").isBoolean() ? data.path("failed").booleanValue() : null;
        String failureCode = textOrNull(data, "failureCode");
        Integer exitCode = extractExitCode(data);
        boolean waitTimedOut = data.has("waitTimedOut") && data.path("waitTimedOut").isBoolean()
            && data.path("waitTimedOut").booleanValue();
        return new ObservedOperation(id, operationKey, targetId, state, failed, failureCode, exitCode, waitTimedOut);
    }

    private HttpResponse<String> sendRequestWithCfRefresh(
        URI adminOrigin,
        URI uri,
        String authorizationHeader,
        long waitMs,
        String postJsonBody
    ) {
        HttpResponse<String> response = sendHttpRequest(adminOrigin, uri, authorizationHeader, waitMs, postJsonBody);
        if (response.statusCode() == 302
            && extraHeadersProvider instanceof CloudflareAccessHeaderProvider cfProvider
            && cfProvider.isConfigured()) {
            cfProvider.invalidate(adminOrigin);
            response = sendHttpRequest(adminOrigin, uri, authorizationHeader, waitMs, postJsonBody);
        }
        return response;
    }

    private HttpResponse<String> sendHttpRequest(
        URI adminOrigin,
        URI uri,
        String authorizationHeader,
        long waitMs,
        String postJsonBody
    ) {
        String validAuth = BearerTokens.requireValidAuthorizationHeader(authorizationHeader);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .header("Accept", "application/json")
            .timeout(Duration.ofMillis(waitMs + REQUEST_TIMEOUT_BUFFER_MS));
        try {
            builder.header("Authorization", validAuth);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid Authorization header");
        }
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
        if (postJsonBody != null) {
            builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(postJsonBody, StandardCharsets.UTF_8));
        } else {
            builder.GET();
        }
        try {
            return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new OperationObserveException(0, "NETWORK_ERROR", true, "Observe HTTP request failed: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new OperationObserveException(0, "INTERRUPTED", false, "Observe HTTP request interrupted", ex);
        }
    }

    private JsonNode tryParseJson(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(body);
        } catch (JacksonException ex) {
            return null;
        }
    }

    private static String extractErrorCode(JsonNode root, int status) {
        if (root != null && root.isObject()) {
            String nested = textOrNull(root.path("error"), "code");
            if (nested != null) {
                return nested;
            }
            String direct = textOrNull(root, "error");
            if (direct != null) {
                return direct;
            }
            String code = textOrNull(root, "code");
            if (code != null) {
                return code;
            }
        }
        return "HTTP_" + status;
    }

    private static Integer extractExitCode(JsonNode data) {
        JsonNode exec = data.path("execution");
        if (exec.isObject() && exec.has("exitCode") && exec.path("exitCode").isIntegralNumber()) {
            return exec.path("exitCode").intValue();
        }
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode child = node.get(field);
        return child != null && child.isString() && !child.stringValue().isBlank() ? child.stringValue() : null;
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

    private static URI resolveEndpoint(URI origin, String pathAndQuery) {
        String base = origin.toString();
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return URI.create(trimmed + pathAndQuery);
    }
}
