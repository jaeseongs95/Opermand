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
     * Everything outside this allowlist (and outside {@link #ALLOWED_BASE_ENV_PREFIXES}) is stripped
     * unless explicitly requested via {@code preserveEnvKeys} and not forbidden.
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

    private static final List<String> ALLOWED_BASE_ENV_PREFIXES = List.of("LC_", "XDG_");

    /**
     * Interpreter, loader, TLS, and shell injection variables plus privileged server secrets that are
     * unconditionally removed from child environments and can never be preserved or used as token envs.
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
        "OPERMAND_SECRET_ENV_FILE",
        "OPERMAND_ENV_FILE",
        "OPERMAND_WAKE_EXECUTABLE",
        "OPERMAND_ADMIN_TOKEN",
        "OPERMAND_OPERATOR_TOKEN",
        "OPERMAND_VIEWER_TOKEN",
        "OPERMAND_MCP_TOKEN",
        "OPERMAND_UI_TICKET_KEY",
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
        "NODE_REPL_",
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
        "OPERMAND_DB_",
        "OPERMAND_KEYSTORE_",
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
        "NO_PROXY"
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

    /** Returns {@code true} when {@code name} is a valid uppercase environment variable name without control characters. */
    public boolean isSafeEnvName(String name) {
        if (name == null || hasControlChars(name)) {
            return false;
        }
        return SAFE_ENV_NAME.matcher(name.trim()).matches();
    }

    /**
     * Returns {@code true} when {@code key} is null/blank, contains control characters, or identifies
     * a runtime-injection variable, host internal variable, or privileged server secret that must
     * never be preserved into child process environments.
     */
    public boolean isForbiddenPreservedEnvKey(String key) {
        if (key == null || hasControlChars(key)) {
            return true;
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (FORBIDDEN_PRESERVED_ENV_KEYS.contains(upper)) {
            return true;
        }
        for (String prefix : FORBIDDEN_PRESERVED_ENV_PREFIXES) {
            if (upper.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code key} is a safe, non-forbidden environment variable name that
     * may be referenced as a bearer token source ({@code --token-env} or route {@code tokenEnv}).
     */
    public boolean isAllowedTokenEnvKey(String key) {
        if (!isSafeEnvName(key)) {
            return false;
        }
        String upper = key.trim().toUpperCase(Locale.ROOT);
        return !isForbiddenPreservedEnvKey(upper)
            && !isAllowedBaseEnvKey(upper)
            && !isForbiddenTokenOnlyEnvKey(upper);
    }

    /**
     * Returns {@code true} when {@code key} must be rejected as a bearer token environment variable.
     */
    public boolean isForbiddenTokenEnvKey(String key) {
        return !isAllowedTokenEnvKey(key);
    }

    /**
     * Removes all environment variables outside the base OS/runtime allowlist unless explicitly
     * requested in {@code preserveEnvKeys} and permitted by policy.
     */
    public void scrubEnvironment(Map<String, String> env, Set<String> preserveEnvKeys) {
        Set<String> preservedUpper = new HashSet<>();
        for (String rawKey : preserveEnvKeys) {
            if (rawKey == null || hasControlChars(rawKey)) {
                continue;
            }
            String trimmed = rawKey.trim();
            if (!PRESERVED_ENV_NAME.matcher(trimmed).matches()) {
                continue;
            }
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (!isForbiddenPreservedEnvKey(upper)) {
                preservedUpper.add(upper);
            }
        }
        env.keySet().removeIf(key -> {
            if (isForbiddenPreservedEnvKey(key)) {
                return true;
            }
            String upper = key.trim().toUpperCase(Locale.ROOT);
            return !isAllowedBaseEnvKey(upper) && !preservedUpper.contains(upper);
        });
    }

    /**
     * Scrubs a child-process environment exclusively for the trusted internal Antigravity host-wake
     * command, keeping only the minimal base OS/runtime allowlist and the exact four keys in
     * {@link #ANTIGRAVITY_WAKE_ENV_KEYS}. Untrusted callers using {@link #scrubEnvironment(Map, Set)}
     * can never preserve any {@code ANTIGRAVITY_*} variable.
     */
    public void scrubEnvironmentForAntigravityWake(Map<String, String> env) {
        env.keySet().removeIf(key -> {
            if (key == null || hasControlChars(key)) {
                return true;
            }
            String trimmed = key.trim();
            if (trimmed.isEmpty() || !trimmed.equals(key)) {
                return true;
            }
            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (ANTIGRAVITY_WAKE_ENV_KEYS.contains(upper)) {
                return false;
            }
            if (isForbiddenPreservedEnvKey(upper)) {
                return true;
            }
            return !isAllowedBaseEnvKey(upper);
        });
    }

    private boolean isAllowedBaseEnvKey(String upperKey) {
        if (ALLOWED_BASE_ENV_KEYS.contains(upperKey)) {
            return true;
        }
        for (String prefix : ALLOWED_BASE_ENV_PREFIXES) {
            if (upperKey.startsWith(prefix)) {
                return true;
            }
        }
        return false;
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

    private static boolean hasControlChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isISOControl(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
