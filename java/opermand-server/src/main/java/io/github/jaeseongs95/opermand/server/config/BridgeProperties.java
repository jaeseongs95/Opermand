package io.github.jaeseongs95.opermand.server.config;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.validation.annotation.Validated;

import io.github.jaeseongs95.opermand.app.oauth.OAuthRuntimePolicy;
import io.github.jaeseongs95.opermand.app.oauth.OAuthUriPolicy;
import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.auth.AdminAuthMode;

/**
 * Strongly-typed binding of all 54 {@code BRIDGE_*} keys defined in {@code settings/settings-keys.json}.
 * Every nested record segment matches an underscore segment of the environment variable name so Spring Boot relaxed binding maps 1-to-1.
 */
@Validated
@ConfigurationProperties(prefix = "bridge")
public record BridgeProperties(
    @DefaultValue Mcp mcp,
    @DefaultValue Admin admin,
    @DefaultValue Ui ui,
    @DefaultValue Host host,
    @DefaultValue Transfer transfer,
    @DefaultValue Request request,
    @DefaultValue Queue queue,
    @DefaultValue Max max,
    @DefaultValue Config config,
    @DefaultValue Data data,
    @DefaultValue Upload upload,
    @DefaultValue Oidc oidc,
    @DefaultValue Display display,
    @DefaultValue TargetSection target,
    @DefaultValue("") ConfiguredTargetList targets,
    @Name("default") @DefaultValue DefaultTarget defaultTarget,
    @DefaultValue Secret secret,
    @DefaultValue TestSection test,
    @DefaultValue Vault vault,
    @DefaultValue Source source,
    @DefaultValue Viewer viewer,
    @DefaultValue Operator operator,
    @DefaultValue Step step,
    @DefaultValue OAuth oauth
) {

    public static final int MIN_TOKEN_LENGTH = 16;

    private static final Pattern ORIGIN_PATTERN = Pattern.compile("^https://(?:\\[[0-9a-f:]+\\]|[a-z0-9._-]+)(?::[1-9][0-9]{0,4})?$");
    private static final Pattern VAULT_MOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern AGENT_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final int MAX_ORIGIN_BYTES = 4096;

    public BridgeProperties(
        Mcp mcp, Admin admin, Ui ui, Host host, Transfer transfer, Request request, Queue queue, Max max,
        Config config, Data data, Upload upload, Oidc oidc, Display display, TargetSection target,
        ConfiguredTargetList targets, DefaultTarget defaultTarget, Secret secret, TestSection test,
        Vault vault, Source source
    ) {
        this(mcp, admin, ui, host, transfer, request, queue, max, config, data, upload, oidc, display, target,
            targets, defaultTarget, secret, test, vault, source, null, null, null, null);
    }

    @ConstructorBinding
    public BridgeProperties {
        mcp = Objects.requireNonNullElseGet(mcp, () -> new Mcp(39124, null));
        admin = Objects.requireNonNullElseGet(admin, () -> new Admin(39125, null, "", new Admin.Auth("token"), new Admin.Session()));
        viewer = Objects.requireNonNullElseGet(viewer, () -> new Viewer(null));
        operator = Objects.requireNonNullElseGet(operator, () -> new Operator(null));
        step = Objects.requireNonNullElseGet(step, () -> new Step(new Step.Up(new Step.Up.Window(900L))));
        validateDistinctSecrets(mcp, admin, viewer, operator);
        ui = Objects.requireNonNullElseGet(ui, () -> new Ui(false, new Ui.Tool("opermand_"), new Ui.Ticket(null)));
        host = Objects.requireNonNullElseGet(host, () -> new Host(new Host.Key("strict")));
        transfer = Objects.requireNonNullElseGet(transfer, () -> new Transfer(new Transfer.Max(67_108_864L), new Transfer.Budget(536_870_912L)));
        request = Objects.requireNonNullElseGet(request, () -> new Request(100));
        queue = Objects.requireNonNullElseGet(queue, () -> new Queue(null));
        max = Objects.requireNonNullElseGet(max, () -> new Max(null));
        config = Objects.requireNonNullElseGet(config, () -> new Config(null));
        data = Objects.requireNonNullElseGet(data, () -> new Data(null));
        upload = Objects.requireNonNullElseGet(upload, () -> new Upload(new Upload.Source("")));
        oidc = Objects.requireNonNullElseGet(oidc, () -> new Oidc("", new Oidc.Client("", null), new Oidc.Owner("")));
        display = Objects.requireNonNullElseGet(display, () -> new Display(""));
        target = Objects.requireNonNullElseGet(target, () -> new TargetSection(new TargetSection.Display("")));
        targets = Objects.requireNonNullElse(targets, ConfiguredTargetList.EMPTY);
        defaultTarget = Objects.requireNonNullElseGet(defaultTarget, () -> new DefaultTarget(""));
        secret = Objects.requireNonNullElseGet(secret, () -> new Secret(new Secret.Store(null)));
        test = Objects.requireNonNullElseGet(test, () -> new TestSection(new TestSection.Server(new TestSection.Server.Secret(""))));
        vault = Objects.requireNonNullElseGet(vault, () -> new Vault("", "secret", new Vault.Token("")));
        source = Objects.requireNonNullElseGet(source, () -> new Source(""));
        oauth = Objects.requireNonNullElseGet(oauth, OAuth::new);
        validateOAuthConfiguration(oauth, admin);
    }

    /** {@code BRIDGE_MCP_PORT}, {@code BRIDGE_MCP_TOKEN}, {@code BRIDGE_MCP_AGENT_TOKENS}. */
    public record Mcp(@DefaultValue("39124") int port, SecretValue token, @DefaultValue Agent agent) {
        public Mcp(int port, SecretValue token) {
            this(port, token, new Agent(null));
        }

        @ConstructorBinding
        public Mcp {
            validatePort("BRIDGE_MCP_PORT", port);
            validateSecretTokenLength("BRIDGE_MCP_TOKEN", token);
            agent = agent != null ? agent : new Agent(null);
        }

        public Map<String, SecretValue> resolvedAgentTokens() {
            return parseAgentTokens(agent.tokens());
        }

        public record Agent(SecretValue tokens) {
            public Agent {
                parseAgentTokens(tokens);
            }
        }
    }

    /** {@code BRIDGE_ADMIN_PORT}, {@code BRIDGE_ADMIN_TOKEN}, {@code BRIDGE_ADMIN_ORIGIN}, {@code BRIDGE_ADMIN_AUTH_MODE}, {@code BRIDGE_ADMIN_SESSION_*}. */
    public record Admin(@DefaultValue("39125") int port, SecretValue token, @DefaultValue("") String origin, @DefaultValue Auth auth, @DefaultValue Session session, @DefaultValue AdminOAuth oauth) {
        public Admin(int port, SecretValue token, String origin, Auth auth) {
            this(port, token, origin, auth, new Session(), new AdminOAuth());
        }

        public Admin(int port, SecretValue token, String origin, Auth auth, Session session) {
            this(port, token, origin, auth, session, new AdminOAuth());
        }

        @ConstructorBinding
        public Admin {
            validatePort("BRIDGE_ADMIN_PORT", port);
            validateSecretTokenLength("BRIDGE_ADMIN_TOKEN", token);
            origin = origin != null ? origin : "";
            auth = auth != null ? auth : new Auth(AdminAuthMode.WIRE_TOKEN);
            session = session != null ? session : new Session();
            oauth = oauth != null ? oauth : new AdminOAuth();
            if (!origin.isEmpty()) {
                if (origin.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_ORIGIN_BYTES || !ORIGIN_PATTERN.matcher(origin).matches()) {
                    throw new IllegalArgumentException("BRIDGE_ADMIN_ORIGIN must be a valid https origin");
                }
            }
        }

        public record Auth(@DefaultValue(AdminAuthMode.WIRE_TOKEN) String mode) {
            public Auth {
                try {
                    mode = AdminAuthMode.parse(mode).wire();
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException(
                        "BRIDGE_ADMIN_AUTH_MODE must be '" + AdminAuthMode.WIRE_TOKEN + "' or '" + AdminAuthMode.WIRE_OIDC + "'",
                        ex
                    );
                }
            }
        }

        /** {@code BRIDGE_ADMIN_SESSION_IDLE_SECONDS}, {@code BRIDGE_ADMIN_SESSION_MAX_SECONDS}. */
        public record Session(@DefaultValue Idle idle, @DefaultValue Max max) {
            public Session() {
                this(new Idle(1800L), new Max(86_400L));
            }

            @ConstructorBinding
            public Session {
                idle = idle != null ? idle : new Idle(1800L);
                max = max != null ? max : new Max(86_400L);
                if (idle.seconds() > max.seconds()) {
                    throw new IllegalArgumentException("BRIDGE_ADMIN_SESSION_IDLE_SECONDS must not exceed BRIDGE_ADMIN_SESSION_MAX_SECONDS");
                }
            }

            public record Idle(@DefaultValue("1800") long seconds) {
                public Idle {
                    if (seconds < 900L || seconds > 2_592_000L) {
                        throw new IllegalArgumentException("BRIDGE_ADMIN_SESSION_IDLE_SECONDS must be between 900 and 2592000");
                    }
                }
            }

            public record Max(@DefaultValue("86400") long seconds) {
                public Max {
                    if (seconds < 900L || seconds > 2_592_000L) {
                        throw new IllegalArgumentException("BRIDGE_ADMIN_SESSION_MAX_SECONDS must be between 900 and 2592000");
                    }
                }
            }
        }

        /** {@code BRIDGE_ADMIN_OAUTH_ENABLED}, {@code BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL}. */
        public record AdminOAuth(@DefaultValue("false") boolean enabled, @DefaultValue McpResource mcp) {
            public AdminOAuth() {
                this(false, new McpResource());
            }

            @ConstructorBinding
            public AdminOAuth {
                mcp = mcp != null ? mcp : new McpResource();
            }

            public record McpResource(@DefaultValue ResourceUrl resource) {
                public McpResource() {
                    this(new ResourceUrl(""));
                }

                @ConstructorBinding
                public McpResource {
                    resource = resource != null ? resource : new ResourceUrl("");
                }

                public record ResourceUrl(@DefaultValue("") String url) {
                    public ResourceUrl {
                        url = url != null ? url.trim() : "";
                    }
                }
            }
        }
    }

    /** {@code BRIDGE_UI_ENABLED}, {@code BRIDGE_UI_TOOL_PREFIX}, {@code BRIDGE_UI_TICKET_KEY}. */
    public record Ui(@DefaultValue("false") boolean enabled, @DefaultValue Tool tool, @DefaultValue Ticket ticket) {
        public Ui {
            tool = tool != null ? tool : new Tool("opermand_");
            ticket = ticket != null ? ticket : new Ticket(null);
        }

        public record Tool(@DefaultValue("opermand_") String prefix) {
            public Tool {
                prefix = prefix != null ? prefix : "opermand_";
            }
        }

        public record Ticket(SecretValue key) {
        }
    }

    /** {@code BRIDGE_HOST_KEY_MODE}. */
    public record Host(@DefaultValue Key key) {
        public Host {
            key = key != null ? key : new Key("strict");
        }

        public HostKeyMode resolvedMode() {
            return switch (key.mode()) {
                case "strict" -> HostKeyMode.STRICT;
                case "tofu" -> HostKeyMode.TOFU;
                default -> throw new IllegalArgumentException("BRIDGE_HOST_KEY_MODE must be strict or tofu");
            };
        }

        public record Key(@DefaultValue("strict") String mode) {
            public Key {
                mode = (mode == null || mode.isBlank()) ? "strict" : mode.toLowerCase(Locale.ROOT);
                if (!"strict".equals(mode) && !"tofu".equals(mode)) {
                    throw new IllegalArgumentException("BRIDGE_HOST_KEY_MODE must be strict or tofu");
                }
            }
        }
    }

    /** {@code BRIDGE_TRANSFER_MAX_BYTES}, {@code BRIDGE_TRANSFER_BUDGET_BYTES}. */
    public record Transfer(@DefaultValue Max max, @DefaultValue Budget budget) {
        public Transfer {
            max = max != null ? max : new Max(67_108_864L);
            budget = budget != null ? budget : new Budget(536_870_912L);
            if (max.bytes() > budget.bytes()) {
                throw new IllegalArgumentException("BRIDGE_TRANSFER_MAX_BYTES must not exceed BRIDGE_TRANSFER_BUDGET_BYTES");
            }
        }

        public record Max(@DefaultValue("67108864") long bytes) {
            public Max {
                if (bytes <= 0) {
                    throw new IllegalArgumentException("BRIDGE_TRANSFER_MAX_BYTES must be positive");
                }
            }
        }

        public record Budget(@DefaultValue("536870912") long bytes) {
            public Budget {
                if (bytes <= 0) {
                    throw new IllegalArgumentException("BRIDGE_TRANSFER_BUDGET_BYTES must be positive");
                }
            }
        }
    }

    /** {@code BRIDGE_REQUEST_CAPACITY}. */
    public record Request(@DefaultValue("100") int capacity) {
        public Request {
            if (capacity < 1) {
                throw new IllegalArgumentException("BRIDGE_REQUEST_CAPACITY must be at least 1");
            }
        }
    }

    /** {@code BRIDGE_QUEUE_CAPACITY}. */
    public record Queue(Integer capacity) {
        public Queue {
            if (capacity != null && capacity < 1) {
                throw new IllegalArgumentException("BRIDGE_QUEUE_CAPACITY must be at least 1");
            }
        }
    }

    /** {@code BRIDGE_MAX_CONCURRENCY}. */
    public record Max(Integer concurrency) {
        public Max {
            if (concurrency != null && concurrency < 1) {
                throw new IllegalArgumentException("BRIDGE_MAX_CONCURRENCY must be at least 1");
            }
        }
    }

    /** {@code BRIDGE_CONFIG_PATH}. */
    public record Config(Path path) {
    }

    /** {@code BRIDGE_DATA_DIR}. */
    public record Data(Path dir) {
    }

    /** {@code BRIDGE_UPLOAD_SOURCE_HOSTS}. */
    public record Upload(@DefaultValue Source source) {
        public Upload {
            source = source != null ? source : new Source("");
        }

        public record Source(@DefaultValue("") String hosts) {
            public Source {
                hosts = hosts != null ? hosts : "";
            }
        }
    }

    /** {@code BRIDGE_OIDC_ISSUER}, {@code BRIDGE_OIDC_CLIENT_ID}, {@code BRIDGE_OIDC_CLIENT_SECRET}, {@code BRIDGE_OIDC_OWNER_SUBJECT}. */
    public record Oidc(@DefaultValue("") String issuer, @DefaultValue Client client, @DefaultValue Owner owner) {
        public Oidc {
            issuer = issuer != null ? issuer : "";
            client = client != null ? client : new Client("", null);
            owner = owner != null ? owner : new Owner("");
        }

        public record Client(@DefaultValue("") String id, SecretValue secret) {
            public Client {
                id = id != null ? id : "";
            }
        }

        /** Single owner subject only; commas or whitespace are rejected without echoing the configured value. */
        public record Owner(@DefaultValue("") String subject) {
            public Owner {
                subject = subject != null ? subject : "";
                if (!subject.isEmpty()) {
                    for (int i = 0; i < subject.length(); i++) {
                        char c = subject.charAt(i);
                        if (c == ',' || Character.isWhitespace(c)) {
                            throw new IllegalArgumentException("BRIDGE_OIDC_OWNER_SUBJECT must identify a single account without commas or whitespace");
                        }
                    }
                }
            }
        }
    }

    /** {@code BRIDGE_DISPLAY_NAME}. */
    public record Display(@DefaultValue("") String name) {
        public Display {
            name = name != null ? name : "";
        }
    }

    /** {@code BRIDGE_TARGET_DISPLAY_NAME}. */
    public record TargetSection(@DefaultValue Display display) {
        public TargetSection {
            display = display != null ? display : new Display("");
        }

        public record Display(@DefaultValue("") String name) {
            public Display {
                name = name != null ? name : "";
            }
        }
    }

    /** {@code BRIDGE_DEFAULT_TARGET}. */
    public record DefaultTarget(@DefaultValue("") String target) {
        public DefaultTarget {
            target = target != null ? target : "";
        }
    }

    /** {@code BRIDGE_SECRET_STORE_DIR}. */
    public record Secret(@DefaultValue Store store) {
        public Secret {
            store = store != null ? store : new Store(null);
        }

        public record Store(Path dir) {
        }
    }

    /** {@code BRIDGE_TEST_SERVER_SECRET_REF}. */
    public record TestSection(@DefaultValue Server server) {
        public TestSection {
            server = server != null ? server : new Server(new Server.Secret(""));
        }

        public record Server(@DefaultValue Secret secret) {
            public Server {
                secret = secret != null ? secret : new Secret("");
            }

            public record Secret(@DefaultValue("") String ref) {
                public Secret {
                    ref = ref != null ? ref : "";
                }
            }
        }
    }

    /** {@code BRIDGE_VAULT_URL}, {@code BRIDGE_VAULT_MOUNT}, {@code BRIDGE_VAULT_TOKEN_REF}. */
    public record Vault(@DefaultValue("") String url, @DefaultValue("secret") String mount, @DefaultValue Token token) {
        public Vault {
            url = url != null ? url.trim() : "";
            if (!url.isEmpty()) {
                validateHttpsUrl("BRIDGE_VAULT_URL", url);
            }
            String trimmedMount = mount != null ? trimSlashes(mount.trim()) : "";
            mount = trimmedMount.isEmpty() ? "secret" : trimmedMount;
            if (!VAULT_MOUNT_PATTERN.matcher(mount).matches()) {
                throw new IllegalArgumentException("BRIDGE_VAULT_MOUNT must be a single flat mount segment");
            }
            token = token != null ? token : new Token("");
        }

        public record Token(@DefaultValue("") String ref) {
            public Token {
                ref = ref != null ? ref : "";
            }
        }
    }

    /** {@code BRIDGE_SOURCE_URL} (AGPL §13 corresponding source URL; https only when specified). */
    public record Source(@DefaultValue("") String url) {
        public Source {
            url = url != null ? url : "";
            if (!url.isEmpty() && !url.startsWith("https://")) {
                throw new IllegalArgumentException("BRIDGE_SOURCE_URL must use https:// when specified");
            }
        }
    }

    /** {@code BRIDGE_VIEWER_TOKEN}. */
    public record Viewer(SecretValue token) {
        public Viewer {
            validateSecretTokenLength("BRIDGE_VIEWER_TOKEN", token);
        }
    }

    /** {@code BRIDGE_OPERATOR_TOKEN}. */
    public record Operator(SecretValue token) {
        public Operator {
            validateSecretTokenLength("BRIDGE_OPERATOR_TOKEN", token);
        }
    }

    /** {@code BRIDGE_STEP_UP_WINDOW_SECONDS}. */
    public record Step(@DefaultValue Up up) {
        public Step {
            up = up != null ? up : new Up(new Up.Window(900L));
        }

        public record Up(@DefaultValue Window window) {
            public Up {
                window = window != null ? window : new Window(900L);
            }

            public record Window(@DefaultValue("900") long seconds) {
                public Window {
                    if (seconds < 0 || seconds > 86_400L) {
                        throw new IllegalArgumentException("BRIDGE_STEP_UP_WINDOW_SECONDS must be between 0 and 86400");
                    }
                }
            }
        }
    }

    private static void validateDistinctSecrets(Mcp mcp, Admin admin, Viewer viewer, Operator operator) {
        List<SecretValue> seen = new ArrayList<>();
        recordCandidate(seen, mcp.token());
        recordCandidate(seen, admin.token());
        recordCandidate(seen, viewer.token());
        recordCandidate(seen, operator.token());
        for (SecretValue agentToken : mcp.resolvedAgentTokens().values()) {
            recordCandidate(seen, agentToken);
        }
    }

    private static void recordCandidate(List<SecretValue> seen, SecretValue candidate) {
        if (candidate == null) {
            return;
        }
        for (SecretValue existing : seen) {
            if (secretEquals(existing, candidate)) {
                throw new IllegalArgumentException("Configured bearer tokens must be distinct");
            }
        }
        seen.add(candidate);
    }

    private static Map<String, SecretValue> parseAgentTokens(SecretValue raw) {
        if (raw == null) {
            return Map.of();
        }
        char[] chars = raw.reveal();
        try {
            String value = new String(chars).trim();
            if (value.isEmpty()) {
                return Map.of();
            }
            Map<String, SecretValue> out = new LinkedHashMap<>();
            for (String entry : value.split(",", -1)) {
                String trimmed = entry.trim();
                int eq = trimmed.indexOf('=');
                if (eq <= 0 || eq >= trimmed.length() - 1) {
                    throw new IllegalArgumentException("BRIDGE_MCP_AGENT_TOKENS entries must use agentId=token syntax");
                }
                String agentId = trimmed.substring(0, eq).trim();
                String tokenText = trimmed.substring(eq + 1).trim();
                if (!AGENT_ID_PATTERN.matcher(agentId).matches() || "owner".equalsIgnoreCase(agentId)) {
                    throw new IllegalArgumentException("Invalid agentId in BRIDGE_MCP_AGENT_TOKENS: " + agentId);
                }
                if (tokenText.length() < MIN_TOKEN_LENGTH) {
                    throw new IllegalArgumentException("Each token in BRIDGE_MCP_AGENT_TOKENS must be at least " + MIN_TOKEN_LENGTH + " characters");
                }
                SecretValue secret = SecretValue.of(tokenText);
                if (out.putIfAbsent(agentId, secret) != null) {
                    throw new IllegalArgumentException("Duplicate agentId in BRIDGE_MCP_AGENT_TOKENS: " + agentId);
                }
            }
            return Map.copyOf(out);
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    private static void validatePort(String key, int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(key + " must be between 1 and 65535");
        }
    }

    private static void validateSecretTokenLength(String key, SecretValue token) {
        if (token != null && token.length() < MIN_TOKEN_LENGTH) {
            throw new IllegalArgumentException(key + " must be at least " + MIN_TOKEN_LENGTH + " characters");
        }
    }

    private static void validateHttpsUrl(String key, String rawUrl) {
        URI uri;
        try {
            uri = URI.create(rawUrl);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(key + " must be a valid https:// URL", ex);
        }
        if (uri.getScheme() == null || !"https".equalsIgnoreCase(uri.getScheme())
            || uri.getHost() == null || uri.getHost().isBlank()
            || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException(key + " must be a valid https:// URL");
        }
    }

    private static String trimSlashes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '/') {
            start++;
        }
        while (end > start && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean secretEquals(SecretValue first, SecretValue second) {
        char[] c1 = first.reveal();
        char[] c2 = second.reveal();
        try {
            byte[] b1 = encodeUtf8(c1);
            byte[] b2 = encodeUtf8(c2);
            try {
                return MessageDigest.isEqual(b1, b2);
            } finally {
                Arrays.fill(b1, (byte) 0);
                Arrays.fill(b2, (byte) 0);
            }
        } finally {
            Arrays.fill(c1, '\0');
            Arrays.fill(c2, '\0');
        }
    }

    private static byte[] encodeUtf8(char[] chars) {
        ByteBuffer buf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }

    /**
     * OAuth 2.1 server configuration ({@code BRIDGE_OAUTH_*}).
     */
    public record OAuth(
        @DefaultValue("false") boolean enabled,
        @Name("public") @DefaultValue UrlHolder publicUrl,
        @DefaultValue UrlHolder authorization,
        @DefaultValue KeyDir key,
        @DefaultValue TokenTtl access,
        @DefaultValue RefreshTtl refresh,
        @DefaultValue AuthCode auth,
        @DefaultValue Handoff handoff,
        @DefaultValue Dcr dcr,
        @DefaultValue Prune prune,
        @DefaultValue("false") boolean paused,
        @DefaultValue Force force
    ) {
        public OAuth() {
            this(false, new UrlHolder(""), new UrlHolder(""), new KeyDir(null),
                new TokenTtl(), new RefreshTtl(), new AuthCode(), new Handoff(), new Dcr(), new Prune(), false, new Force(false));
        }

        /** Compatibility constructor without {@code BRIDGE_OAUTH_PAUSED} and {@code BRIDGE_OAUTH_FORCE_OFF}. */
        public OAuth(
            boolean enabled, UrlHolder publicUrl, UrlHolder authorization, KeyDir key, TokenTtl access, RefreshTtl refresh,
            AuthCode auth, Handoff handoff, Dcr dcr, Prune prune
        ) {
            this(enabled, publicUrl, authorization, key, access, refresh, auth, handoff, dcr, prune, false, new Force(false));
        }

        @ConstructorBinding
        public OAuth {
            publicUrl = publicUrl != null ? publicUrl : new UrlHolder("");
            authorization = authorization != null ? authorization : new UrlHolder("");
            key = key != null ? key : new KeyDir(null);
            access = access != null ? access : new TokenTtl();
            refresh = refresh != null ? refresh : new RefreshTtl();
            auth = auth != null ? auth : new AuthCode();
            handoff = handoff != null ? handoff : new Handoff();
            dcr = dcr != null ? dcr : new Dcr();
            prune = prune != null ? prune : new Prune();
            force = force != null ? force : new Force(false);
        }

        /** {@code BRIDGE_OAUTH_FORCE_OFF}: terminal-only switch that starts OAuth OFF and blocks ON/PAUSED. */
        public record Force(@DefaultValue("false") boolean off) {
        }

        public record UrlHolder(@DefaultValue("") String url) {
            public UrlHolder {
                url = url != null ? url.trim() : "";
            }
        }

        public record KeyDir(Path directory) {
        }

        public record TtlSeconds(@DefaultValue("900") long seconds) {
        }

        public record TokenTtl(@DefaultValue AccessToken token) {
            public TokenTtl() {
                this(new AccessToken(new TtlSeconds(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS)));
            }

            @ConstructorBinding
            public TokenTtl {
                token = token != null ? token : new AccessToken(new TtlSeconds(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS));
            }

            public record AccessToken(@DefaultValue TtlSeconds ttl) {
                public AccessToken {
                    ttl = ttl != null ? ttl : new TtlSeconds(OAuthRuntimePolicy.DEFAULT_ACCESS_TOKEN_TTL_SECONDS);
                }
            }
        }

        public record RefreshTtl(@DefaultValue RefreshToken token) {
            public RefreshTtl() {
                this(new RefreshToken(new RefreshTtlSeconds(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS)));
            }

            @ConstructorBinding
            public RefreshTtl {
                token = token != null ? token : new RefreshToken(new RefreshTtlSeconds(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS));
            }

            public record RefreshToken(@DefaultValue RefreshTtlSeconds ttl) {
                public RefreshToken {
                    ttl = ttl != null ? ttl : new RefreshTtlSeconds(OAuthRuntimePolicy.DEFAULT_REFRESH_TOKEN_TTL_SECONDS);
                }
            }

            public record RefreshTtlSeconds(@DefaultValue("2592000") long seconds) {
            }
        }

        public record AuthCode(@DefaultValue CodeTtl code) {
            public AuthCode() {
                this(new CodeTtl(new CodeTtlSeconds(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS)));
            }

            @ConstructorBinding
            public AuthCode {
                code = code != null ? code : new CodeTtl(new CodeTtlSeconds(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS));
            }

            public record CodeTtl(@DefaultValue CodeTtlSeconds ttl) {
                public CodeTtl {
                    ttl = ttl != null ? ttl : new CodeTtlSeconds(OAuthRuntimePolicy.DEFAULT_AUTH_CODE_TTL_SECONDS);
                }
            }

            public record CodeTtlSeconds(@DefaultValue("120") long seconds) {
            }
        }

        public record Handoff(@DefaultValue HandoffTtlSeconds ttl) {
            public Handoff() {
                this(new HandoffTtlSeconds(OAuthRuntimePolicy.DEFAULT_HANDOFF_TTL_SECONDS));
            }

            @ConstructorBinding
            public Handoff {
                ttl = ttl != null ? ttl : new HandoffTtlSeconds(OAuthRuntimePolicy.DEFAULT_HANDOFF_TTL_SECONDS);
            }

            public record HandoffTtlSeconds(@DefaultValue("300") long seconds) {
            }
        }

        /** {@code BRIDGE_OAUTH_DCR_ENABLED}, {@code BRIDGE_OAUTH_DCR_MAX_CLIENTS}, {@code BRIDGE_OAUTH_DCR_REDIRECT_HOSTS}. */
        public record Dcr(@DefaultValue("false") boolean enabled, @DefaultValue MaxClients max, @DefaultValue Redirect redirect) {
            public Dcr() {
                this(false, new MaxClients(OAuthRuntimePolicy.DEFAULT_DCR_MAX_CLIENTS), new Redirect(""));
            }

            public Dcr(boolean enabled, MaxClients max) {
                this(enabled, max, new Redirect(""));
            }

            @ConstructorBinding
            public Dcr {
                max = max != null ? max : new MaxClients(OAuthRuntimePolicy.DEFAULT_DCR_MAX_CLIENTS);
                redirect = redirect != null ? redirect : new Redirect("");
            }

            public record Redirect(@DefaultValue("") String hosts) {
                public Redirect {
                    hosts = hosts != null ? hosts.trim() : "";
                }
            }

            public record MaxClients(@DefaultValue("100") int clients) {
            }
        }

        public record Prune(@DefaultValue RetentionSeconds retention) {
            public Prune() {
                this(new RetentionSeconds(OAuthRuntimePolicy.DEFAULT_PRUNE_RETENTION_SECONDS));
            }

            @ConstructorBinding
            public Prune {
                retention = retention != null ? retention : new RetentionSeconds(OAuthRuntimePolicy.DEFAULT_PRUNE_RETENTION_SECONDS);
            }

            public record RetentionSeconds(@DefaultValue("604800") long seconds) {
            }
        }

        public OAuthRuntimePolicy toRuntimePolicy() {
            return new OAuthRuntimePolicy(
                java.time.Duration.ofSeconds(access.token().ttl().seconds()),
                java.time.Duration.ofSeconds(refresh.token().ttl().seconds()),
                java.time.Duration.ofSeconds(auth.code().ttl().seconds()),
                java.time.Duration.ofSeconds(handoff.ttl().seconds()),
                dcr.enabled(),
                dcr.max().clients(),
                java.time.Duration.ofSeconds(prune.retention().seconds()),
                OAuthRuntimePolicy.parseHostList(dcr.redirect().hosts())
            );
        }
    }

    private static void validateOAuthConfiguration(OAuth oauth, Admin admin) {
        // Always validate runtime policy bounds and access <= refresh invariant.
        oauth.toRuntimePolicy();
        if (oauth.force().off()) {
            // BRIDGE_OAUTH_FORCE_OFF starts OAuth OFF whatever was stored, so stored switches are not checked.
            return;
        }
        OAuthUriPolicy.validateConfiguredUrls(
            oauth.publicUrl().url(),
            oauth.authorization().url(),
            admin.oauth().mcp().resource().url(),
            oauth.enabled(),
            admin.oauth().enabled()
        );
    }
}
