package io.github.jaeseongs95.opermand.app.cli;

import java.time.Instant;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliAction;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.id.Digest;
import io.github.jaeseongs95.opermand.domain.id.OperationId;

/**
 * What is stored of an operation of kind {@code AGENT_CLI} besides the operation row itself (the common part): the pinned release, the digest of the intent that the
 * owner approved, the time the plan expires and the status the target reported. The domain's {@code AgentCliRequest} is the intent that arrives; this is what the
 * store keeps of it.
 */
public record AgentCliInstallRecord(OperationId operationId, AgentCliProviderId provider, AgentCliAction action, AgentRelease release, Digest expectedInstallationRevision,
                                    String intentDigest, Instant planExpiresAt, RemoteStatus remote) {

    public AgentCliInstallRecord {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(release, "release");
        Objects.requireNonNull(expectedInstallationRevision, "expectedInstallationRevision");
        Objects.requireNonNull(intentDigest, "intentDigest");
        Objects.requireNonNull(planExpiresAt, "planExpiresAt");
        Objects.requireNonNull(remote, "remote");
        if (release.provider() != provider) {
            throw new IllegalArgumentException("The release is of another provider");
        }
        Digest.parsePrefixed(intentDigest);
    }
}
