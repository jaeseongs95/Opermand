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
        "NODE_OPTIONS",
        "NODE_PATH",
        "NODE_EXTRA_CA_CERTS",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "JAVA_OPTS",
        "IBM_JAVA_OPTIONS",
        "CLASSPATH",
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
        "COMSPEC",
        "PATHEXT",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "CURL_CA_BUNDLE",
        "REQUESTS_CA_BUNDLE",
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
        "OPENSSL_",
        "PERL",
        "PYTHON",
        "RUBY",
        "BASH_FUNC_",
        "ANTIGRAVITY_",
        "BRIDGE_ADMIN_",
        "BRIDGE_OAUTH_",
        "BRIDGE_DB_",
        "BRIDGE_KEYSTORE_"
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
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }
}
