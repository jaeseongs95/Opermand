package io.github.jaeseongs95.opermand.domain.error;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/** Why an operation was not dispatched, a fixed vocabulary (2.x dispatch-failure.mjs:3; extended with CAPABILITY_UNSUPPORTED and INVALID_INPUT for SSH_PORTAL-D-0054). */
public enum DispatchReason {
    UNKNOWN, MAINTENANCE, REQUEST_STATE, AUTHORITY, INVALID_COMMAND, PRIVATE_PLAN, TARGET_CHANGED, POLICY_CHANGED, POLICY_DENIED, PLAN_EXPIRED, BUSY, QUEUE_FULL,
    CLAIM_FAILED, AUDIT_FAILED, PERSISTENCE_FAILED, CAPABILITY_UNSUPPORTED, INVALID_INPUT;

    @JsonValue
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
