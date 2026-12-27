package io.github.jaeseongs95.opermand.client.watch;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.ClientEnvPolicy;
import io.github.jaeseongs95.opermand.client.ClientHttpSupport;
import io.github.jaeseongs95.opermand.client.fs.SafeFilesystem;
import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;

/**
 * Metadata-only multi-origin routing configuration ({@code completion-watch.json}) mapping MCP server/tool names
 * to their respective Opermand admin origins and token reference paths/environment variable names.
 * Never stores credentials or response bodies.
 */
public record WatchRouteConfig(List<Route> routes, String defaultCloudflared) {

    private static final int MAX_CONFIG_BYTES = 131_072;
    private static final SafeFilesystem SAFE_FS = SafeFilesystem.INSTANCE;

    public WatchRouteConfig {
        routes = List.copyOf(Objects.requireNonNull(routes, "routes"));
    }

    public WatchRouteConfig(List<Route> routes) {
        this(routes, null);
    }

    public static boolean isSafeEnvName(String name) {
        return ClientEnvPolicy.defaultPolicy().isSafeEnvName(name);
    }

    public static WatchRouteConfig load(Path configPath, JsonMapper jsonMapper) {
        Objects.requireNonNull(configPath, "configPath");
        Objects.requireNonNull(jsonMapper, "jsonMapper");
        Path safe = SAFE_FS.validateSafePath(configPath);
        if (Files.notExists(safe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Watch config file not found: " + safe);
        }
        String raw = readBoundedConfig(safe);
        JsonMapper strictMapper = ClientHttpSupport.strictJsonMapper(jsonMapper);
        try {
            JsonNode root = strictMapper.readTree(raw);
            if (root == null || !root.isObject() || !root.path("routes").isArray()) {
                throw new IllegalArgumentException("Watch config must be a JSON object with a 'routes' array");
            }
            String topCloudflared = rawTextOrNull(root, "cloudflared");
            if (topCloudflared != null) {
                CompletionInbox.validateSafePath(topCloudflared);
            }
            List<Route> parsed = new ArrayList<>();
            int idx = 0;
            for (JsonNode item : root.path("routes")) {
                idx++;
                if (!item.isObject()) {
                    throw new IllegalArgumentException("Watch route #" + idx + " must be a JSON object");
                }
                if (item.has("token") || item.has("bearerToken") || item.has("secret")
                    || item.has("accessToken") || item.has("cfAccessClientSecret")) {
                    throw new IllegalArgumentException("Watch config must not store literal tokens; use tokenFile or tokenEnv");
                }
                String origin = rawTextOrNull(item, "origin");
                if (origin == null) {
                    throw new IllegalArgumentException("Watch route #" + idx + " missing required 'origin'");
                }
                String name = textOrNull(item, "name");
                if (name == null) {
                    name = "route-" + idx;
                }
                String tokenFile = rawTextOrNull(item, "tokenFile");
                if (tokenFile != null) {
                    CompletionInbox.validateSafePath(tokenFile);
                }
                String rawTokenEnv = rawTokenEnvOrNull(item);
                String tokenEnv = null;
                if (rawTokenEnv != null) {
                    if (!ClientEnvPolicy.defaultPolicy().isAllowedTokenEnvKey(rawTokenEnv)) {
                        throw new IllegalArgumentException("Invalid tokenEnv name in watch route '" + name + "'");
                    }
                    tokenEnv = rawTokenEnv;
                }
                String routeCloudflared = rawTextOrNull(item, "cloudflared");
                if (routeCloudflared != null) {
                    CompletionInbox.validateSafePath(routeCloudflared);
                }
                List<String> servers = readStringList(item.path("servers"));
                List<String> tools = readStringList(item.path("tools"));
                parsed.add(new Route(name, origin, tokenFile, tokenEnv, routeCloudflared != null ? routeCloudflared : topCloudflared, servers, tools));
            }
            return new WatchRouteConfig(parsed, topCloudflared);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Invalid JSON in watch config " + safe + ": " + ex.getMessage(), ex);
        }
    }

    private static String readBoundedConfig(Path safe) {
        try {
            return SAFE_FS.readBoundedUtf8File(safe, MAX_CONFIG_BYTES);
        } catch (SafeFilesystem.FileTooLargeException ex) {
            throw new IllegalArgumentException("Watch config exceeds maximum size: " + safe, ex);
        }
    }

    public Optional<Route> findByName(String name) {
        if (name == null || name.isEmpty() || ClientHttpSupport.hasControlOrOuterWhitespace(name)) {
            return Optional.empty();
        }
        for (Route route : routes) {
            if (route.name().equalsIgnoreCase(name)) {
                return Optional.of(route);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves the route matching an MCP tool call across Claude Code ({@code mcp__<server>__<tool>}),
     * Codex ({@code mcp__<server>__<tool>}), and Antigravity ({@code call_mcp_tool} with {@code ServerName}/{@code ToolName}).
     *
     * <p>Evaluates explicit host {@code mcpServerName} before tool-name heuristics and fails closed
     * ({@link Optional#empty()}) whenever multiple distinct routes match ambiguously or inputs contain
     * control characters or leading/trailing whitespace.</p>
     */
    public Optional<Route> matchTool(String toolName, String mcpServerName, String mcpToolName) {
        if (ClientHttpSupport.hasControlOrOuterWhitespace(toolName)
            || ClientHttpSupport.hasControlOrOuterWhitespace(mcpServerName)
            || ClientHttpSupport.hasControlOrOuterWhitespace(mcpToolName)) {
            return Optional.empty();
        }
        List<String> candidates = new ArrayList<>(2);
        if (mcpToolName != null && !mcpToolName.isEmpty()) {
            candidates.add(mcpToolName.toLowerCase(Locale.ROOT));
        }
        if (toolName != null && !toolName.isEmpty()) {
            candidates.add(toolName.toLowerCase(Locale.ROOT));
        }
        String serverLower = mcpServerName != null && !mcpServerName.isEmpty()
            ? mcpServerName.toLowerCase(Locale.ROOT) : null;

        // 1. Explicit host-reported mcpServerName (exact first, then hyphen/underscore-normalized, fail-closed on collision).
        if (serverLower != null) {
            return matchByServerIdentifier(List.of(serverLower), candidates);
        }

        // 2. Unambiguous structured server segment extraction (mcp__<server>__<tool>, mcp:<server>:<tool>, <server>/<tool>)
        //    MUST be evaluated before tool-name matching and MUST enforce r.servers() pinning boundaries.
        List<String> extractedServers = extractStructuredServers(candidates);
        if (!extractedServers.isEmpty()) {
            if (extractedServers.size() > 1) {
                return Optional.empty();
            }
            return matchByServerIdentifier(extractedServers, candidates);
        }

        // 3. Unstructured tool name fallback (no explicit or structured server identifier):
        //    only exact tool name match is allowed so server-pinned routes cannot be hijacked by suffixed tool names.
        return matchRoutes(r -> routeMatchesExactTool(r, candidates)).toOptional();
    }

    private Optional<Route> matchByServerIdentifier(List<String> servers, List<String> candidates) {
        MatchResult exact = matchRoutes(r -> routeMatchesAnyExtractedServer(r, servers, false));
        if (exact.decided()) {
            return exact.toOptional();
        }
        MatchResult norm = matchRoutes(r -> routeMatchesAnyExtractedServer(r, servers, true));
        if (norm.decided()) {
            return norm.toOptional();
        }
        // If a specific server identifier matched no route's server list, only allow tool matching
        // on routes that do not pin a different server list (fail-closed across origin boundaries).
        return matchRoutes(r -> r.servers().isEmpty() && routeMatchesTool(r, candidates)).toOptional();
    }

    private MatchResult matchRoutes(java.util.function.Predicate<Route> predicate) {
        Route found = null;
        for (Route route : routes) {
            if (predicate.test(route)) {
                if (found != null) {
                    return new MatchResult(null, true);
                }
                found = route;
            }
        }
        return new MatchResult(found, false);
    }

    private record MatchResult(Route unique, boolean ambiguous) {
        boolean decided() {
            return ambiguous || unique != null;
        }

        Optional<Route> toOptional() {
            return ambiguous ? Optional.empty() : Optional.ofNullable(unique);
        }
    }

    private static boolean routeContainsServer(Route route, String needle, boolean normalizeHyphens) {
        for (String configuredServer : route.servers()) {
            String lower = configuredServer.toLowerCase(Locale.ROOT);
            String target = normalizeHyphens ? lower.replace('-', '_') : lower;
            if (needle.equals(target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean routeMatchesExactTool(Route route, List<String> candidates) {
        for (String configuredTool : route.tools()) {
            String lower = configuredTool.toLowerCase(Locale.ROOT);
            for (String candidate : candidates) {
                if (candidate.equals(lower)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean routeMatchesTool(Route route, List<String> candidates) {
        for (String configuredTool : route.tools()) {
            String lower = configuredTool.toLowerCase(Locale.ROOT);
            for (String candidate : candidates) {
                if (candidate.equals(lower)
                    || candidate.endsWith("__" + lower)
                    || candidate.endsWith(":" + lower)
                    || candidate.endsWith("/" + lower)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean routeMatchesAnyExtractedServer(Route route, List<String> extractedServers, boolean normalizeHyphens) {
        for (String extracted : extractedServers) {
            String key = normalizeHyphens ? extracted.replace('-', '_') : extracted;
            if (routeContainsServer(route, key, normalizeHyphens)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractStructuredServers(List<String> candidates) {
        List<String> servers = new ArrayList<>(candidates.size());
        for (String candidate : candidates) {
            String extracted = extractServerSegment(candidate);
            if (extracted != null && !servers.contains(extracted)) {
                servers.add(extracted);
            }
        }
        return servers;
    }

    /**
     * Extracts the server identifier strictly from unambiguous structured MCP tool names
     * ({@code mcp__<server>__<tool>}, {@code mcp:<server>:<tool>}, or {@code <server>/<tool>})
     * without falling back to ambiguous single-underscore prefixes.
     */
    private static String extractServerSegment(String candidate) {
        if (candidate.startsWith("mcp__")) {
            int nextSep = candidate.indexOf("__", 5);
            if (nextSep > 5 && nextSep + 2 < candidate.length()) {
                return candidate.substring(5, nextSep);
            }
            return null;
        }
        if (candidate.startsWith("mcp:")) {
            int nextSep = candidate.indexOf(':', 4);
            if (nextSep > 4 && nextSep + 1 < candidate.length()) {
                return candidate.substring(4, nextSep);
            }
            return null;
        }
        int slash = candidate.indexOf('/');
        if (slash > 0 && slash + 1 < candidate.length()) {
            return candidate.substring(0, slash);
        }
        return null;
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isString() && !item.stringValue().isBlank()) {
                String raw = item.stringValue();
                ClientHttpSupport.rejectControlOrOuterWhitespace(raw, "route match entry");
                out.add(raw);
            }
        }
        return List.copyOf(out);
    }

    private static String rawTokenEnvOrNull(JsonNode node) {
        JsonNode child = node.get("tokenEnv");
        return child != null && child.isString() && !child.stringValue().isBlank() ? child.stringValue() : null;
    }

    private static String rawTextOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child != null && child.isString() && !child.stringValue().isBlank() ? child.stringValue() : null;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || !child.isString() || child.stringValue().isBlank()) {
            return null;
        }
        String raw = child.stringValue();
        io.github.jaeseongs95.opermand.client.ClientHttpSupport.rejectControlOrOuterWhitespace(raw, field);
        return raw;
    }

    public record Route(
        String name,
        String origin,
        String tokenFile,
        String tokenEnv,
        String cloudflared,
        List<String> servers,
        List<String> tools
    ) {
        private static final ClientHttpSupport HTTP_SUPPORT = new ClientHttpSupport();

        public Route {
            Objects.requireNonNull(name, "name");
            if (name.isBlank()) {
                throw new IllegalArgumentException("Watch route name must not be blank");
            }
            ClientHttpSupport.rejectControlOrOuterWhitespace(name, "route name");
            origin = Objects.requireNonNull(origin, "origin");
            HTTP_SUPPORT.parseHttpOrigin(origin);
            if (tokenEnv != null && !tokenEnv.isBlank()) {
                if (!ClientEnvPolicy.defaultPolicy().isAllowedTokenEnvKey(tokenEnv)) {
                    throw new IllegalArgumentException("Invalid tokenEnv name in watch route '" + name + "'");
                }
            }
            servers = List.copyOf(Objects.requireNonNull(servers, "servers"));
            tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        }
    }
}
