package io.github.jaeseongs95.opermand.web.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import io.github.jaeseongs95.opermand.app.agentcli.TarballResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProvider;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;

/**
 * {@code S4-RL-01}: tests {@link NpmRegistryCatalog} with both {@link MockRestServiceServer} and embedded {@link HttpServer}.
 */
class NpmRegistryCatalogTest {

    private static final AgentCliProvider CODEX = new AgentCliProvider() {
        @Override
        public AgentCliProviderId id() {
            return AgentCliProviderId.parse("codex");
        }

        @Override
        public String packageName() {
            return "@openai/codex";
        }

        @Override
        public String command() {
            return "codex";
        }

        @Override
        public String distributionUrl(String version) {
            return "https://registry.npmjs.org/@openai/codex/-/codex-" + version + ".tgz";
        }

        @Override
        public void verifyIntegrity(String integrity) {
            if (!integrity.startsWith("sha512-")) {
                throw new IllegalArgumentException("bad integrity");
            }
        }

        @Override
        public String credentialFileName() {
            return ".codex/auth.json";
        }
    };

    @Test
    @DisplayName("S4-RL-01: fetches verified tarball when metadata integrity and SHA-512 bytes match")
    void fetchesVerifiedTarballOverHttpsRestClient() throws Exception {
        byte[] tgzBytes = "synthetic-tgz-payload-v1.0.0".getBytes(StandardCharsets.UTF_8);
        String integrity = sriSha512(tgzBytes);
        AgentRelease release = AgentRelease.verify(
            CODEX,
            "@openai/codex",
            "1.0.0",
            CODEX.distributionUrl("1.0.0"),
            integrity,
            new Sha256Digester()
        );

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess(
                "{\"name\":\"@openai/codex\",\"version\":\"1.0.0\",\"dist\":{\"integrity\":\"" + integrity + "\",\"tarball\":\"" + release.tarball() + "\"}}",
                MediaType.APPLICATION_JSON
            ));
        server.expect(requestTo(release.tarball()))
            .andExpect(method(HttpMethod.GET))
            .andRespond(withSuccess(tgzBytes, MediaType.APPLICATION_OCTET_STREAM));

        NpmRegistryCatalog catalog = new NpmRegistryCatalog(builder);
        TarballResult result = catalog.fetch(release);
        assertThat(result).isInstanceOf(TarballResult.Fetched.class);

        TarballResult.Fetched fetched = (TarballResult.Fetched) result;
        try (PayloadRead read = fetched.tarball().open(); InputStream in = Channels.newInputStream(read.channel())) {
            assertThat(read.size()).isEqualTo(tgzBytes.length);
            assertThat(in.readAllBytes()).isEqualTo(tgzBytes);
        }
        try (PayloadRead readAgain = fetched.tarball().open(); InputStream inAgain = Channels.newInputStream(readAgain.channel())) {
            assertThat(inAgain.readAllBytes()).isEqualTo(tgzBytes);
        }
        server.verify();
    }

    @Test
    @DisplayName("S4-RL-01: returns Unavailable when registry metadata omits integrity, mismatches integrity/tarball, or fails HTTP")
    void returnsUnavailableOnMissingOrMismatchedIntegrityAndFailures() throws Exception {
        byte[] tgzBytes = "tarball-bytes".getBytes(StandardCharsets.UTF_8);
        String integrity = sriSha512(tgzBytes);
        AgentRelease release = AgentRelease.verify(
            CODEX,
            "@openai/codex",
            "1.0.0",
            CODEX.distributionUrl("1.0.0"),
            integrity,
            new Sha256Digester()
        );

        // 1. Metadata missing dist.integrity -> Unavailable without requesting tarball
        RestClient.Builder missingIntegrityBuilder = RestClient.builder();
        MockRestServiceServer missingServer = MockRestServiceServer.bindTo(missingIntegrityBuilder).build();
        missingServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess("{\"dist\":{\"tarball\":\"" + release.tarball() + "\"}}", MediaType.APPLICATION_JSON));
        assertThat(new NpmRegistryCatalog(missingIntegrityBuilder).fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        missingServer.verify();

        // 2. Metadata has different integrity -> Unavailable
        String otherIntegrity = sriSha512("different".getBytes(StandardCharsets.UTF_8));
        RestClient.Builder mismatchMetaBuilder = RestClient.builder();
        MockRestServiceServer mismatchMetaServer = MockRestServiceServer.bindTo(mismatchMetaBuilder).build();
        mismatchMetaServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess("{\"dist\":{\"integrity\":\"" + otherIntegrity + "\",\"tarball\":\"" + release.tarball() + "\"}}", MediaType.APPLICATION_JSON));
        assertThat(new NpmRegistryCatalog(mismatchMetaBuilder).fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        mismatchMetaServer.verify();

        // 3. Tarball body hash mismatch -> Unavailable
        RestClient.Builder badBodyBuilder = RestClient.builder();
        MockRestServiceServer badBodyServer = MockRestServiceServer.bindTo(badBodyBuilder).build();
        badBodyServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess("{\"dist\":{\"integrity\":\"" + integrity + "\",\"tarball\":\"" + release.tarball() + "\"}}", MediaType.APPLICATION_JSON));
        badBodyServer.expect(requestTo(release.tarball()))
            .andRespond(withSuccess("tampered-bytes".getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_OCTET_STREAM));
        assertThat(new NpmRegistryCatalog(badBodyBuilder).fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        badBodyServer.verify();

        // 4. Metadata HTTP 404 & 500 & bad JSON & array & blank dist & tarball mismatch & empty tarball & bad SRI -> Unavailable
        RestClient.Builder errBuilder = RestClient.builder();
        MockRestServiceServer errServer = MockRestServiceServer.bindTo(errBuilder).build();
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withResourceNotFound());
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withServerError());
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withSuccess("not-json", MediaType.APPLICATION_JSON));
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withSuccess("{\"dist\":{\"integrity\":\"   \",\"tarball\":\"   \"}}", MediaType.APPLICATION_JSON));
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withSuccess("{\"dist\":{\"integrity\":\"" + integrity + "\",\"tarball\":\"https://registry.npmjs.org/@openai/codex/-/other.tgz\"}}", MediaType.APPLICATION_JSON));
        errServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0")).andRespond(withSuccess("{\"dist\":{\"integrity\":\"" + integrity + "\",\"tarball\":\"" + release.tarball() + "\"}}", MediaType.APPLICATION_JSON));
        errServer.expect(requestTo(release.tarball())).andRespond(withSuccess(new byte[0], MediaType.APPLICATION_OCTET_STREAM));

        NpmRegistryCatalog errCatalog = new NpmRegistryCatalog(errBuilder);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(errCatalog.fetch(null)).isInstanceOf(TarballResult.Unavailable.class);

        // Non-SHA-512 integrity token on AgentRelease
        AgentRelease sha256Release = new AgentRelease(
            CODEX.id(),
            "@openai/codex",
            "1.0.0",
            release.tarball(),
            "sha256-0123456789abcdef0123456789abcdef0123456789ab",
            release.releaseDigest()
        );
        assertThat(errCatalog.fetch(sha256Release)).isInstanceOf(TarballResult.Unavailable.class);

        // Non-canonical base64 padding bits in sha512 integrity
        AgentRelease badBase64Release = new AgentRelease(
            CODEX.id(),
            "@openai/codex",
            "1.0.0",
            release.tarball(),
            "sha512-" + "A".repeat(85) + "B==",
            release.releaseDigest()
        );
        assertThat(errCatalog.fetch(badBase64Release)).isInstanceOf(TarballResult.Unavailable.class);
        errServer.verify();
    }

    @Test
    @DisplayName("S4-RL-01: real HTTP server integration verifies metadata + tarball download and non-200 tarball refusal")
    void exercisesRealHttpRoundTripAndTarballError() throws Exception {
        byte[] tgzBytes = "real-http-tarball".getBytes(StandardCharsets.UTF_8);
        String integrity = sriSha512(tgzBytes);
        AgentRelease release = AgentRelease.verify(
            CODEX,
            "@openai/codex",
            "1.0.0",
            CODEX.distributionUrl("1.0.0"),
            integrity,
            new Sha256Digester()
        );

        AtomicInteger tarballStatus = new AtomicInteger(200);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/@openai/codex/1.0.0", exchange -> {
                byte[] json = ("{\"extra\":[1,2],\"dist\":{\"integrity\":\"" + integrity + "\",\"tarball\":\"" + release.tarball() + "\",\"extra\":123}}")
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
                exchange.close();
            });
            server.createContext("/tarball.tgz", exchange -> {
                int status = tarballStatus.get();
                if (status != 200) {
                    exchange.sendResponseHeaders(status, -1);
                    exchange.close();
                    return;
                }
                exchange.sendResponseHeaders(200, tgzBytes.length);
                exchange.getResponseBody().write(tgzBytes);
                exchange.close();
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            NpmRegistryCatalog catalog = new NpmRegistryCatalog(
                RestClient.create(),
                base + "/",
                url -> base + "/tarball.tgz"
            );

            assertThat(catalog.fetch(release)).isInstanceOf(TarballResult.Fetched.class);

            tarballStatus.set(503);
            assertThat(catalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);

            // Non-HTTPS or malformed metadata/tarball URLs via custom rewriter/constructor and invalid SRI formats
            assertThat(new NpmRegistryCatalog(RestClient.create(), "http://127.0.0.1:1", url -> url).fetch(release))
                .isInstanceOf(TarballResult.Unavailable.class);
            assertThat(new NpmRegistryCatalog(RestClient.create(), "https://[::1", url -> url).fetch(release))
                .isInstanceOf(TarballResult.Unavailable.class);

            AgentRelease shortShaRelease = new AgentRelease(
                CODEX.id(),
                "@openai/codex",
                "1.0.0",
                release.tarball(),
                "sha512-" + Base64.getEncoder().encodeToString(new byte[32]),
                release.releaseDigest()
            );
            assertThat(new NpmRegistryCatalog(RestClient.builder()).fetch(shortShaRelease)).isInstanceOf(TarballResult.Unavailable.class);

            AgentRelease malformedB64Release = new AgentRelease(
                CODEX.id(),
                "@openai/codex",
                "1.0.0",
                release.tarball(),
                "sha512-" + "_".repeat(86) + "==",
                release.releaseDigest()
            );
            assertThat(new NpmRegistryCatalog(RestClient.builder()).fetch(malformedB64Release)).isInstanceOf(TarballResult.Unavailable.class);

            RestClient.Builder extraBuilder = RestClient.builder();
            MockRestServiceServer extraServer = MockRestServiceServer.bindTo(extraBuilder).build();
            extraServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
                .andRespond(withSuccess("{\"dist\":123}", MediaType.APPLICATION_JSON));
            extraServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
                .andRespond(withSuccess("{\"dist\":{\"integrity\":123,\"tarball\":456}}", MediaType.APPLICATION_JSON));
            extraServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
                .andRespond(withSuccess(("{\"pad\":\"" + "a".repeat(260_000) + "\"}").getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON));
            NpmRegistryCatalog extraCatalog = new NpmRegistryCatalog(extraBuilder);
            assertThat(extraCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
            assertThat(extraCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
            assertThat(extraCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
            extraServer.verify();
        } finally {
            server.stop(0);
        }

        // Unreachable port returns Unavailable cleanly without throwing
        NpmRegistryCatalog deadCatalog = new NpmRegistryCatalog(RestClient.create(), "http://127.0.0.1:1");
        assertThat(deadCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);

        // Empty metadata body, oversized metadata, and missing tarball field return Unavailable
        RestClient.Builder edgeBuilder = RestClient.builder();
        MockRestServiceServer edgeServer = MockRestServiceServer.bindTo(edgeBuilder).build();
        edgeServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess(new byte[0], MediaType.APPLICATION_JSON));
        edgeServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess("{\"dist\":{\"integrity\":\"" + integrity + "\"}}", MediaType.APPLICATION_JSON));
        edgeServer.expect(requestTo("https://registry.npmjs.org/@openai/codex/1.0.0"))
            .andRespond(withSuccess(("{\"pad\":\"" + "z".repeat(1_100_000) + "\"}").getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON));
        NpmRegistryCatalog edgeCatalog = new NpmRegistryCatalog(edgeBuilder);
        assertThat(edgeCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(edgeCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        assertThat(edgeCatalog.fetch(release)).isInstanceOf(TarballResult.Unavailable.class);
        edgeServer.verify();
    }

    private static String sriSha512(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-512").digest(bytes);
        return "sha512-" + Base64.getEncoder().encodeToString(digest);
    }
}
