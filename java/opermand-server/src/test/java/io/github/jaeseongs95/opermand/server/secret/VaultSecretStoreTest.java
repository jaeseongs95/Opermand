package io.github.jaeseongs95.opermand.server.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class VaultSecretStoreTest {

    private static Path createPrivateSecretDir(Path root) throws IOException {
        Path secretDir = root.resolve("secrets");
        new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage())).createFolder(secretDir);
        return secretDir;
    }

    private static void writePrivateFile(Path file, String content) throws IOException {
        PrivateStorages storages = new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
        try (FileChannel ch = storages.open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new IOException("Zero bytes written to " + file);
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0970")
    @Test
    @DisplayName("resolves KV v2 secrets over HTTP using X-Vault-Token loaded from LocalFileSecretStore")
    void resolvesKvV2SecretsOverHttp(@TempDir Path dir) throws Exception {
        Path secretDir = createPrivateSecretDir(dir);
        writePrivateFile(secretDir.resolve("vault-token"), "hvs.test-token-123\n");
        LocalFileSecretStore tokenStore = new LocalFileSecretStore(secretDir);
        AtomicReference<String> receivedToken = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/kv/data/ssh-key", exchange -> {
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Vault-Token"));
            byte[] body = "{\"data\":{\"data\":{\"value\":\"vault-ssh-secret\"},\"metadata\":{\"version\":1}}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/kv/data/named-key", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"named-key\":\"by-name-secret\"}}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/kv/data/single-key", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"only\":\"single-entry-secret\"}}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            try (VaultSecretStore vault = VaultSecretStore.forLoopbackHttpTest(url, "/kv/", "secret://file/vault-token", tokenStore)) {
                assertThat(vault.provider()).isEqualTo("vault");
                assertThat(vault.resolve(SecretReference.parse("secret://vault/ssh-key"))).isEqualTo(SecretValue.of("vault-ssh-secret"));
                assertThat(receivedToken.get()).isEqualTo("hvs.test-token-123");
                assertThat(vault.resolve(SecretReference.parse("secret://vault/named-key"))).isEqualTo(SecretValue.of("by-name-secret"));
                assertThat(vault.resolve(SecretReference.parse("secret://vault/single-key"))).isEqualTo(SecretValue.of("single-entry-secret"));
            }
        } finally {
            server.stop(0);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0971")
    @Test
    @DisplayName("fails closed on HTTP errors, bad JSON, missing data, or bad config without fallback or token leakage")
    void failsClosedOnErrorsWithoutFallbackOrTokenLeak(@TempDir Path dir) throws Exception {
        String token = "hvs.do-not-leak-me";
        Path secretDir = createPrivateSecretDir(dir);
        writePrivateFile(secretDir.resolve("vault-token"), token);
        // Even if a local file with the same name exists, Vault must NEVER fall back to it
        writePrivateFile(secretDir.resolve("denied-key"), "local-fallback-must-not-be-used");
        LocalFileSecretStore tokenStore = new LocalFileSecretStore(secretDir);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/secret/data/denied-key", exchange -> {
            byte[] body = "{\"errors\":[\"permission denied\"]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/secret/data/bad-json", exchange -> {
            byte[] body = "{not-json".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/secret/data/empty-data", exchange -> {
            byte[] body = "{\"data\":{\"data\":{}}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/secret/data/empty-body", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/v1/secret/data/array-json", exchange -> {
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/secret/data/no-data-field", exchange -> {
            byte[] body = "{\"request_id\":\"123\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/v1/secret/data/ambiguous", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"k1\":\"v1\",\"k2\":\"v2\",\"num\":42}}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            try (VaultSecretStore vault = VaultSecretStore.forLoopbackHttpTest(url, "", "secret://file/vault-token", tokenStore)) {
                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/denied-key")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("HTTP 403")
                    .hasMessageNotContaining(token)
                    .hasMessageNotContaining("local-fallback");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/bad-json")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("valid JSON");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/empty-data")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("no secret data");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/empty-body")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("empty response body");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/array-json")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("not a JSON object");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/no-data-field")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("no secret data");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/ambiguous")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("non-empty secret value");

                assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://file/wrong")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("Expected provider 'vault'");
            }
        } finally {
            server.stop(0);
        }

        // Unreachable endpoint (transport failure)
        try (VaultSecretStore unreachable = VaultSecretStore.forLoopbackHttpTest("http://127.0.0.1:1", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> unreachable.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("Vault request failed")
                .hasMessageNotContaining(token);
        }

        // public constructors reject plaintext http:// URLs (remote or loopback) and traversal mount paths before reading token
        try (VaultSecretStore httpRemote = new VaultSecretStore("http://vault.internal:8200", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> httpRemote.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("https://")
                .hasMessageNotContaining(token);
        }

        try (VaultSecretStore httpLoopback = new VaultSecretStore("http://127.0.0.1:8200", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> httpLoopback.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("https://")
                .hasMessageNotContaining(token);
        }

        try (VaultSecretStore badMount = new VaultSecretStore("https://vault.example", "../sys", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> badMount.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("BRIDGE_VAULT_MOUNT")
                .hasMessageNotContaining(token);
        }

        // Configuration error paths
        try (VaultSecretStore noUrl = new VaultSecretStore("", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> noUrl.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("BRIDGE_VAULT_URL");
        }

        try (VaultSecretStore noTokenRef = new VaultSecretStore("https://127.0.0.1:1", "secret", "", tokenStore)) {
            assertThatThrownBy(() -> noTokenRef.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("BRIDGE_VAULT_TOKEN_REF");
        }

        try (VaultSecretStore nonFileToken = new VaultSecretStore("https://127.0.0.1:1", "secret", "secret://vault/other", tokenStore)) {
            assertThatThrownBy(() -> nonFileToken.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("'file' provider");
        }

        try (VaultSecretStore invalidTokenRef = new VaultSecretStore("https://127.0.0.1:1", "secret", "not-a-ref", tokenStore)) {
            assertThatThrownBy(() -> invalidTokenRef.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid secret reference");
        }

        try (VaultSecretStore badUri = new VaultSecretStore("https://exa mple.com", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> badUri.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("https://");
        }

        try (VaultSecretStore queryUrl = new VaultSecretStore("https://vault.example?q=1", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> queryUrl.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("https://");
        }

        try (VaultSecretStore ipv6Loopback = VaultSecretStore.forLoopbackHttpTest("http://[::1]:1", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> ipv6Loopback.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("Vault request failed");
        }

        try (VaultSecretStore localhostLoopback = VaultSecretStore.forLoopbackHttpTest("http://localhost:1", "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> localhostLoopback.resolve(SecretReference.parse("secret://vault/a")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("Vault request failed");
        }

        try (VaultSecretStore missingInnerData = VaultSecretStore.forLoopbackHttpTest("https://[::1]:1", "secret", "secret://file/vault-token", tokenStore)) {
            assertThat(missingInnerData.provider()).isEqualTo("vault");
        }

        HttpServer nestedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        nestedServer.createContext("/v1/secret/data/no-inner", exchange -> {
            byte[] body = "{\"data\":{\"metadata\":{\"version\":1},\"other\":{}}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        nestedServer.start();
        try (VaultSecretStore nestedVault = VaultSecretStore.forLoopbackHttpTest(
            "http://127.0.0.1:" + nestedServer.getAddress().getPort(), null, "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> nestedVault.resolve(SecretReference.parse("secret://vault/no-inner")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("no secret data");
        } finally {
            nestedServer.stop(0);
        }

        // Rejects 3xx HTTP redirects (X-Vault-Token SSRF guard) and >MAX_RESPONSE_BYTES payloads
        HttpServer securityServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        securityServer.createContext("/v1/secret/data/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:9/leak");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/oversized", exchange -> {
            byte[] huge = ("{\"data\":{\"data\":{\"value\":\"" + "A".repeat(VaultSecretStore.MAX_RESPONSE_BYTES + 128) + "\"}}}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, huge.length);
            exchange.getResponseBody().write(huge);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/trailing-json", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"value\":\"ok\"}}} {\"extra\":1}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/truncated-root", exchange -> {
            byte[] body = "{".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/truncated-outer", exchange -> {
            byte[] body = "{\"data\":{".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/truncated-inner", exchange -> {
            byte[] body = "{\"data\":{\"data\":{".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/duplicate-key", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"value\":\"first\",\"value\":\"second\"}}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.createContext("/v1/secret/data/bad-utf8", exchange -> {
            byte[] body = new byte[] {'{', '"', 'x', '"', ':', '"', (byte) 0xC3, (byte) 0x28, '"', '}'};
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        securityServer.start();
        try (VaultSecretStore secVault = VaultSecretStore.forLoopbackHttpTest(
            "http://127.0.0.1:" + securityServer.getAddress().getPort(), "secret", "secret://file/vault-token", tokenStore)) {
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/redirect")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("redirect");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/oversized")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("maximum allowed size");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/trailing-json")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid JSON");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/truncated-root")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid JSON");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/truncated-outer")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid JSON");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/truncated-inner")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid JSON");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/duplicate-key")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid JSON");
            assertThatThrownBy(() -> secVault.resolve(SecretReference.parse("secret://vault/bad-utf8")))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("valid UTF-8");
        } finally {
            securityServer.stop(0);
        }

        // Caller-supplied RestClient.Builder and JsonMapper constructors work cleanly; external RestClient has no owned HttpClient.
        try (VaultSecretStore externalClientVault = new VaultSecretStore(
            "https://vault.example", "secret", "secret://file/vault-token", tokenStore, RestClient.builder());
             VaultSecretStore injectedMapperVault = new VaultSecretStore(
                 "https://vault.example", "secret", "secret://file/vault-token", tokenStore, tools.jackson.databind.json.JsonMapper.builder().build())) {
            assertThat(externalClientVault.provider()).isEqualTo("vault");
            assertThat(injectedMapperVault.provider()).isEqualTo("vault");
        }
    }
}
