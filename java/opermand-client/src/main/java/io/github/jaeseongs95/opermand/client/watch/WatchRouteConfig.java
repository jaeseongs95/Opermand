package io.github.jaeseongs95.opermand.client.watch;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.client.inbox.CompletionInbox;

/**
 * Metadata-only multi-origin routing configuration ({@code completion-watch.json}) mapping MCP server/tool names
 * to their respective Opermand admin origins and token reference paths/environment variable names.
 * Never stores credentials or response bodies.
 */
public final class WatchRouteConfig {

    private static final int MAX_CONFIG_BYTES = 131_072;
    private static final Pattern SAFE_ENV_NAME = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");

    private final List<Route> routes;
    private final String defaultCloudflared;

    public WatchRouteConfig(List<Route> routes) {
        this(routes, null);
    }

    public WatchRouteConfig(List<Route> routes, String defaultCloudflared) {
        this.routes = List.copyOf(Objects.requireNonNull(routes, "routes"));
        this.defaultCloudflared = defaultCloudflared;
    }

    public List<Route> routes() {
        return routes;
    }

    public String defaultCloudflared() {
        return defaultCloudflared;
    }

    public static boolean isSafeEnvName(String name) {
        return name != null && SAFE_ENV_NAME.matcher(name.trim()).matches();
    }

    public static WatchRouteConfig load(Path configPath, JsonMapper jsonMapper) {
        Objects.requireNonNull(configPath, "configPath");
        Objects.requireNonNull(jsonMapper, "jsonMapper");
        Path safe = CompletionInbox.validateSafePath(configPath);
        if (!Files.isRegularFile(safe, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Watch config file not found: " + safe);
        }
        try {
            long size = Files.size(safe);
            if (size > MAX_CONFIG_BYTES) {
                throw new IllegalArgumentException("Watch config exceeds maximum size: " + safe);
            }
            String raw = Files.readString(safe, StandardCharsets.UTF_8);
            JsonNode root = jsonMapper.readTree(raw);
            if (root == null || !root.isObject() || !root.path("routes").isArray()) {
                throw new IllegalArgumentException("Watch config must be a JSON object with a 'routes' array");
            }
            String topCloudflared = textOrNull(root, "cloudflared");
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
                String origin = textOrNull(item, "origin");
                if (origin == null) {
                    throw new IllegalArgumentException("Watch route #" + idx + " missing required 'origin'");
                }
                String name = textOrNull(item, "name");
                if (name == null) {
                    name = "route-" + idx;
                }
                String tokenFile = textOrNull(item, "tokenFile");
                if (tokenFile != null) {
                    CompletionInbox.validateSafePath(tokenFile);
                }
                String tokenEnv = textOrNull(item, "tokenEnv");
                if (tokenEnv != null && !SAFE_ENV_NAME.matcher(tokenEnv).matches()) {
                    throw new IllegalArgumentException("Invalid tokenEnv name in watch route '" + name + "': " + tokenEnv);
                }
                String routeCloudflared = textOrNull(item, "cloudflared");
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
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading watch config: " + safe, ex);
        }
    }

    public Optional<Route> findByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String needle = name.trim();
        for (Route route : routes) {
            if (route.name().equalsIgnoreCase(needle)) {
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
     * ({@link Optional#empty()}) whenever multiple distinct routes match ambiguously.</p>
     */
    public Optional<Route> matchTool(String toolName, String mcpServerName, String mcpToolName) {
        List<String> candidates = new ArrayList<>(2);
        if (mcpToolName != null && !mcpToolName.isBlank()) {
            candidates.add(mcpToolName.trim().toLowerCase(Locale.ROOT));
        }
        if (toolName != null && !toolName.isBlank()) {
            candidates.add(toolName.trim().toLowerCase(Locale.ROOT));
        }
        String serverLower = mcpServerName != null && !mcpServerName.isBlank()
            ? mcpServerName.trim().toLowerCase(Locale.ROOT) : null;

        // 1. Explicit host-reported mcpServerName (exact first, then hyphen/underscore-normalized, fail-closed on collision).
        if (serverLower != null) {
            MatchResult exact = matchRoutes(r -> routeContainsServer(r, serverLower, false));
            if (exact.decided()) {
                return exact.toOptional();
            }
            String serverNorm = serverLower.replace('-', '_');
            MatchResult norm = matchRoutes(r -> routeContainsServer(r, serverNorm, true));
            if (norm.decided()) {
                return norm.toOptional();
            }
            // If host reported a specific server name that matched no route's server list, only allow
            // exact tool match on routes that do not pin a different server list.
            return matchRoutes(r -> r.servers().isEmpty() && routeMatchesTool(r, candidates)).toOptional();
        }

        // 2. Exact configured tool name match (when no explicit host server name was supplied).
        MatchResult exactTool = matchRoutes(r -> routeMatchesTool(r, candidates));
        if (exactTool.decided()) {
            return exactTool.toOptional();
        }

        // 3. Unambiguous structured server segment extraction (mcp__<server>__<tool> or mcp:<server>:<tool>).
        List<String> extractedServers = extractStructuredServers(candidates);
        if (!extractedServers.isEmpty()) {
            MatchResult exactExtracted = matchRoutes(r -> routeMatchesAnyExtractedServer(r, extractedServers, false));
            if (exactExtracted.decided()) {
                return exactExtracted.toOptional();
            }
            // 4. Codex CDX-14 hyphen->underscore fallback on full extracted server segment (fail-closed on collision).
            return matchRoutes(r -> routeMatchesAnyExtractedServer(r, extractedServers, true)).toOptional();
        }
        return Optional.empty();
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
     * ({@code mcp__<server>__<tool>} or {@code mcp:<server>:<tool>}) without falling back to
     * ambiguous single-underscore prefixes.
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
        return null;
    }

    private static List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (item.isString() && !item.stringValue().isBlank()) {
                out.add(item.stringValue().trim());
            }
        }
        return List.copyOf(out);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode child = node.get(field);
        return child != null && child.isString() && !child.stringValue().isBlank() ? child.stringValue().trim() : null;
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
        public Route {
            name = Objects.requireNonNull(name, "name").trim();
            origin = Objects.requireNonNull(origin, "origin").trim();
            servers = List.copyOf(Objects.requireNonNull(servers, "servers"));
            tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
        }
    }
}
