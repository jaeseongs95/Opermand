package io.github.jaeseongs95.opermand.server.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.secret.SecretResolutionException;
import io.github.jaeseongs95.opermand.app.storage.AclPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PosixPrivateStorage;
import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class SecretStoresCoverageTest {

    private static PrivateStorages storages() {
        return new PrivateStorages(List.of(new PosixPrivateStorage(), new AclPrivateStorage()));
    }

    private static void writePrivate(Path file, byte[] bytes) throws IOException {
        try (FileChannel ch = storages().open(file, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            while (buf.hasRemaining()) {
                if (ch.write(buf) <= 0) {
                    throw new IOException("Zero bytes written to " + file);
                }
            }
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0968")
    @Test
    @DisplayName("LocalFileSecretStore rejects oversized files, invalid UTF-8, and non-owner-only ACL directories")
    void localFileSecretStoreAdditionalBoundaries(@TempDir Path tempDir) throws Exception {
        Path secretDir = tempDir.resolve("secrets");
        storages().createFolder(secretDir);
        LocalFileSecretStore store = new LocalFileSecretStore(secretDir);

        // Oversized file > 65536 bytes
        writePrivate(secretDir.resolve("too-large"), new byte[LocalFileSecretStore.MAX_SECRET_BYTES + 1]);
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/too-large")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("maximum size");

        // Invalid UTF-8 bytes
        writePrivate(secretDir.resolve("bad-utf8"), new byte[] {(byte) 0xFF, (byte) 0xFE});
        assertThatThrownBy(() -> store.resolve(SecretReference.parse("secret://file/bad-utf8")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("UTF-8");

        // Directory with empty ACL or DENY-only ACL (no owner ALLOW) on ACL filesystems
        Path aclDir = tempDir.resolve("acl-no-allow");
        Files.createDirectories(aclDir);
        AclFileAttributeView view = Files.getFileAttributeView(aclDir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view != null) {
            List<AclEntry> original = view.getAcl();
            UserPrincipal owner = view.getOwner();
            try {
                view.setAcl(List.of());
                LocalFileSecretStore emptyAclStore = new LocalFileSecretStore(aclDir);
                assertThatThrownBy(() -> emptyAclStore.resolve(SecretReference.parse("secret://file/any")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("owner-only");

                view.setAcl(List.of(AclEntry.newBuilder()
                    .setType(AclEntryType.DENY)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.of(AclEntryPermission.APPEND_DATA))
                    .build()));
                LocalFileSecretStore badAclStore = new LocalFileSecretStore(aclDir);
                assertThatThrownBy(() -> badAclStore.resolve(SecretReference.parse("secret://file/any")))
                    .isInstanceOf(SecretResolutionException.class)
                    .hasMessageContaining("owner-only");
            } finally {
                view.setAcl(original);
            }
        }

        // Unsupported storage rule triggers UnsafeStorageException on directory verification
        LocalFileSecretStore unsupportedStorage = new LocalFileSecretStore(secretDir, new PrivateStorages(List.of()));
        assertThatThrownBy(() -> unsupportedStorage.resolve(SecretReference.parse("secret://file/bad-utf8")))
            .isInstanceOf(SecretResolutionException.class)
            .hasMessageContaining("owner-only");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0969")
    @Test
    @DisplayName("VaultSecretStore validates config URLs, mounts, token references, HTTP/transport failures, and KV v2 JSON shapes")
    void vaultSecretStoreBoundaries(@TempDir Path tempDir) throws Exception {
        Path secretDir = tempDir.resolve("vault-tokens");
        storages().createFolder(secretDir);
        writePrivate(secretDir.resolve("vtok"), "s.testtoken\n".getBytes(StandardCharsets.UTF_8));
        LocalFileSecretStore tokenStore = new LocalFileSecretStore(secretDir);
        SecretReference ref = SecretReference.parse("secret://vault/db-pass");

        // Config validation paths
        try (VaultSecretStore s = new VaultSecretStore(null, null, null, tokenStore)) {
            assertThatThrownBy(() -> s.resolve(SecretReference.parse("secret://file/x")))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore(null, null, null, tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("BRIDGE_VAULT_URL");
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example", "bad/mount", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("flat mount");
        }
        try (VaultSecretStore s = new VaultSecretStore("not a valid uri ://", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("https://user@vault.example", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example?a=1", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example#frag", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("http://vault.example", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = VaultSecretStore.forLoopbackHttpTest("http://nonexistent.invalid.host.test", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example", "secret", "", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("BRIDGE_VAULT_TOKEN_REF");
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example", "secret", "not-a-ref", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = new VaultSecretStore("https://vault.example", "secret", "secret://vault/other", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class)
                .hasMessageContaining("'file' provider");
        }
        try (VaultSecretStore s = new VaultSecretStore("https:///no-host", "secret", "secret://file/vtok", tokenStore,
            org.springframework.web.client.RestClient.builder())) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = VaultSecretStore.forLoopbackHttpTest("ftp://127.0.0.1", "///", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }
        try (VaultSecretStore s = VaultSecretStore.forLoopbackHttpTest("http://[::1]:1", "secret", "secret://file/vtok", tokenStore)) {
            assertThatThrownBy(() -> s.resolve(ref))
                .isInstanceOf(SecretResolutionException.class);
        }

        // Embedded loopback HTTP server testing all KV v2 payload shapes & HTTP status codes
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/v1/kv/data/by-name", ex -> respond(ex, 200, "{\"meta\":1,\"data\":{\"meta\":2,\"data\":{\"num\":123,\"by-name\":\"secret-by-name\"}}}"));
            server.createContext("/v1/kv/data/single-key", ex -> respond(ex, 200, "{\"data\":{\"data\":{\"only\":\"secret-single\"}}}"));
            server.createContext("/v1/kv/data/empty-val", ex -> respond(ex, 200, "{\"data\":{\"data\":{\"value\":\"\"}}}"));
            server.createContext("/v1/kv/data/multi-no-match", ex -> respond(ex, 200, "{\"data\":{\"data\":{\"a\":\"1\",\"b\":\"2\"}}}"));
            server.createContext("/v1/kv/data/empty-body", ex -> respond(ex, 200, "   "));
            server.createContext("/v1/kv/data/non-object", ex -> respond(ex, 200, "[]"));
            server.createContext("/v1/kv/data/bad-json", ex -> respond(ex, 200, "{broken"));
            server.createContext("/v1/kv/data/no-outer-data", ex -> respond(ex, 200, "{\"other\":1}"));
            server.createContext("/v1/kv/data/outer-data-scalar", ex -> respond(ex, 200, "{\"data\":\"not-object\"}"));
            server.createContext("/v1/kv/data/no-inner-data", ex -> respond(ex, 200, "{\"data\":{\"other\":1}}"));
            server.createContext("/v1/kv/data/inner-data-scalar", ex -> respond(ex, 200, "{\"data\":{\"data\":\"not-object\"}}"));
            server.createContext("/v1/kv/data/http-500", ex -> respond(ex, 500, "{\"errors\":[\"fail\"]}"));
            server.start();

            String baseUrl = "http://localhost:" + server.getAddress().getPort() + "///";
            try (VaultSecretStore vault = VaultSecretStore.forLoopbackHttpTest(baseUrl, "/kv/", "secret://file/vtok", tokenStore)) {
                assertThat(vault.resolve(SecretReference.parse("secret://vault/by-name"))).isEqualTo(SecretValue.of("secret-by-name"));
                assertThat(vault.resolve(SecretReference.parse("secret://vault/single-key"))).isEqualTo(SecretValue.of("secret-single"));

                for (String bad : List.of("empty-val", "multi-no-match", "empty-body", "non-object", "bad-json", "no-outer-data", "outer-data-scalar", "no-inner-data", "inner-data-scalar", "http-500")) {
                    assertThatThrownBy(() -> vault.resolve(SecretReference.parse("secret://vault/" + bad)))
                        .as("case %s", bad)
                        .isInstanceOf(SecretResolutionException.class);
                }
            }
        } finally {
            server.stop(0);
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
