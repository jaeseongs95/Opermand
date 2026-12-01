package io.github.jaeseongs95.opermand.web.presentation;

import java.util.Objects;

/**
 * AGPL-3.0-or-later section 13 corresponding source offer URL shared between the admin UI footer and MCP {@code instructions} (stage 4 design B-9).
 * Falls back to the public repository release tag URL when {@code BRIDGE_SOURCE_URL} is empty.
 */
public record SourceOffer(String url) {

    public static final String REPOSITORY_BASE = "https://github.com/jaeseongs95/Opermand";

    public SourceOffer {
        Objects.requireNonNull(url, "url");
        if (!url.startsWith("https://")) {
            throw new IllegalArgumentException("SourceOffer url must use https://");
        }
    }

    /** Resolves {@code configuredUrl} or defaults to the public repository tag URL for {@code projectVersion}. */
    public static SourceOffer resolve(String configuredUrl, String projectVersion) {
        if (configuredUrl != null && !configuredUrl.isBlank()) {
            return new SourceOffer(configuredUrl.trim());
        }
        String version = (projectVersion == null || projectVersion.isBlank()) ? "3.2.1" : projectVersion.trim();
        return new SourceOffer(REPOSITORY_BASE + "/tree/v" + version);
    }
}
