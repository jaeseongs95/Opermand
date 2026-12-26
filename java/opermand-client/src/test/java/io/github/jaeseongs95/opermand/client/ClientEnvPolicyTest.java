package io.github.jaeseongs95.opermand.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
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
        "BRIDGE_KEYSTORE_PASSWORD",
        "BRIDGE_VAULT_TOKEN_REF",
        "BRIDGE_OIDC_OWNER_SUBJECT",
        "BRIDGE_SIGNING_KEY",
        "OPERMAND_SECRET_ENV_FILE",
        "OPERMAND_ENV_FILE",
        "OPERMAND_WAKE_EXECUTABLE",
        "OPERMAND_ADMIN_TOKEN",
        "OPERMAND_MCP_TOKEN",
        "CODEX_MANAGED_PACKAGE_ROOT",
        "CLAUDE_API_KEY",
        "MALLOC_CONF",
        "MALLOC_CHECK_",
        "GRADLE_OPTS",
        "MAVEN_OPTS",
        "SBT_OPTS",
        "GOFLAGS",
        "RUSTFLAGS",
        "NPM_CONFIG_REGISTRY",
        "PIP_INDEX_URL",
        "SSLKEYLOGFILE",
        "KUBECONFIG",
        "AWS_SECRET_ACCESS_KEY",
        "GITHUB_TOKEN",
        "GH_TOKEN",
        "OPENAI_API_KEY",
        "ANTHROPIC_API_KEY",
        "CLOUDFLARE_API_TOKEN",
        "DATABASE_URL",
        "PGPASSWORD",
        "JWT_SECRET",
        "STRIPE_API_KEY",
        // Build/runtime/shell injection variants and lowercase forms
        "RUSTC_WRAPPER",
        "rustc_wrapper",
        "RUSTC_WORKSPACE_WRAPPER",
        "CARGO_BUILD_TARGET",
        "CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER",
        "CARGO_HTTP_PROXY",
        "CARGO_REGISTRIES_CRATES_IO_TOKEN",
        "cargo_build_target",
        "NODE_TLS_REJECT_UNAUTHORIZED",
        "NODE_V8_COVERAGE",
        "NODE_COMPILE_CACHE",
        "NODE_ICU_DATA",
        "NODE_REDIRECT_WARNINGS",
        "node_tls_reject_unauthorized",
        "PROMPT",
        "prompt",
        // Internal Opermand/Bridge privileged and secret keys (symmetric across both namespaces)
        "OPERMAND_MASTER_KEY",
        "operMAND_master_key",
        "OPERMAND_PRIVATE_KEY",
        "OPERMAND_CSRF_TOKEN",
        "OPERMAND_COOKIE_SECRET",
        "OPERMAND_JWT_SECRET",
        "OPERMAND_API_KEY",
        "OPERMAND_CLIENT_SECRET",
        "OPERMAND_SESSION_SECRET",
        "BRIDGE_MASTER_KEY",
        "BRIDGE_PRIVATE_KEY",
        "BRIDGE_CSRF_TOKEN",
        "BRIDGE_JWT_SECRET",
        "BRIDGE_COOKIE_SECRET",
        "BRIDGE_API_KEY",
        "BRIDGE_CLIENT_SECRET",
        "BRIDGE_SESSION_SECRET",
        // Database and generic secret/password/credential/cookie/token names
        "JDBC_URL",
        "JDBC_PASSWORD",
        "jdbc_password",
        "DATABASE_PASSWORD",
        "DB_URL",
        "MYSQL_PASSWORD",
        "POSTGRES_PASSWORD",
        "PGSSLKEY",
        "SECRET_KEY",
        "MY_SECRET",
        "API_KEY",
        "AUTH_TOKEN",
        "PRIVATE_TOKEN",
        "ACCESS_TOKEN",
        "BEARER_TOKEN",
        "PASS",
        "PASSWORD",
        "MY_PASSWORD",
        "DB_PASSWD",
        "ADMIN_PASSWORD",
        "CREDENTIAL",
        "CREDENTIALS",
        "COOKIE",
        "SESSION_COOKIE",
        // Proxy and origin keys must never survive preserveEnvKeys either
        "HTTP_PROXY",
        "http_proxy",
        "HTTPS_PROXY",
        "ALL_PROXY",
        "NO_PROXY",
        "FTP_PROXY",
        "OPERMAND_ORIGIN",
        "opermand_origin",
        // Unknown non-allowlisted variables fail closed by default
        "TOTALLY_UNKNOWN_VAR",
        "MY_UNKNOWN_TOKEN",
        "FOO_BAR_TOKEN",
        "CUSTOM_SAFE_TOKEN",
        "MY_CUSTOM_AUTH_TOKEN",
        "FOO=BAR",
        // Privileged and third-party token names must all be rejected
        "OPERMAND_OWNER_TOKEN",
        "BRIDGE_OWNER_TOKEN",
        "OPERMAND_SUPERUSER_TOKEN",
        "OPERMAND_SERVICE_TOKEN",
        "OPERMAND_AGENT_TOKEN",
        "BRIDGE_AGENT_TOKEN",
        "OPERMAND_DEPLOY_TOKEN",
        "BRIDGE_TUNNEL_TOKEN",
        "OPERMAND_SERVER_TOKEN",
        "OPERMAND_PROD_TOKEN",
        "OPERMAND_DAEMON_TOKEN",
        "OPERMAND_EXEC_TOKEN",
        "OPERMAND_BYPASS_TOKEN",
        "BRIDGE_CONTROL_TOKEN",
        "OPERMAND_RELAY_TOKEN",
        "BRIDGE_HOST_TOKEN",
        "OPERMAND_AUTHZ_TOKEN",
        "BRIDGE_IDENTITY_TOKEN",
        "OPERMAND_ROUTE_ADMIN_TOKEN",
        "OPERMAND_ROUTE_OWNER_TOKEN",
        "TWITCH_PROD_AUTH_TOKEN",
        "LINEAR_PROD_AUTH_TOKEN",
        "SUPABASE_PROD_AUTH_TOKEN",
        "MYAPP_PROD_ROUTE_TOKEN",
        "CORP_ERP_DEVICE_TOKEN",
        "OKTA_PROD_AUTH_TOKEN",
        "AUTH0_PROD_AUTH_TOKEN",
        "CLOUDFLARED_TUNNEL_AUTH_TOKEN",
        "DATABRICKS_PROD_AUTH_TOKEN",
        "SNOWFLAKE_PROD_AUTH_TOKEN",
        "PAYPAL_PROD_AUTH_TOKEN"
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

    @VeridgerCase("SSH_PORTAL-TC-SEC-0375")
    @Test
    @DisplayName("Enforces unified preserved-env and token-env security policy across injection, secret, OS base, and malformed keys")
    void enforcesUnifiedPreservedAndTokenEnvPolicy() {
        ClientEnvPolicy policy = ClientEnvPolicy.defaultPolicy();

        // Null, blank, control characters, and malformed names
        for (String invalid : new String[]{
            null, "", "   ", "BAD KEY", "KEY\nINJECT", "KEY\0NUL", "KEY\u007FDEL",
            "KEY\u0085NEL",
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
        assertThat(policy.isForbiddenPreservedEnvKey("KEY\u0085NEL")).isTrue();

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

        // Legitimate bearer token env names pass both checks strictly without whitespace padding
        for (String allowed : List.of(
            "BRIDGE_TOKEN",
            "OPERMAND_TOKEN",
            "OPERMAND_ROUTE_TOKEN",
            "BRIDGE_ROUTE_TOKEN",
            "OPERMAND_DEVICE_TOKEN",
            "BRIDGE_DEVICE_TOKEN",
            "OPERMAND_PROD_DEVICE_TOKEN",
            "OPERMAND_STAGING_DEVICE_TOKEN",
            "OPERMAND_TEST_DEVICE_TOKEN",
            "OPERMAND_DEV_DEVICE_TOKEN",
            "OPERMAND_LOCAL_DEVICE_TOKEN",
            "OPERMAND_PROD_ROUTE_TOKEN",
            "OPERMAND_STAGING_ROUTE_TOKEN",
            "BRIDGE_PROD_ROUTE_TOKEN"
        )) {
            assertThat(policy.isSafeEnvName(allowed)).as("isSafeEnvName(%s)", allowed).isTrue();
            assertThat(policy.isForbiddenPreservedEnvKey(allowed)).as("isForbiddenPreservedEnvKey(%s)", allowed).isFalse();
            assertThat(policy.isAllowedTokenEnvKey(allowed)).as("isAllowedTokenEnvKey(%s)", allowed).isTrue();
            assertThat(policy.isForbiddenTokenEnvKey(allowed)).as("isForbiddenTokenEnvKey(%s)", allowed).isFalse();
        }

        // Closed allowlist rejects compound, plural, digit-suffixed, and arbitrary scoped names
        for (String disallowedScoped : List.of(
            "OPERMAND_MASTERKEY_ROUTE_TOKEN",
            "OPERMAND_ADMINAPI_ROUTE_TOKEN",
            "OPERMAND_JWTSECRET_ROUTE_TOKEN",
            "OPERMAND_AUTH_ROUTE_TOKEN",
            "OPERMAND_COOKIES_ROUTE_TOKEN",
            "OPERMAND_DBPASS_ROUTE_TOKEN",
            "OPERMAND_CSRFKEY_ROUTE_TOKEN",
            "OPERMAND_SESSIONID_ROUTE_TOKEN",
            "OPERMAND_ROUTE_DB1_TOKEN",
            "OPERMAND_ROUTE_PG18_TOKEN",
            "OPERMAND_ROUTE_AWS1_TOKEN",
            "OPERMAND_ROUTE_OPENAI1_TOKEN",
            "BRIDGE_SUPERADMIN_DEVICE_TOKEN",
            "BRIDGE_PRIVKEY_DEVICE_TOKEN",
            "BRIDGE_KMS_ROUTE_TOKEN",
            "BRIDGE_OWNER1_ROUTE_TOKEN",
            "OPERMAND_ADMIN1_ROUTE_TOKEN",
            "OPERMAND_ROUTE_ALPHA_TOKEN",
            "BRIDGE_CUSTOM_ROUTE_TOKEN",
            "OPERMAND_CUSTOM_ROUTE_TOKEN",
            "OPERMAND_CUSTOM_DEVICE_TOKEN",
            "OPERMAND_EXTRA_ROUTE_TOKEN",
            "MY_CUSTOM_AUTH_TOKEN"
        )) {
            assertThat(policy.isAllowedTokenEnvKey(disallowedScoped)).as("isAllowedTokenEnvKey(%s)", disallowedScoped).isFalse();
            assertThat(policy.isForbiddenTokenEnvKey(disallowedScoped)).as("isForbiddenTokenEnvKey(%s)", disallowedScoped).isTrue();
            assertThat(policy.isForbiddenPreservedEnvKey(disallowedScoped)).as("isForbiddenPreservedEnvKey(%s)", disallowedScoped).isTrue();
            Map<String, String> envProbe = new LinkedHashMap<>();
            envProbe.put("PATH", "/usr/bin");
            envProbe.put(disallowedScoped, "must-not-leak");
            policy.scrubEnvironment(envProbe, Set.of(disallowedScoped));
            assertThat(envProbe).as("scrubEnvironment(%s)", disallowedScoped).containsOnlyKeys("PATH");
        }

        // Whitespace-padded and lowercase token names are rejected strictly by token-env checks
        for (String padded : List.of(" OPERMAND_PROD_DEVICE_TOKEN ", " MY_CUSTOM_AUTH_TOKEN ", " PATH ", "opermand_dev_route_token")) {
            assertThat(policy.isSafeEnvName(padded)).as("isSafeEnvName(%s)", padded).isFalse();
            assertThat(policy.isAllowedTokenEnvKey(padded)).as("isAllowedTokenEnvKey(%s)", padded).isFalse();
            assertThat(policy.isForbiddenTokenEnvKey(padded)).as("isForbiddenTokenEnvKey(%s)", padded).isTrue();
        }
        assertThat(policy.isForbiddenPreservedEnvKey(" OPERMAND_PROD_DEVICE_TOKEN ")).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey(" MY_CUSTOM_AUTH_TOKEN ")).isTrue();
        assertThat(policy.isForbiddenPreservedEnvKey(" PATH ")).isTrue();
        // Case-insensitive OS env map matching still permits exact closed-allowlist entries in lowercase
        assertThat(policy.isForbiddenPreservedEnvKey("opermand_dev_route_token")).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0376")
    @Test
    @DisplayName("scrubEnvironment preserves base OS allowlist including ProgramFiles(x86) and valid requested keys while blocking forbidden and malformed requests")
    void scrubEnvironmentPreservesBaseAndValidKeysOnly() {
        ClientEnvPolicy policy = ClientEnvPolicy.defaultPolicy();
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put(" PATH ", "/tmp/padded-path");
        env.put("ProgramFiles(x86)", "C:\\Program Files (x86)");
        env.put("LC_ALL", "C.UTF-8");
        env.put("LC_CTYPE", "C.UTF-8");
        env.put("XDG_RUNTIME_DIR", "/run/user/1000");
        env.put("XDG_STATE_HOME", "/tmp/xdg-state");
        env.put("LC_API_TOKEN", "drop-lc-token");
        env.put("LC_SECRET", "drop-lc-secret");
        env.put("LC_\u200B", "drop-lc-zwsp");
        env.put("LC_\u202E", "drop-lc-bidi");
        env.put("LC_\u00A0", "drop-lc-nbsp");
        env.put("LC_\u2028", "drop-lc-lsep");
        env.put("LC_\u2029", "drop-lc-psep");
        env.put("LC_\uFEFF", "drop-lc-bom");
        env.put("LC_\u3000", "drop-lc-ideographic-space");
        env.put("XDG_CONFIG_HOME", "/tmp/xdg-config");
        env.put("XDG_DATA_DIRS", "/tmp/xdg-data");
        env.put("XDG_SECRET_TOKEN", "drop-xdg-secret");
        env.put("XDG_MY_PASSWORD", "drop-xdg-pass");
        env.put("XDG_\u200B", "drop-xdg-zwsp");
        env.put("OPERMAND_DEVICE_TOKEN", "dev-tok");
        env.put("OPERMAND_PROD_DEVICE_TOKEN", "drop-padded-request");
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
        env.put("RUSTC_WRAPPER", "/tmp/rustc-wrap");
        env.put("rustc_wrapper", "/tmp/rustc-wrap-lower");
        env.put("CARGO_BUILD_TARGET", "x86_64-unknown-linux-gnu");
        env.put("NODE_TLS_REJECT_UNAUTHORIZED", "0");
        env.put("OPERMAND_MASTER_KEY", "master-secret");
        env.put("OPERMAND_PRIVATE_KEY", "priv-secret");
        env.put("BRIDGE_PRIVATE_KEY", "bridge-priv");
        env.put("JDBC_PASSWORD", "jdbc-pass");
        env.put("HTTP_PROXY", "http://evil-proxy:8080");
        env.put("HTTPS_PROXY", "http://evil-proxy:8443");
        env.put("ALL_PROXY", "socks5://evil-proxy:1080");
        env.put("NO_PROXY", "*");
        env.put("FTP_PROXY", "http://evil-proxy:2121");
        env.put("OPERMAND_ORIGIN", "https://evil.example.test");
        env.put("TOTALLY_UNKNOWN_VAR", "drop-unknown");
        env.put("BAD KEY", "bad-val");
        env.put("KEY\nINJECT", "bad-nl");
        env.put("UNRELATED_SECRET", "drop-me");

        Set<String> preserve = new LinkedHashSet<>();
        preserve.add(null);
        preserve.add("   ");
        preserve.add("BAD KEY");
        preserve.add("KEY\nINJECT");
        preserve.add("OPERMAND_DEVICE_TOKEN");
        preserve.add(" OPERMAND_PROD_DEVICE_TOKEN ");
        preserve.add("LC_API_TOKEN");
        preserve.add("XDG_SECRET_TOKEN");
        preserve.add("XDG_CONFIG_HOME");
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
        preserve.add("RUSTC_WRAPPER");
        preserve.add("rustc_wrapper");
        preserve.add("CARGO_BUILD_TARGET");
        preserve.add("NODE_TLS_REJECT_UNAUTHORIZED");
        preserve.add("OPERMAND_MASTER_KEY");
        preserve.add("OPERMAND_PRIVATE_KEY");
        preserve.add("BRIDGE_PRIVATE_KEY");
        preserve.add("JDBC_PASSWORD");
        preserve.add("HTTP_PROXY");
        preserve.add("HTTPS_PROXY");
        preserve.add("ALL_PROXY");
        preserve.add("NO_PROXY");
        preserve.add("FTP_PROXY");
        preserve.add("OPERMAND_ORIGIN");
        preserve.add("TOTALLY_UNKNOWN_VAR");

        policy.scrubEnvironment(env, preserve);

        assertThat(env).containsOnlyKeys(
            "PATH",
            "ProgramFiles(x86)",
            "LC_ALL",
            "LC_CTYPE",
            "XDG_RUNTIME_DIR",
            "XDG_STATE_HOME",
            "OPERMAND_DEVICE_TOKEN",
            "CF_ACCESS_CLIENT_SECRET"
        );
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0377")
    @Test
    @DisplayName("Separates trusted Antigravity wake env allowlist from untrusted preserveEnvKeys scrubbing")
    void separatesAntigravityWakeAllowlistFromUntrustedPreserve() {
        ClientEnvPolicy policy = ClientEnvPolicy.defaultPolicy();
        Map<String, String> source = createWakeEnvScrubFixture();

        // Untrusted preserveEnvKeys can NEVER retain any ANTIGRAVITY_* or forbidden key
        Map<String, String> untrusted = new LinkedHashMap<>(source);
        policy.scrubEnvironment(untrusted, Set.of(
            "ANTIGRAVITY_LS_ADDRESS",
            "ANTIGRAVITY_CSRF_TOKEN",
            "ANTIGRAVITY_PROJECT_ID",
            "ANTIGRAVITY_AGENTAPI_EXE",
            "MALLOC_CONF",
            "GRADLE_OPTS",
            "OPERMAND_SECRET_ENV_FILE",
            "AWS_SECRET_ACCESS_KEY",
            "GITHUB_TOKEN",
            "OPENAI_API_KEY"
        ));
        assertThat(untrusted).containsOnlyKeys("PATH");

        // Trusted internal wake scrub keeps strictly base OS keys + exact 4 ANTIGRAVITY_WAKE_ENV_KEYS
        // (case-insensitive for OS-neutral compatibility with case-insensitive OS environments like Windows),
        // while dropping all other ANTIGRAVITY_* keys in any casing, padded keys, and control chars.
        Map<String, String> wakeEnv = new LinkedHashMap<>(source);
        wakeEnv.put("antigravity_csrf_token", "csrf-lower");
        wakeEnv.put("antigravity_extra_secret", "drop-extra-lower");
        wakeEnv.put(" PATH ", "/tmp/drop-padded-path");
        policy.scrubEnvironmentForAntigravityWake(wakeEnv);
        assertThat(wakeEnv).containsOnlyKeys(
            "PATH",
            "ANTIGRAVITY_LS_ADDRESS",
            "ANTIGRAVITY_CSRF_TOKEN",
            "antigravity_csrf_token",
            "ANTIGRAVITY_PROJECT_ID",
            "ANTIGRAVITY_AGENTAPI_EXE"
        );
    }

    private static Map<String, String> createWakeEnvScrubFixture() {
        Map<String, String> source = new LinkedHashMap<>();
        source.put("PATH", "/usr/bin");
        source.put("ANTIGRAVITY_LS_ADDRESS", "127.0.0.1:41234");
        source.put("ANTIGRAVITY_CSRF_TOKEN", "csrf-tok");
        source.put("ANTIGRAVITY_PROJECT_ID", "proj-1");
        source.put("ANTIGRAVITY_AGENTAPI_EXE", "/usr/local/bin/agentapi");
        source.put("ANTIGRAVITY_INTERNAL_KEY", "drop-internal");
        source.put(" ANTIGRAVITY_CSRF_TOKEN ", "drop-padded");
        source.put("ANTIGRAVITY_CSRF_TOKEN\u0085", "drop-ctrl");
        source.put("MALLOC_CONF", "prof:true");
        source.put("GRADLE_OPTS", "-javaagent:/tmp/x.jar");
        source.put("OPERMAND_SECRET_ENV_FILE", "/tmp/secret.env");
        source.put("AWS_SECRET_ACCESS_KEY", "aws-secret");
        source.put("GITHUB_TOKEN", "ghp_secret");
        source.put("OPENAI_API_KEY", "sk-secret");
        source.put("OPERMAND_DEVICE_TOKEN", "dev-tok");
        source.put("LC_API_TOKEN", "drop-lc-tok");
        source.put("LC_SECRET", "drop-lc-sec");
        source.put("LC_\u200B", "drop-lc-zwsp");
        source.put("XDG_CONFIG_HOME", "/tmp/drop-xdg-cfg");
        source.put("XDG_DATA_DIRS", "/tmp/drop-xdg-data");
        source.put("XDG_SECRET_TOKEN", "drop-xdg-tok");
        source.put("XDG_MY_PASSWORD", "drop-xdg-pass");
        source.put("XDG_\u200B", "drop-xdg-zwsp");
        return source;
    }
}
