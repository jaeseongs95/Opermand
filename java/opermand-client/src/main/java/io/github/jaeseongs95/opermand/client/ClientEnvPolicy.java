package io.github.jaeseongs95.opermand.client;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Single source of truth for client child-process environment scrubbing and token environment
 * variable validation across CLI, route configuration, resident daemon, and process runner paths.
 */
public final class ClientEnvPolicy {

    private static final ClientEnvPolicy DEFAULT = new ClientEnvPolicy();
    private static final Pattern SAFE_ENV_NAME = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Pattern PRESERVED_ENV_NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{1,63}$");

    /**
     * Exact Antigravity host environment keys permitted solely on the trusted internal
     * {@code CompletionWaker} wake invocation ({@link #scrubEnvironmentForAntigravityWake(Map)}).
     * Untrusted {@code preserveEnvKeys} and {@code tokenEnv} checks still block all {@code ANTIGRAVITY_*} keys.
     */
    public static final Set<String> ANTIGRAVITY_WAKE_ENV_KEYS = Set.of(
        "ANTIGRAVITY_LS_ADDRESS",
        "ANTIGRAVITY_CSRF_TOKEN",
        "ANTIGRAVITY_PROJECT_ID",
        "ANTIGRAVITY_AGENTAPI_EXE"
    );

    /**
     * Minimal OS and non-secret runtime environment allowlist preserved by default for child processes.
     * Everything outside this exact allowlist is stripped unless explicitly requested via
     * {@code preserveEnvKeys} and permitted by the strict allowlist.
     */
    private static final Set<String> ALLOWED_BASE_ENV_KEYS = Set.of(
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "SYSTEMROOT",
        "WINDIR",
        "SYSTEMDRIVE",
        "TEMP",
        "TMP",
        "TMPDIR",
        "LOCALAPPDATA",
        "APPDATA",
        "PROGRAMDATA",
        "PROGRAMFILES",
        "PROGRAMFILES(X86)",
        "COMMONPROGRAMFILES",
        "NUMBER_OF_PROCESSORS",
        "PROCESSOR_ARCHITECTURE",
        "OS",
        "COMPUTERNAME",
        "USERNAME",
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "DBUS_SESSION_BUS_ADDRESS",
        "LANG",
        "LC_ALL",
        "LC_CTYPE",
        "LC_MESSAGES",
        "LC_COLLATE",
        "LC_MONETARY",
        "LC_NUMERIC",
        "LC_TIME",
        "LC_PAPER",
        "LC_NAME",
        "LC_ADDRESS",
        "LC_TELEPHONE",
        "LC_MEASUREMENT",
        "LC_IDENTIFICATION",
        "XDG_RUNTIME_DIR",
        "XDG_STATE_HOME",
        "TZ",
        "TERM",
        "OPERMAND_STATE_DIR",
        "OPERMAND_CLIENT_INBOX",
        "OPERMAND_WATCH_CONFIG",
        "OPERMAND_CLIENT_JAR",
        "OPERMAND_CLOUDFLARED",
        "PORTAL_CLOUDFLARED",
        "BRIDGE_ORIGIN",
        "CF_ACCESS_CLIENT_ID"
    );

    /**
     * Non-token environment variables that may be explicitly requested via {@code preserveEnvKeys}
     * (never permitted as bearer {@code --token-env} / route {@code tokenEnv} sources).
     */
    private static final Set<String> ALLOWED_PRESERVED_NON_TOKEN_ENV_KEYS = Set.of(
        "CF_ACCESS_CLIENT_ID",
        "CF_ACCESS_CLIENT_SECRET"
    );

    /**
     * Exact canonical bearer token environment variable names permitted across {@code tokenEnv}
     * and {@code preserveEnvKeys}.
     */
    private static final Set<String> ALLOWED_EXACT_TOKEN_ENV_KEYS = Set.of(
        "OPERMAND_TOKEN",
        "BRIDGE_TOKEN",
        "OPERMAND_DEVICE_TOKEN",
        "BRIDGE_DEVICE_TOKEN",
        "OPERMAND_ROUTE_TOKEN",
        "BRIDGE_ROUTE_TOKEN"
    );

    /**
     * Narrow dedicated route/device token environment variable namespaces permitted under
     * {@code OPERMAND_} or {@code BRIDGE_} only (rejecting arbitrary third-party {@code *_AUTH_TOKEN},
     * {@code *_ROUTE_TOKEN}, {@code *_DEVICE_TOKEN}, and generic {@code OPERMAND_*_TOKEN} names).
     */
    private static final List<Pattern> ALLOWED_SCOPED_TOKEN_ENV_PATTERNS = List.of(
        Pattern.compile("^(?:OPERMAND|BRIDGE)_[A-Z0-9]+(?:_[A-Z0-9]+)*_(?:DEVICE|ROUTE)_TOKEN$"),
        Pattern.compile("^(?:OPERMAND|BRIDGE)_ROUTE_[A-Z0-9]+(?:_[A-Z0-9]+)*_TOKEN$")
    );

    /**
     * Segment-level defense-in-depth denylist rejecting privileged, internal, credential, database,
     * cloud, runtime-injection, and proxy words inside scoped {@code OPERMAND_}/{@code BRIDGE_}
     * route or device token names.
     */
    private static final Set<String> FORBIDDEN_TOKEN_SEGMENTS = Set.of(
        "ADMIN", "OPERATOR", "VIEWER", "OWNER", "SUPERUSER", "SUDO", "SERVICE", "AGENT",
        "DEPLOY", "TUNNEL", "SERVER", "DAEMON", "EXEC", "BYPASS", "CONTROL", "RELAY",
        "HOST", "AUTHZ", "IDENTITY", "BILLING", "TENANT", "WORKSPACE", "ORG",
        "MCP", "CSRF", "OAUTH", "OIDC", "UI", "VAULT",
        "SECRET", "SIGNING", "TLS", "SSL", "WAKE", "CONFIG", "DATA", "BACKUP", "MASTER",
        "DB", "DATABASE", "JDBC", "MYSQL", "POSTGRES", "PG", "REDIS", "MONGO", "MONGODB",
        "KEYSTORE", "PRIVATE", "COOKIE", "JWT", "API", "CLIENT", "SESSION", "ROOT",
        "INTERNAL", "SYSTEM", "ACCESS", "BEARER", "REFRESH", "PASSWORD", "PASS", "PASSWD",
        "KEY", "CREDENTIAL", "CREDENTIALS", "ORIGIN", "PROXY", "HTTP", "HTTPS", "FTP",
        "SOCKS", "SSH", "GIT", "LD", "DYLD", "GLIBC", "MALLOC", "PYTHON", "PERL", "RUBY",
        "NODE", "JAVA", "JDK", "JVM", "DOTNET", "GRADLE", "MAVEN", "CARGO", "RUSTC",
        "PROMPT", "SHELL", "BASH", "ZSH", "KSH", "PS", "POWERSHELL", "COMSPEC", "PATHEXT",
        "CLOUDFLARE", "CF", "AWS", "AZURE", "GCP", "GOOGLE", "GCLOUD", "GITHUB", "GH",
        "GITLAB", "GL", "BITBUCKET", "OPENAI", "ANTHROPIC", "GEMINI", "CLAUDE", "CODEX",
        "ANTIGRAVITY", "CURSOR", "NPM", "PYPI", "DOCKER", "K8S", "KUBERNETES", "KUBE",
        "TERRAFORM", "TF", "CONSUL", "NOMAD", "STRIPE", "SLACK", "DISCORD", "TELEGRAM",
        "SENTRY", "DATADOG"
    );

    /**
     * Defense-in-depth list of interpreter, loader, TLS, shell, proxy, origin, and privileged server
     * secret variables that are unconditionally removed even if also matched by another rule.
     */
    private static final Set<String> FORBIDDEN_PRESERVED_ENV_KEYS = Set.of(
        "BRIDGE_ADMIN_TOKEN",
        "BRIDGE_OPERATOR_TOKEN",
        "BRIDGE_VIEWER_TOKEN",
        "BRIDGE_MCP_TOKEN",
        "BRIDGE_MCP_AGENT_TOKENS",
        "BRIDGE_UI_TICKET_KEY",
        "BRIDGE_OIDC_CLIENT_SECRET",
        "BRIDGE_OIDC_OWNER_SUBJECT",
        "BRIDGE_VAULT_TOKEN_REF",
        "BRIDGE_SIGNING_KEY",
        "BRIDGE_DATA_DIR",
        "BRIDGE_CONFIG_PATH",
        "BRIDGE_CLIENT_SECRET",
        "OPERMAND_SECRET_ENV_FILE",
        "OPERMAND_ENV_FILE",
        "OPERMAND_WAKE_EXECUTABLE",
        "OPERMAND_ADMIN_TOKEN",
        "OPERMAND_OPERATOR_TOKEN",
        "OPERMAND_VIEWER_TOKEN",
        "OPERMAND_MCP_TOKEN",
        "OPERMAND_UI_TICKET_KEY",
        "OPERMAND_CLIENT_SECRET",
        "OPERMAND_ORIGIN",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "FTP_PROXY",
        "CODEX_MANAGED_PACKAGE_ROOT",
        "NODE_OPTIONS",
        "NODE_PATH",
        "NODE_EXTRA_CA_CERTS",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "JAVA_OPTS",
        "JAVA_HOME",
        "JRE_HOME",
        "IBM_JAVA_OPTIONS",
        "CLASSPATH",
        "MALLOC_CONF",
        "MALLOC_CHECK_",
        "MALLOC_PERTURB_",
        "GRADLE_OPTS",
        "MAVEN_OPTS",
        "SBT_OPTS",
        "ANT_OPTS",
        "GOFLAGS",
        "GOPATH",
        "GOROOT",
        "GOMODCACHE",
        "RUSTFLAGS",
        "CARGO_HOME",
        "CARGO_BUILD_RUSTFLAGS",
        "AWKPATH",
        "EXECIGNORE",
        "PATH_LOCALE",
        "LOCPATH",
        "NLSPATH",
        "TZDIR",
        "DOTNET_STARTUP_HOOKS",
        "DOTNET_ADDITIONAL_DEPS",
        "ELECTRON_RUN_AS_NODE",
        "GCONV_PATH",
        "GLIBC_TUNABLES",
        "HOSTALIASES",
        "LOCALDOMAIN",
        "RES_OPTIONS",
        "GIT_SSH_COMMAND",
        "GIT_EXEC_PATH",
        "GIT_TEMPLATE_DIR",
        "GIT_PROXY_COMMAND",
        "GIT_ASKPASS",
        "SSH_ASKPASS",
        "SUDO_ASKPASS",
        "COMSPEC",
        "PATHEXT",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "CURL_CA_BUNDLE",
        "REQUESTS_CA_BUNDLE",
        "SSLKEYLOGFILE",
        "NETRC",
        "WGETRC",
        "CURL_HOME",
        "INPUTRC",
        "SHINIT",
        "VIMINIT",
        "EXINIT",
        "LESSOPEN",
        "LESSCLOSE",
        "PAGER",
        "MANPAGER",
        "EDITOR",
        "VISUAL",
        "BROWSER",
        "KUBECONFIG",
        "CC",
        "CXX",
        "CFLAGS",
        "CXXFLAGS",
        "CPPFLAGS",
        "LDFLAGS",
        "MAKEFLAGS",
        "PROMPT",
        "PS1",
        "PS2",
        "PS3",
        "PSMODULEPATH",
        "PSMODULEANALYSISCACHEPATH",
        "POWERSHELL_UPDATECHECK",
        "DATABASE_URL",
        "DB_PASSWORD",
        "DB_PASS",
        "PGPASSWORD",
        "PGHOST",
        "PGUSER",
        "MYSQL_PWD",
        "REDIS_URL",
        "REDIS_PASSWORD",
        "MONGO_URI",
        "MONGODB_URI",
        "JWT_SECRET",
        "SESSION_SECRET",
        "PRIVATE_KEY",
        "SSH_PRIVATE_KEY",
        "BASH_ENV",
        "ENV",
        "PROMPT_COMMAND",
        "SHELLOPTS",
        "BASHOPTS",
        "PS4",
        "IFS",
        "CDPATH",
        "GLOBIGNORE",
        "ZDOTDIR",
        "FPATH"
    );

    private static final List<String> FORBIDDEN_PRESERVED_ENV_PREFIXES = List.of(
        "LD_",
        "DYLD_",
        "MALLOC_",
        "JEMALLOC_",
        "OPENSSL_",
        "NSS_",
        "KRB5_",
        "OPENSSH_",
        "PKCS11_",
        "PERL",
        "PYTHON",
        "RUBY",
        "LUA_",
        "GEM_",
        "BUNDLE_",
        "PIP_",
        "UV_",
        "NPM_CONFIG_",
        "NODE_",
        "RUSTC_",
        "CARGO_",
        "GRADLE_",
        "MAVEN_",
        "SBT_",
        "ANT_",
        "DOTNET_",
        "CORECLR_",
        "CLR_",
        "MONO_",
        "COMPLUS_",
        "JDK_",
        "JVM_",
        "SPRING_",
        "LOG4J_",
        "LOGBACK_",
        "ASAN_",
        "UBSAN_",
        "MSAN_",
        "TSAN_",
        "LSAN_",
        "VALGRIND_",
        "LLVM_",
        "CMAKE_",
        "GIT_",
        "SSH_",
        "GPG_",
        "GNUPG",
        "BASH_FUNC_",
        "BASH_",
        "ZSH_",
        "KSH_",
        "POWERSHELL_",
        "PSMODULE",
        "ANTIGRAVITY_",
        "CODEX_",
        "CLAUDE_",
        "CLAUDECODE",
        "CURSOR_",
        "WINDSURF_",
        "OPENCODE_",
        "GEMINI_",
        "AIDER_",
        "BRIDGE_ADMIN_",
        "BRIDGE_OPERATOR_",
        "BRIDGE_VIEWER_",
        "BRIDGE_MCP_",
        "BRIDGE_OAUTH_",
        "BRIDGE_OIDC_",
        "BRIDGE_UI_",
        "BRIDGE_VAULT_",
        "BRIDGE_SECRET_",
        "BRIDGE_SIGNING_",
        "BRIDGE_TLS_",
        "BRIDGE_SSL_",
        "BRIDGE_CONFIG_",
        "BRIDGE_DATA_",
        "BRIDGE_BACKUP_",
        "BRIDGE_MASTER_",
        "BRIDGE_PRIVATE_",
        "BRIDGE_CSRF_",
        "BRIDGE_COOKIE_",
        "BRIDGE_JWT_",
        "BRIDGE_API_",
        "BRIDGE_SESSION_",
        "BRIDGE_DB_",
        "BRIDGE_KEYSTORE_",
        "OPERMAND_ADMIN_",
        "OPERMAND_OPERATOR_",
        "OPERMAND_VIEWER_",
        "OPERMAND_MCP_",
        "OPERMAND_OAUTH_",
        "OPERMAND_OIDC_",
        "OPERMAND_UI_",
        "OPERMAND_VAULT_",
        "OPERMAND_SECRET_",
        "OPERMAND_SIGNING_",
        "OPERMAND_TLS_",
        "OPERMAND_SSL_",
        "OPERMAND_WAKE_",
        "OPERMAND_CONFIG_",
        "OPERMAND_DATA_",
        "OPERMAND_BACKUP_",
        "OPERMAND_MASTER_",
        "OPERMAND_PRIVATE_",
        "OPERMAND_CSRF_",
        "OPERMAND_COOKIE_",
        "OPERMAND_JWT_",
        "OPERMAND_API_",
        "OPERMAND_SESSION_",
        "OPERMAND_DB_",
        "OPERMAND_KEYSTORE_",
        "JDBC_",
        "DATABASE_",
        "DB_",
        "MYSQL_",
        "POSTGRES_",
        "PG",
        "REDIS_",
        "MONGO_",
        "FTP_",
        "AWS_",
        "AZURE_",
        "GCP_",
        "GOOGLE_",
        "GCLOUD_",
        "CLOUDFLARE_",
        "CF_API_",
        "DIGITALOCEAN_",
        "HCLOUD_",
        "LINODE_",
        "VULTR_",
        "VERCEL_",
        "NETLIFY_",
        "RAILWAY_",
        "HEROKU_",
        "RENDER_",
        "GITHUB_",
        "GH_",
        "GITLAB_",
        "GL_",
        "BITBUCKET_",
        "OPENAI_",
        "ANTHROPIC_",
        "MISTRAL_",
        "COHERE_",
        "GROQ_",
        "DEEPSEEK_",
        "OPENROUTER_",
        "REPLICATE_",
        "HF_",
        "HUGGINGFACE_",
        "NPM_",
        "PYPI_",
        "TWINE_",
        "NUGET_",
        "DOCKER_",
        "KUBERNETES_",
        "VAULT_",
        "CONSUL_",
        "NOMAD_",
        "TERRAFORM_",
        "TF_VAR_",
        "STRIPE_",
        "TWILIO_",
        "SENDGRID_",
        "RESEND_",
        "SLACK_",
        "DISCORD_",
        "TELEGRAM_",
        "SENTRY_",
        "DATADOG_",
        "DD_",
        "NEW_RELIC_"
    );

    /**
     * Non-token OS, shell, proxy, and service-header environment variables that must never be
     * referenced via {@code --token-env} or route {@code tokenEnv}.
     */
    private static final Set<String> FORBIDDEN_TOKEN_ONLY_ENV_KEYS = Set.of(
        "SHELL",
        "PWD",
        "OLDPWD",
        "HOSTNAME",
        "LANGUAGE",
        "COLORTERM",
        "NO_COLOR",
        "OPERMAND_ORIGIN",
        "CF_ACCESS_CLIENT_SECRET",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "FTP_PROXY"
    );

    private static final List<String> FORBIDDEN_TOKEN_ONLY_ENV_PREFIXES = List.of(
        "DBUS_",
        "SSH_"
    );

    private ClientEnvPolicy() {
    }

    public static ClientEnvPolicy defaultPolicy() {
        return DEFAULT;
    }

    /** Returns {@code true} when {@code name} is a valid uppercase ASCII environment variable name without padding or control characters. */
    public boolean isSafeEnvName(String name) {
        if (name == null || hasControlOrNonAsciiOrWhitespace(name)) {
            return false;
        }
        return SAFE_ENV_NAME.matcher(name).matches();
    }

    /**
     * Returns {@code true} when {@code key} is null/empty, contains whitespace/non-ASCII/control characters,
     * matches an explicitly forbidden variable, or falls outside the strict allowlist of base OS/runtime keys,
     * explicitly permitted non-token daemon config keys, and validated route token env names.
     */
    public boolean isForbiddenPreservedEnvKey(String key) {
        String upper = normalizeExactEnvKeyUpper(key);
        if (upper == null || isExplicitlyForbiddenEnvKey(upper)) {
            return true;
        }
        if (isAllowedBaseEnvKey(upper)) {
            return false;
        }
        return !isAllowedPreservedExtraEnvKey(upper);
    }

    /**
     * Returns {@code true} when {@code key} matches the strict allowlist of safe bearer token
     * environment variable names permitted for {@code --token-env} or route {@code tokenEnv}.
     */
    public boolean isAllowedTokenEnvKey(String key) {
        if (!isSafeEnvName(key)) {
            return false;
        }
        return isAllowedTokenEnvKeyUpper(key);
    }

    /**
     * Returns {@code true} when {@code key} must be rejected as a bearer token environment variable.
     */
    public boolean isForbiddenTokenEnvKey(String key) {
        return !isAllowedTokenEnvKey(key);
    }

    /**
     * Removes all environment variables outside the base OS/runtime allowlist unless explicitly
     * requested in {@code preserveEnvKeys} and permitted by the strict allowlist. Keys containing
     * control characters, non-ASCII characters, or leading/trailing whitespace padding are always removed.
     */
    public void scrubEnvironment(Map<String, String> env, Set<String> preserveEnvKeys) {
        Set<String> preservedUpper = new HashSet<>();
        for (String rawKey : preserveEnvKeys) {
            if (rawKey == null || hasControlOrNonAsciiOrWhitespace(rawKey)) {
                continue;
            }
            if (!PRESERVED_ENV_NAME.matcher(rawKey).matches()) {
                continue;
            }
            String upper = rawKey.toUpperCase(Locale.ROOT);
            if (isAllowedPreservedExtraEnvKey(upper)) {
                preservedUpper.add(upper);
            }
        }
        env.keySet().removeIf(key -> {
            String upper = normalizeExactEnvKeyUpper(key);
            if (upper == null || isExplicitlyForbiddenEnvKey(upper)) {
                return true;
            }
            return !isAllowedBaseEnvKey(upper) && !preservedUpper.contains(upper);
        });
    }

    /**
     * Scrubs a child-process environment exclusively for the trusted internal Antigravity host-wake
     * command, keeping only the minimal base OS/runtime allowlist and the exact four keys in
     * {@link #ANTIGRAVITY_WAKE_ENV_KEYS} (matched case-insensitively to stay OS-neutral with
     * case-insensitive OS environments such as Windows, matching base keys like {@code Path}).
     * Untrusted callers using {@link #scrubEnvironment(Map, Set)} can never preserve any
     * {@code ANTIGRAVITY_*} variable in any casing, and padded/control-character keys are always removed.
     */
    public void scrubEnvironmentForAntigravityWake(Map<String, String> env) {
        env.keySet().removeIf(key -> {
            String upper = normalizeExactEnvKeyUpper(key);
            if (upper == null) {
                return true;
            }
            if (ANTIGRAVITY_WAKE_ENV_KEYS.contains(upper)) {
                return false;
            }
            if (isExplicitlyForbiddenEnvKey(upper)) {
                return true;
            }
            return !isAllowedBaseEnvKey(upper);
        });
    }

    private static String normalizeExactEnvKeyUpper(String key) {
        if (key == null || key.isEmpty() || hasControlOrNonAsciiOrWhitespace(key)) {
            return null;
        }
        return key.toUpperCase(Locale.ROOT);
    }

    private boolean isAllowedPreservedExtraEnvKey(String upperKey) {
        if (isExplicitlyForbiddenEnvKey(upperKey)) {
            return false;
        }
        if (ALLOWED_PRESERVED_NON_TOKEN_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        return isAllowedTokenEnvKeyUpper(upperKey);
    }

    private boolean isAllowedTokenEnvKeyUpper(String upperKey) {
        if (!SAFE_ENV_NAME.matcher(upperKey).matches()) {
            return false;
        }
        if (isAllowedBaseEnvKey(upperKey)
            || ALLOWED_PRESERVED_NON_TOKEN_ENV_KEYS.contains(upperKey)
            || isForbiddenTokenOnlyEnvKey(upperKey)
            || isExplicitlyForbiddenEnvKey(upperKey)) {
            return false;
        }
        if (ALLOWED_EXACT_TOKEN_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        boolean matchesScopedNamespace = false;
        for (Pattern pattern : ALLOWED_SCOPED_TOKEN_ENV_PATTERNS) {
            if (pattern.matcher(upperKey).matches()) {
                matchesScopedNamespace = true;
                break;
            }
        }
        if (!matchesScopedNamespace) {
            return false;
        }
        String[] segments = upperKey.split("_", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || FORBIDDEN_TOKEN_SEGMENTS.contains(segment)) {
                return false;
            }
        }
        return true;
    }

    private boolean isExplicitlyForbiddenEnvKey(String upperKey) {
        if (FORBIDDEN_PRESERVED_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        for (String prefix : FORBIDDEN_PRESERVED_ENV_PREFIXES) {
            if (upperKey.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private boolean isAllowedBaseEnvKey(String upperKey) {
        return ALLOWED_BASE_ENV_KEYS.contains(upperKey);
    }

    private boolean isForbiddenTokenOnlyEnvKey(String upperKey) {
        if (FORBIDDEN_TOKEN_ONLY_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        for (String prefix : FORBIDDEN_TOKEN_ONLY_ENV_PREFIXES) {
            if (upperKey.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasControlOrNonAsciiOrWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                return true;
            }
        }
        return false;
    }
}
