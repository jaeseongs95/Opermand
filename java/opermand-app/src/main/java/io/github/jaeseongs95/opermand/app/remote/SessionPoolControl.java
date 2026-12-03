package io.github.jaeseongs95.opermand.app.remote;

import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;

/**
 * Administrative control port over the live SSH session pool so target updates, disabling, or detaching
 * immediately retire cached SSH sessions for affected profiles without waiting for idle reaping.
 */
public interface SessionPoolControl {

    /** Retires and asynchronously closes any cached or in-flight session for {@code alias}. */
    void evict(ProfileAlias alias);
}
