package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClientEnvPolicyTest {

    private static final List<String> FORBIDDEN_PRESERVED_KEYS = List.of(
        "LD_PRELOAD",
        "ld_library_path",
        "DYLD_INSERT_LIBRARIES",
        "OPENSSL_CONF",
        "OPENSSL_ENGINES",
        "OPENSSL_MODULES",
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "CLASSPATH",
        "NODE_OPTIONS",
        "NODE_PATH",
        "PYTHONPATH",
        "PYTHONSTARTUP",
        "PYTHONHOME",
        "PYTHONUSERBASE",
        "RUBYOPT",
        "RUBYLIB",
        "PERL5OPT",
        "PERL5LIB",
        "PERLLIB",
        "DOTNET_STARTUP_HOOKS",
        "DOTNET_ADDITIONAL_DEPS",
        "GCONV_PATH",
        "GLIBC_TUNABLES",
        "HOSTALIASES",
        "LOCALDOMAIN",
        "RES_OPTIONS",
        "SSL_CERT_FILE",
        "SSL_CERT_DIR",
        "BASH_ENV",
        "ENV",
        "PROMPT_COMMAND",
        "SHELLOPTS",
        "BASHOPTS",
        "PS4",
        "IFS",
        "CDPATH",
        "GLOBIGNORE",
        "COMSPEC",
        "PATHEXT",
        "ANTIGRAVITY_CSRF_TOKEN",
        "antigravity_internal_key",
        "BRIDGE_ADMIN_TOKEN",
        "BRIDGE_ADMIN_OAUTH_MCP_RESOURCE_URL",
        "BRIDGE_UI_TICKET_KEY",
        "BRIDGE_OIDC_CLIENT_SECRET",
        "BRIDGE_OAUTH_ENABLED",
        "BRIDGE_DB_PASSWORD",
        "BRIDGE_KEYSTORE_PASSWORD"
    );

    private static final List<String> NON_TOKEN_OS_AND_CONFIG_KEYS = List.of(
        "PATH",
        "HOME",
        "USER",
        "USERNAME",
        "LOGNAME",
        "USERPROFILE",
        "HOMEDRIVE",
        "HOMEPATH",
        "APPDATA",
        "LOCALAPPDATA",
        "PROGRAMDATA",
        "SYSTEMROOT",
        "SYSTEMDRIVE",
        "WINDIR",
        "TEMP",
        "TMP",
        "TMPDIR",
        "SHELL",
        "TERM",
        "TZ",
        "PWD",
        "OLDPWD",
        "HOSTNAME",
        "COMPUTERNAME",
        "LANG",
        "LANGUAGE",
        "LC_ALL",
        "XDG_RUNTIME_DIR",
        "DBUS_SESSION_BUS_ADDRESS",
        "DBUS_STARTER_BUS_TYPE",
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "SSH_AUTH_SOCK",
        "COLORTERM",
        "NO_COLOR",
        "BRIDGE_ORIGIN",
        "OPERMAND_ORIGIN",
        "CF_ACCESS_CLIENT_ID",
        "CF_ACCESS_CLIENT_SECRET",
        "HTTP_PROXY",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY"
    );

    @Test
    @DisplayName("Enforces unified preserved-env and token-env security policy across injection, secret, OS base, and malformed keys")
    void enforcesUnifiedPreservedAndTokenEnvPolicy() {
        ClientEnvPolicy policy = ClientEnvPolicy.defaultPolicy();

        // Null, blank, control characters, and malformed names
        for (String invalid : new String[]{
            null, "", "   ", "BAD KEY", "KEY\nINJECT", "KEY\0NUL", "KEY\u007FDEL",
            "OPERMAND_TOKEN\n", "\0OPERMAND_TOKEN", "java.class.path", "lower_token", "A"
        }) {
            assertThat(policy.isSafeEnvName(invalid)).as("isSafeEnvName(%s)", invalid).isFalse();
            assertThat(policy.isAllowedTokenEnvKey(invalid)).as("isAllowedTokenEnvKey(%s)", invalid).isFalse();
            assertThat(policy.isForbiddenTokenEnvKey(invalid)).as("isForbiddenTokenEnvKey(%s)", invalid).isTrue();
        }
        assertThat(policy.isForbiddenPreservedEnvKey(null)).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey("   ")).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey("KEY\nINJECT")).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey("KEY\0NUL")).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey("KEY\u007FDEL")).isTrue();

        // All runtime injection, host internal, and privileged server secret keys are blocked everywhere
        for (String key : FORBIDDEN_PRESERVED_KEYS) {
            assertThat(policy.isForbiddenPreservedEnvKey(key)).as("isForbiddenPreservedEnvKey(%s)", key).isTrue();
            assertThat(policy.isForbiddenTokenEnvKey(key)).as("isForbiddenTokenEnvKey(%s)", key).isTrue();
            assertThat(policy.isAllowedTokenEnvKey(key)).as("isAllowedTokenEnvKey(%s)", key).isFalse();
        }

        // Non-token OS/base/proxy/SSH/DBUS/Cloudflare keys are rejected as tokenEnv
        for (String key : NON_TOKEN_OS_AND_CONFIG_KEYS) {
            assertThat(policy.isForbiddenTokenEnvKey(key)).as("isForbiddenTokenEnvKey(%s)", key).isTrue();
            assertThat(policy.isAllowedTokenEnvKey(key)).as("isAllowedTokenEnvKey(%s)", key).isFalse();
        }

        // CF_ACCESS_CLIENT_SECRET may be explicitly preserved for the daemon, but never used as a Bearer tokenEnv
        assertThat(policy.isForbiddenPreservedEnvKey("CF_ACCESS_CLIENT_SECRET")).isFalse();
        assertThat(policy.isForbiddenTokenEnvKey("CF_ACCESS_CLIENT_SECRET")).isTrue();

        // Legitimate bearer token env names pass both checks (with optional ASCII space padding)
        for (String allowed : List.of(
            "BRIDGE_TOKEN",
            "OPERMAND_TOKEN",
            "OPERMAND_DEVICE_TOKEN",
            "BRIDGE_DEVICE_TOKEN",
            "OPERMAND_PROD_DEVICE_TOKEN",
            "MY_CUSTOM_AUTH_TOKEN",
            " MY_CUSTOM_AUTH_TOKEN "
        )) {
            assertThat(policy.isSafeEnvName(allowed)).as("isSafeEnvName(%s)", allowed).isTrue();
            assertThat(policy.isForbiddenPreservedEnvKey(allowed)).as("isForbiddenPreservedEnvKey(%s)", allowed).isFalse();
            assertThat(policy.isAllowedTokenEnvKey(allowed)).as("isAllowedTokenEnvKey(%s)", allowed).isTrue();
            assertThat(policy.isForbiddenTokenEnvKey(allowed)).as("isForbiddenTokenEnvKey(%s)", allowed).isFalse();
        }
    }

    @Test
    @DisplayName("scrubEnvironment preserves base OS allowlist including ProgramFiles(x86) and valid requested keys while blocking forbidden and malformed requests")
    void scrubEnvironmentPreservesBaseAndValidKeysOnly() {
        ClientEnvPolicy policy = ClientEnvPolicy.defaultPolicy();
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("ProgramFiles(x86)", "C:\\Program Files (x86)");
        env.put("LC_ALL", "C.UTF-8");
        env.put("XDG_RUNTIME_DIR", "/run/user/1000");
        env.put("OPERMAND_DEVICE_TOKEN", "dev-tok");
        env.put("CF_ACCESS_CLIENT_SECRET", "cf-secret");
        env.put("ANTIGRAVITY_CSRF_TOKEN", "ag-secret");
        env.put("BRIDGE_UI_TICKET_KEY", "ui-secret");
        env.put("BRIDGE_OIDC_CLIENT_SECRET", "oidc-secret");
        env.put("CLASSPATH", "/tmp/evil.jar");
        env.put("OPENSSL_CONF", "/tmp/openssl.cnf");
        env.put("SHELLOPTS", "xtrace");
        env.put("GLIBC_TUNABLES", "glibc.malloc.check=1");
        env.put("GCONV_PATH", "/tmp/gconv");
        env.put("PS4", "$(evil)");
        env.put("NODE_PATH", "/tmp/node");
        env.put("DOTNET_STARTUP_HOOKS", "/tmp/hook.dll");
        env.put("BAD KEY", "bad-val");
        env.put("KEY\nINJECT", "bad-nl");
        env.put("UNRELATED_SECRET", "drop-me");

        Set<String> preserve = new LinkedHashSet<>();
        preserve.add(null);
        preserve.add("   ");
        preserve.add("BAD KEY");
        preserve.add("KEY\nINJECT");
        preserve.add("OPERMAND_DEVICE_TOKEN");
        preserve.add("CF_ACCESS_CLIENT_SECRET");
        preserve.add("ANTIGRAVITY_CSRF_TOKEN");
        preserve.add("BRIDGE_UI_TICKET_KEY");
        preserve.add("BRIDGE_OIDC_CLIENT_SECRET");
        preserve.add("CLASSPATH");
        preserve.add("OPENSSL_CONF");
        preserve.add("SHELLOPTS");
        preserve.add("GLIBC_TUNABLES");
        preserve.add("GCONV_PATH");
        preserve.add("PS4");
        preserve.add("NODE_PATH");
        preserve.add("DOTNET_STARTUP_HOOKS");

        policy.scrubEnvironment(env, preserve);

        assertThat(env).containsOnlyKeys(
            "PATH",
            "ProgramFiles(x86)",
            "LC_ALL",
            "XDG_RUNTIME_DIR",
            "OPERMAND_DEVICE_TOKEN",
            "CF_ACCESS_CLIENT_SECRET"
        );
    }
}
