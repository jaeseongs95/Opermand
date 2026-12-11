package io.github.jaeseongs95.opermand.app.audit;

import java.util.Objects;
import java.util.regex.Pattern;

import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;

/**
 * The subject an {@link AuditEvent} belongs to (stage 4 design B-12). Each {@link AuditAction} declares which {@link AuditSubjectKind} it requires and
 * {@link AuditEvent}'s constructor enforces that they match.
 */
public sealed interface AuditSubject permits AuditSubject.OperationSubject, AuditSubject.DeviceSubject, AuditSubject.TargetSubject, AuditSubject.OAuthSubject, AuditSubject.NoSubject {

    /** The kind of this subject. */
    AuditSubjectKind kind();

    /** The database subject identifier ({@code null} for {@link NoSubject}). */
    String subjectId();

    /** An audit event about an operation. */
    record OperationSubject(OperationId operationId) implements AuditSubject {

        public OperationSubject {
            Objects.requireNonNull(operationId, "operationId");
        }

        @Override
        public AuditSubjectKind kind() {
            return AuditSubjectKind.OPERATION;
        }

        @Override
        public String subjectId() {
            return operationId.value();
        }
    }

    /** An audit event about a device token. */
    record DeviceSubject(String deviceTokenId) implements AuditSubject {

        private static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9_.-]{1,48}");

        public DeviceSubject {
            Objects.requireNonNull(deviceTokenId, "deviceTokenId");
            if (!SHAPE.matcher(deviceTokenId).matches()) {
                throw new IllegalArgumentException("Invalid device token id for audit subject");
            }
        }

        @Override
        public AuditSubjectKind kind() {
            return AuditSubjectKind.DEVICE;
        }

        @Override
        public String subjectId() {
            return deviceTokenId;
        }
    }

    /** An audit event about a managed target server. */
    record TargetSubject(TargetId targetId) implements AuditSubject {

        public TargetSubject {
            Objects.requireNonNull(targetId, "targetId");
        }

        @Override
        public AuditSubjectKind kind() {
            return AuditSubjectKind.TARGET;
        }

        @Override
        public String subjectId() {
            return targetId.value();
        }
    }

    /** An audit event about an OAuth 2.1 client, token family, signing key, or runtime policy. */
    record OAuthSubject(String oauthSubjectId) implements AuditSubject {

        private static final Pattern SHAPE = Pattern.compile("[A-Za-z0-9_.-]{1,48}");

        public OAuthSubject {
            Objects.requireNonNull(oauthSubjectId, "oauthSubjectId");
            if (!SHAPE.matcher(oauthSubjectId).matches()) {
                throw new IllegalArgumentException("Invalid OAuth id for audit subject");
            }
        }

        @Override
        public AuditSubjectKind kind() {
            return AuditSubjectKind.OAUTH;
        }

        @Override
        public String subjectId() {
            return oauthSubjectId;
        }
    }

    /** An audit event with no operation, device, target, or OAuth subject (for example {@code files stat}). */
    record NoSubject() implements AuditSubject {

        @Override
        public AuditSubjectKind kind() {
            return AuditSubjectKind.NONE;
        }

        @Override
        public String subjectId() {
            return null;
        }
    }
}
