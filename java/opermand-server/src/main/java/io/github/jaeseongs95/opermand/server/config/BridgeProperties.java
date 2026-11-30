package io.github.jaeseongs95.opermand.server.config;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;
import org.springframework.validation.annotation.Validated;

import io.github.jaeseongs95.opermand.app.remote.HostKeyMode;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Strongly-typed binding of all 32 {@code BRIDGE_*} keys defined in {@code settings/settings-keys.json} (stage 4 design A.1, S4-ST-01..06).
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
    @DefaultValue Source source
) {

    public static final int MIN_TOKEN_LENGTH = 16;

    private static final Pattern ORIGIN_PATTERN = Pattern.compile("^https://(?:\\[[0-9a-f:]+\\]|[a-z0-9._-]+)(?::[1-9][0-9]{0,4})?$");
    private static final Pattern VAULT_MOUNT_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final int MAX_ORIGIN_BYTES = 4096;

    public BridgeProperties {
        mcp = mcp != null ? mcp : new Mcp(39124, null);
        admin = admin != null ? admin : new Admin(39125, null, "", new Admin.Auth("token"));
        if (mcp.token() != null && admin.token() != null && secretEquals(mcp.token(), admin.token())) {
            throw new IllegalArgumentException("BRIDGE_MCP_TOKEN and BRIDGE_ADMIN_TOKEN must be distinct");
        }
        ui = ui != null ? ui : new Ui(false, new Ui.Tool("opermand_"), new Ui.Ticket(null));
        host = host != null ? host : new Host(new Host.Key("tofu"));
        transfer = transfer != null ? transfer : new Transfer(new Transfer.Max(67_108_864L), new Transfer.Budget(536_870_912L));
        request = request != null ? request : new Request(100);
        queue = queue != null ? queue : new Queue(null);
        max = max != null ? max : new Max(null);
        config = config != null ? config : new Config(null);
        data = data != null ? data : new Data(null);
        upload = upload != null ? upload : new Upload(new Upload.Source(""));
        oidc = oidc != null ? oidc : new Oidc("", new Oidc.Client("", null), new Oidc.Owner(""));
        display = display != null ? display : new Display("");
        target = target != null ? target : new TargetSection(new TargetSection.Display(""));
        targets = targets != null ? targets : ConfiguredTargetList.EMPTY;
        defaultTarget = defaultTarget != null ? defaultTarget : new DefaultTarget("");
        secret = secret != null ? secret : new Secret(new Secret.Store(null));
        test = test != null ? test : new TestSection(new TestSection.Server(new TestSection.Server.Secret("")));
        vault = vault != null ? vault : new Vault("", "secret", new Vault.Token(""));
        source = source != null ? source : new Source("");
    }

    /** {@code BRIDGE_MCP_PORT}, {@code BRIDGE_MCP_TOKEN}. */
    public record Mcp(@DefaultValue("39124") int port, SecretValue token) {
        public Mcp {
            validatePort("BRIDGE_MCP_PORT", port);
            validateSecretTokenLength("BRIDGE_MCP_TOKEN", token);
        }
    }

    /** {@code BRIDGE_ADMIN_PORT}, {@code BRIDGE_ADMIN_TOKEN}, {@code BRIDGE_ADMIN_ORIGIN}, {@code BRIDGE_ADMIN_AUTH_MODE}. */
    public record Admin(@DefaultValue("39125") int port, SecretValue token, @DefaultValue("") String origin, @DefaultValue Auth auth) {
        public Admin {
            validatePort("BRIDGE_ADMIN_PORT", port);
            validateSecretTokenLength("BRIDGE_ADMIN_TOKEN", token);
            origin = origin != null ? origin : "";
            auth = auth != null ? auth : new Auth("token");
            if (!origin.isEmpty()) {
                if (origin.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_ORIGIN_BYTES || !ORIGIN_PATTERN.matcher(origin).matches()) {
                    throw new IllegalArgumentException("BRIDGE_ADMIN_ORIGIN must be a valid https origin");
                }
            }
        }

        public record Auth(@DefaultValue("token") String mode) {
            public Auth {
                mode = (mode == null || mode.isBlank()) ? "token" : mode.toLowerCase(Locale.ROOT);
                if (!"token".equals(mode) && !"oidc".equals(mode)) {
                    throw new IllegalArgumentException("BRIDGE_ADMIN_AUTH_MODE must be 'token' or 'oidc'");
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
            key = key != null ? key : new Key("tofu");
        }

        public HostKeyMode resolvedMode() {
            return switch (key.mode()) {
                case "tofu" -> HostKeyMode.TOFU;
                case "strict" -> HostKeyMode.STRICT;
                case "insecure" -> HostKeyMode.INSECURE;
                default -> throw new IllegalArgumentException("BRIDGE_HOST_KEY_MODE must be tofu, strict, or insecure");
            };
        }

        public record Key(@DefaultValue("tofu") String mode) {
            public Key {
                mode = (mode == null || mode.isBlank()) ? "tofu" : mode.toLowerCase(Locale.ROOT);
                if (!"tofu".equals(mode) && !"strict".equals(mode) && !"insecure".equals(mode)) {
                    throw new IllegalArgumentException("BRIDGE_HOST_KEY_MODE must be tofu, strict, or insecure");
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

        /** Single owner subject only; commas or whitespace are rejected without echoing the configured value (S4-ST-03). */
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
}
