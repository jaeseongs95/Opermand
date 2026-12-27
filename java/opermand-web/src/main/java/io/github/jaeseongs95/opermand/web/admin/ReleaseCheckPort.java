package io.github.jaeseongs95.opermand.web.admin;

import java.util.Objects;

/**
 * Extension port for {@code GET /api/version}. When no concrete release checker bean is registered,
 * the server admin assembly supplies the baseline unavailable fallback defined in {@code admin-routes.json}.
 */
public interface ReleaseCheckPort {

    String CURRENT_VERSION = "4.5.4";
    String DEFAULT_RELEASE_URL = "https://github.com/jaeseongs95/Opermand/releases";

    ReleaseStatusView check(boolean refresh);

    record ReleaseStatusView(
        String currentVersion,
        String latestVersion,
        boolean updateAvailable,
        ReleaseCheckStatus status,
        String releaseUrl,
        String publishedAt,
        long checkedAt,
        boolean selfUpdateSupported,
        String selfUpdateReason
    ) {
        public ReleaseStatusView {
            Objects.requireNonNull(status, "status");
        }

        public ReleaseStatusView(
            String currentVersion,
            String latestVersion,
            boolean updateAvailable,
            ReleaseCheckStatus status,
            String releaseUrl,
            String publishedAt,
            long checkedAt
        ) {
            this(currentVersion, latestVersion, updateAvailable, status, releaseUrl, publishedAt, checkedAt, false, "UNAVAILABLE");
        }

        public ReleaseStatusView withSelfUpdate(boolean supported, String reason) {
            return new ReleaseStatusView(
                currentVersion,
                latestVersion,
                updateAvailable,
                status,
                releaseUrl,
                publishedAt,
                checkedAt,
                supported,
                reason
            );
        }
    }
}
