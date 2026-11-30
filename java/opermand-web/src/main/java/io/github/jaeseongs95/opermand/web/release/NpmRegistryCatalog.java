package io.github.jaeseongs95.opermand.web.release;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Objects;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

import io.github.jaeseongs95.opermand.app.agentcli.AgentReleaseCatalog;
import io.github.jaeseongs95.opermand.app.agentcli.TarballResult;
import io.github.jaeseongs95.opermand.app.storage.PayloadRead;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;

/**
 * {@link AgentReleaseCatalog} backed by the npm registry over Spring {@link RestClient} (stage 4 design A.8, {@code S4-RL-01}).
 * Verifies registry {@code dist.integrity} and tarball {@code SHA-512} digest before returning {@link TarballResult.Fetched};
 * returns {@link TarballResult.Unavailable} on any missing metadata, integrity mismatch, or transport failure.
 */
public class NpmRegistryCatalog implements AgentReleaseCatalog {

    public static final String DEFAULT_REGISTRY_BASE_URL = "https://registry.npmjs.org";
    static final int MAX_TARBALL_BYTES = 64 * 1024 * 1024;
    private static final int MAX_METADATA_BYTES = 1024 * 1024;
    private static final String SRI_PREFIX = "sha512-";
    private static final int SHA512_BYTES = 64;

    private static final Logger LOG = LoggerFactory.getLogger(NpmRegistryCatalog.class);
    private static final JsonFactory JSON = new JsonFactory();

    private final RestClient restClient;
    private final String registryBaseUrl;
    private final UnaryOperator<String> tarballUrlMapper;

    public NpmRegistryCatalog(RestClient.Builder restClientBuilder) {
        this(Objects.requireNonNull(restClientBuilder, "restClientBuilder").build(), DEFAULT_REGISTRY_BASE_URL, UnaryOperator.identity());
    }

    public NpmRegistryCatalog(RestClient restClient, String registryBaseUrl) {
        this(restClient, registryBaseUrl, UnaryOperator.identity());
    }

    NpmRegistryCatalog(RestClient restClient, String registryBaseUrl, UnaryOperator<String> tarballUrlMapper) {
        this.restClient = Objects.requireNonNull(restClient, "restClient");
        this.registryBaseUrl = trimTrailingSlash(Objects.requireNonNull(registryBaseUrl, "registryBaseUrl"));
        this.tarballUrlMapper = Objects.requireNonNull(tarballUrlMapper, "tarballUrlMapper");
    }

    @Override
    public TarballResult fetch(AgentRelease release) {
        if (release == null) {
            return new TarballResult.Unavailable();
        }
        byte[] expectedDigest = decodeSriSha512(release.integrity());
        if (expectedDigest == null || !isHttpsUri(release.tarball())) {
            LOG.warn("Refusing agent release with invalid integrity or non-HTTPS tarball URL for {}@{}",
                release.packageName(), release.version());
            return new TarballResult.Unavailable();
        }

        try {
            DistMetadata metadata = fetchDistMetadata(release);
            if (metadata == null
                || !release.integrity().equals(metadata.integrity())
                || !release.tarball().equals(metadata.tarball())) {
                LOG.warn("Registry metadata missing or mismatched integrity/tarball for {}@{}",
                    release.packageName(), release.version());
                return new TarballResult.Unavailable();
            }

            byte[] tarballBytes = downloadTarball(release.tarball());
            if (tarballBytes == null || tarballBytes.length == 0) {
                return new TarballResult.Unavailable();
            }

            byte[] actualDigest = sha512(tarballBytes);
            if (!MessageDigest.isEqual(expectedDigest, actualDigest)) {
                LOG.warn("Downloaded tarball SHA-512 mismatch for {}@{}", release.packageName(), release.version());
                return new TarballResult.Unavailable();
            }

            return new TarballResult.Fetched(
                () -> new PayloadRead(Channels.newChannel(new ByteArrayInputStream(tarballBytes)), tarballBytes.length)
            );
        } catch (RestClientException | JacksonException | IOException | IllegalArgumentException ex) {
            LOG.warn("Failed to fetch release {}@{} from registry: {}",
                release.packageName(), release.version(), ex.getMessage());
            return new TarballResult.Unavailable();
        }
    }

    private DistMetadata fetchDistMetadata(AgentRelease release) throws IOException {
        URI metadataUri = URI.create(registryBaseUrl + "/" + release.packageName() + "/" + release.version());
        byte[] body = restClient.get()
            .uri(metadataUri)
            .accept(MediaType.APPLICATION_JSON)
            .exchange((req, res) -> {
                if (!res.getStatusCode().is2xxSuccessful()) {
                    return null;
                }
                return readBounded(res.getBody(), MAX_METADATA_BYTES);
            });
        if (body == null || body.length == 0) {
            return null;
        }
        return parseDistMetadata(body);
    }

    private byte[] downloadTarball(String tarballUrl) {
        String targetUrl = tarballUrlMapper.apply(tarballUrl);
        URI uri = URI.create(targetUrl);
        return restClient.get()
            .uri(uri)
            .exchange((req, res) -> {
                if (!res.getStatusCode().is2xxSuccessful()) {
                    return null;
                }
                return readBounded(res.getBody(), MAX_TARBALL_BYTES);
            });
    }

    private static DistMetadata parseDistMetadata(byte[] jsonBytes) throws IOException {
        String integrity = null;
        String tarball = null;
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), jsonBytes)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return null;
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("dist".equals(field) && value == JsonToken.START_OBJECT) {
                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                        String distField = parser.currentName();
                        JsonToken distVal = parser.nextToken();
                        if ("integrity".equals(distField) && distVal == JsonToken.VALUE_STRING) {
                            integrity = parser.getString();
                        } else if ("tarball".equals(distField) && distVal == JsonToken.VALUE_STRING) {
                            tarball = parser.getString();
                        } else {
                            parser.skipChildren();
                        }
                    }
                } else {
                    parser.skipChildren();
                }
            }
        }
        if (integrity == null || integrity.isBlank() || tarball == null || tarball.isBlank()) {
            return null;
        }
        return new DistMetadata(integrity.trim(), tarball.trim());
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16_384));
        byte[] buf = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buf)) >= 0) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] decodeSriSha512(String integrity) {
        if (integrity == null || !integrity.startsWith(SRI_PREFIX)) {
            return null;
        }
        String base64 = integrity.substring(SRI_PREFIX.length());
        try {
            byte[] decoded = Base64.getDecoder().decode(base64.getBytes(StandardCharsets.US_ASCII));
            if (decoded.length != SHA512_BYTES) {
                return null;
            }
            if (!Base64.getEncoder().encodeToString(decoded).equals(base64)) {
                return null;
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static byte[] sha512(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-512").digest(data);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-512 algorithm unavailable", ex);
        }
    }

    private static boolean isHttpsUri(String raw) {
        try {
            URI uri = URI.create(raw);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && !uri.getHost().isEmpty();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private record DistMetadata(String integrity, String tarball) {
    }
}
