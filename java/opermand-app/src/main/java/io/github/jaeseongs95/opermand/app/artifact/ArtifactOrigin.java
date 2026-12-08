package io.github.jaeseongs95.opermand.app.artifact;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.id.ArtifactUuid;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;

/** Whether an artifact is a plain transfer or a staged file with a public UUID, an owner and an operation key (2.x {@code purpose === 'staged'}). */
public sealed interface ArtifactOrigin permits ArtifactOrigin.Transfer, ArtifactOrigin.Staged {

    /** A transfer made for one operation, optionally attributed to an owner and idempotency key. */
    record Transfer(OwnerId owner, RequestKey operationKey) implements ArtifactOrigin {
        public Transfer() {
            this(null, null);
        }

        public Transfer(OwnerId owner) {
            this(owner, null);
        }
    }

    /** A staged file the owner may use in several actions. The pair (owner, operationKey) is unique. */
    record Staged(ArtifactUuid publicUuid, OwnerId owner, String operationKey) implements ArtifactOrigin {

        public Staged {
            Objects.requireNonNull(publicUuid, "publicUuid");
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(operationKey, "operationKey");
            if (operationKey.isBlank() || operationKey.length() > 128) {
                throw new IllegalArgumentException("operationKey must be 1 to 128 characters");
            }
        }
    }
}
