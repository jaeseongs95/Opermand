package io.github.jaeseongs95.opermand.domain.contract;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import java.util.Objects;

/**
 * Where the owner approves a request (public-contract.mjs:59, {@code approval}). {@code agentSelfApproval} is the contract's promise that an agent cannot approve
 * its own request and is always {@code false}; {@link #of} fills it.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApprovalData(String ownerUrl, boolean agentSelfApproval) {

    public ApprovalData {
        Objects.requireNonNull(ownerUrl, "ownerUrl");
        URI parsed = URI.create(ownerUrl);
        String scheme = parsed.getScheme();
        String host = parsed.getHost();
        if (!parsed.isAbsolute() || scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
            || host == null || host.isBlank()) {
            throw new IllegalArgumentException("ownerUrl must be an absolute http or https URI with a host");
        }
        if (agentSelfApproval) {
            throw new IllegalArgumentException("The contract promises agentSelfApproval is false");
        }
    }

    /** The approval data of an owner URL, with the promise of the contract filled in. */
    public static ApprovalData of(String ownerUrl) {
        return new ApprovalData(ownerUrl, false);
    }
}
