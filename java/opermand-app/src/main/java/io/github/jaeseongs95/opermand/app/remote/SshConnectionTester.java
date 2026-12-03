package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;

/**
 * Performs a single authenticated SSH connection probe for a profile (including its jump chain if any)
 * and closes the temporary probe session immediately without opening an execution channel.
 */
public interface SshConnectionTester {

    /** Probes SSH reachability and authentication for {@code alias}. */
    ConnectionTestResult test(ProfileAlias alias);

    /** Outcome of an SSH connection probe. */
    sealed interface ConnectionTestResult permits ConnectionTestResult.Reachable, ConnectionTestResult.Unreachable {

        /** Authentication succeeded and the probe session was closed cleanly. */
        record Reachable(long latencyMs) implements ConnectionTestResult {
        }

        /** Probe failed with a sanitized stable cause code and non-secret summary message. */
        record Unreachable(String causeCode, String summary) implements ConnectionTestResult {

            public Unreachable {
                Objects.requireNonNull(causeCode, "causeCode");
                Objects.requireNonNull(summary, "summary");
            }
        }
    }
}
