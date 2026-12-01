package io.github.jaeseongs95.opermand.app.audit;

import java.time.Instant;

/**
 * Port for aggregating repeated pre-auth or revoked-token refusals from the same source into a single streak row (stage 4 design B-4a, B-12, user decision U-2).
 * Implementations never delete rows and never throw on storage failure so a refusal response is never turned into a server error or bypass.
 */
public interface RefusalStreakLog {

    /**
     * Records one refusal from {@code sourceKey} with {@code subjectKey} at {@code at}. Extends an open streak within the 15-minute window or opens a new streak,
     * falling back to the global overflow source {@code *} when the per-minute new-row budget (60) is exceeded.
     */
    void record(RefusalStreakKind kind, String sourceKey, String subjectKey, Instant at);

    /** Closes any currently open streaks for {@code (kind, sourceKey)} as {@code DONE} after a successful authentication. */
    void closeOpen(RefusalStreakKind kind, String sourceKey, Instant at);
}
