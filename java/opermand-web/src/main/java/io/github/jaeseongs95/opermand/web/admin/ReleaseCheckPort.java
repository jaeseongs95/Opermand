package io.github.jaeseongs95.opermand.web.admin;

/**
 * Extension port for {@code GET /api/version} (U6 / U9). When no concrete U9 release checker bean is registered,
 * {@link AdminApiConfiguration} supplies the baseline unavailable fallback defined in {@code admin-routes.json}.
 */
public interface ReleaseCheckPort {

    String DEFAULT_RELEASE_URL = "https://github.com/jaeseongs95/Opermand/releases";

    ReleaseStatusView check(boolean refresh);

    record ReleaseStatusView(
        String currentVersion,
        String latestVersion,
        boolean updateAvailable,
        String status,
        String releaseUrl,
        String publishedAt,
        long checkedAt
    ) {
    }
}
