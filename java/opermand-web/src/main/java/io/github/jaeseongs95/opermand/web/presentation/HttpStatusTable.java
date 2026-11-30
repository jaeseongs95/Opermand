package io.github.jaeseongs95.opermand.web.presentation;

import java.util.Objects;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.domain.error.ArtifactErrorCode;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionErrorCode;
import io.github.jaeseongs95.opermand.domain.error.HistoryErrorCode;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.TransferErrorCode;

/**
 * Exhaustive HTTP status table for every {@link ErrorCode} constant across all 8 sealed categories (stage 4 design B-7, S4-ER-02).
 * Uses complete {@code switch} expressions so adding any new enum constant without an explicit status fails compilation.
 */
@Component
public class HttpStatusTable {

    public HttpStatus statusFor(ErrorCode code) {
        Objects.requireNonNull(code, "code");
        return switch (code) {
            case RequestErrorCode c -> statusForRequest(c);
            case OperationErrorCode c -> statusForOperation(c);
            case ArtifactErrorCode c -> statusForArtifact(c);
            case HistoryErrorCode c -> statusForHistory(c);
            case CapacityErrorCode c -> statusForCapacity(c);
            case DesktopErrorCode c -> statusForDesktop(c);
            case TransferErrorCode c -> statusForTransfer(c);
            case ExecutionErrorCode c -> statusForExecution(c);
        };
    }

    private HttpStatus statusForRequest(RequestErrorCode code) {
        return switch (code) {
            case OPERATION_INPUT_REQUIRED, OPERATION_LOOKUP_REQUIRED, OPERATION_SELECTOR_REQUIRED, OUTPUT_READ_NOT_REQUESTED,
                FILE_ACTION_INPUT_REQUIRED, INVALID_OPERATION_INPUT, INVALID_COMMAND_CONTEXT -> HttpStatus.BAD_REQUEST;
            case COMMAND_CONTEXT_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case COMMAND_CONTEXT_CONTAINS_SECRET, SOURCE_CREDENTIAL_MATERIAL, SOURCE_ARGUMENTS_SENSITIVE, SOURCE_WORKDIR_SENSITIVE,
                READ_COMMAND_REQUIRES_APPROVAL, REQUEST_REFUSED -> HttpStatus.FORBIDDEN;
            case OPERATION_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case OPERATION_INPUT_CONFLICT, OUTPUT_BINDING_CONFLICT, FILE_ACTION_INPUT_CONFLICT, OPERATION_KEY_CONFLICT,
                TARGET_REVISION_CONFLICT, POLICY_REVISION_CONFLICT, READ_COMMAND_BUSY, READ_COMMAND_NOT_STARTED,
                READ_COMMAND_EXECUTION_UNKNOWN, TARGET_CAPABILITY_UNSUPPORTED -> HttpStatus.CONFLICT;
            case OPERATIONS_UNAVAILABLE, OPAQUE_FILES_UNAVAILABLE, TARGET_UNAVAILABLE, OPERATION_ACCEPTANCE_NOT_CONFIRMED,
                MAINTENANCE, MAINTENANCE_ACTIVE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    private HttpStatus statusForOperation(OperationErrorCode code) {
        return switch (code) {
            case INVALID_OPERATION_RECORD, INVALID_OPERATION_REQUEST_KEY, INVALID_OPERATION_OBSERVER, INVALID_OPERATION_FILTER,
                INVALID_OPERATION_LIMIT, INVALID_OPERATION_STATE, INVALID_OPERATION_CLAIM_LIMIT, INVALID_OPERATION_PORT -> HttpStatus.BAD_REQUEST;
            case OPERATION_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case OPERATION_VERSION_CONFLICT, OPERATION_CONTRACT_IMMUTABLE, INVALID_OPERATION_TRANSITION,
                OPERATION_PRESERVATION_NOT_IDLE, OUTPUT_VERSION_CONFLICT, OPERATION_OBSERVER_ABORTED -> HttpStatus.CONFLICT;
            case OPERATION_QUEUE_FULL, OPERATION_RECONCILIATION_CAPACITY, OPERATION_ADMISSION_CLOSED,
                OPERATION_OBSERVER_CAPACITY, OPERATION_CAPACITY -> HttpStatus.SERVICE_UNAVAILABLE;
            case OPERATION_NOTIFICATION_FAILED, OPERATION_STORE_FAILED, OPERATION_OUTCOME_PERSISTENCE_FAILED,
                OPERATION_DISPATCH_PERSISTENCE_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private HttpStatus statusForArtifact(ArtifactErrorCode code) {
        return switch (code) {
            case ARTIFACT_INVALID_CHUNK, ARTIFACT_INVALID_FILENAME, ARTIFACT_INVALID_HASH, ARTIFACT_SEQUENCE_OR_SIZE,
                ARTIFACT_WRONG_PROTOCOL, ARTIFACT_INVALID_RANGE, INVALID_OPERATION_KEY, INVALID_FILE_NAME, INVALID_FILE_SIZE,
                INVALID_FILE_HASH, INVALID_ARTIFACT_CHUNK, INVALID_FILE_FLAG, INVALID_REMOTE_PATH -> HttpStatus.BAD_REQUEST;
            case ARTIFACT_PERMISSION_DENIED -> HttpStatus.FORBIDDEN;
            case ARTIFACT_UNKNOWN, ARTIFACT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case ARTIFACT_NOT_WRITABLE, ARTIFACT_STALE_TARGET, ARTIFACT_ALREADY_SUBMITTED, ARTIFACT_REQUEST_UNAVAILABLE,
                ARTIFACT_NOT_READY, ARTIFACT_BINDING_OR_RETENTION, ARTIFACT_CHANGED, ARTIFACT_INCOMPLETE, ARTIFACT_BUSY,
                ARTIFACT_CHUNK_CONFLICT, STAGED_FILE_CONSUMED, STAGED_FILE_CHANGED, OPAQUE_ADMISSION_BUSY, OPAQUE_ACTION_CONFLICT,
                OPAQUE_ACTION_RECONCILIATION_REQUIRED -> HttpStatus.CONFLICT;
            case ARTIFACT_INCOMPLETE_OR_EXPIRED, ARTIFACT_EXPIRED, STAGED_FILE_EXPIRED -> HttpStatus.GONE;
            case ARTIFACT_LIMIT, FILE_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case ARTIFACT_HASH_MISMATCH, CHUNK_HASH_MISMATCH -> HttpStatus.UNPROCESSABLE_CONTENT;
            case ARTIFACT_READ_UNAVAILABLE, ARTIFACT_MAINTENANCE, ARTIFACT_TARGET_VERIFIER_UNAVAILABLE,
                OPAQUE_FILES_CLOSED -> HttpStatus.SERVICE_UNAVAILABLE;
            case ARTIFACT_STORAGE_IO_ERROR, ARTIFACT_STORAGE_UNSAFE, ARTIFACT_INTERNAL_ERROR -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private HttpStatus statusForHistory(HistoryErrorCode code) {
        return switch (code) {
            case HISTORY_INVALID_RANGE, HISTORY_INVALID_FIELDS, HISTORY_INVALID_FILTER, HISTORY_INVALID_CURSOR,
                HISTORY_AMBIGUOUS_REQUEST -> HttpStatus.BAD_REQUEST;
            case HISTORY_SEARCH_TOO_LARGE, HISTORY_ENTRY_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case HISTORY_ENTRY_CHANGED -> HttpStatus.CONFLICT;
            case HISTORY_METADATA_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    private HttpStatus statusForCapacity(CapacityErrorCode code) {
        return switch (code) {
            case INVALID_CAPACITY_STATE, INVALID_CAPACITY_TARGETS, INVALID_CAPACITY_TARGET, INVALID_CAPACITY_FIELDS -> HttpStatus.BAD_REQUEST;
            case UNKNOWN_CAPACITY_TARGET -> HttpStatus.NOT_FOUND;
            case CAPACITY_REVISION_CONFLICT -> HttpStatus.CONFLICT;
            case REQUEST_QUEUE_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case REQUEST_QUEUE_CLOSED, REQUEST_WAIT_LIMIT, REQUEST_ABORTED, REQUEST_QUEUE_FULL,
                EXECUTION_QUEUE_FULL, REQUEST_CAPACITY_EXCEEDED -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    private HttpStatus statusForDesktop(DesktopErrorCode code) {
        return switch (code) {
            case DESKTOP_INVALID_CLEANUP_RECEIPT, DESKTOP_INVALID_PROVIDER, DESKTOP_INVALID_BINDING, DESKTOP_INVALID_FRAME,
                DESKTOP_INVALID_CONFIG, DESKTOP_INVALID_INPUT, DESKTOP_NATIVE_INVALID_CHANNEL, DESKTOP_INVALID_CHANNEL,
                DESKTOP_RDP_INVALID_TUNNEL, DESKTOP_RDP_INVALID_SESSION, DESKTOP_KEY_LIMIT, DESKTOP_FRAME_LIMIT,
                DESKTOP_WIRE_LIMIT -> HttpStatus.BAD_REQUEST;
            case DESKTOP_NOT_AUTHORIZED, DESKTOP_OWNER_AUTH_REQUIRED, DESKTOP_AUTH_FAILED,
                DESKTOP_AUTH_REQUIRED -> HttpStatus.FORBIDDEN;
            case DESKTOP_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case DESKTOP_EXPIRED, DESKTOP_CLOSED -> HttpStatus.GONE;
            case DESKTOP_NOT_READY, DESKTOP_STALE_LEASE, DESKTOP_BUSY, DESKTOP_STALE_FRAME, DESKTOP_INPUT_SEQUENCE,
                DESKTOP_INPUT_CONFLICT, DESKTOP_OBSERVE_UNSUPPORTED, DESKTOP_INPUT_UNSUPPORTED, DESKTOP_OPEN_CONFLICT,
                DESKTOP_RESOURCE_BUSY, DESKTOP_INVALID_STATE, DESKTOP_STALE_TARGET, DESKTOP_UNSUPPORTED_RFB_VERSION,
                DESKTOP_UNSUPPORTED_SECURITY, DESKTOP_UNSUPPORTED_MESSAGE, DESKTOP_UNSUPPORTED_ENCODING,
                DESKTOP_UNSTABLE_GEOMETRY, DESKTOP_SESSION_QUERY_UNSUPPORTED, DESKTOP_RDP_NATIVE_CAPABILITY_MISMATCH,
                DESKTOP_RDP_IDENTITY_UNVERIFIED, DESKTOP_SESSION_BINDING_UNVERIFIED -> HttpStatus.CONFLICT;
            case DESKTOP_CLOSE_TIMEOUT, DESKTOP_START_TIMEOUT, DESKTOP_TIMEOUT, DESKTOP_WRITE_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case DESKTOP_CAPACITY, DESKTOP_BACKEND_UNAVAILABLE, DESKTOP_CAPTURE_UNAVAILABLE, DESKTOP_UNAVAILABLE,
                DESKTOP_NOT_CONFIGURED, DESKTOP_TUNNEL_UNAVAILABLE, DESKTOP_RDP_CLIENT_UNAVAILABLE, DESKTOP_RDP_NATIVE_MISSING,
                DESKTOP_RDP_CREDENTIAL_UNAVAILABLE, DESKTOP_AUTH_BROKER_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case DESKTOP_RELEASE_FAILED, DESKTOP_CLOSE_FAILED, DESKTOP_TRANSPORT_CLOSED, DESKTOP_CLEANUP_FAILED,
                DESKTOP_RDP_NATIVE_MANIFEST, DESKTOP_RDP_NATIVE_HASH_MISMATCH, DESKTOP_RDP_NATIVE_PROBE_FAILED,
                DESKTOP_RDP_INPUT_DETACH_UNKNOWN, DESKTOP_RDP_DISPLAY_CLEANUP_FAILED, DESKTOP_RDP_TUNNEL_CLEANUP_FAILED,
                DESKTOP_RDP_OPEN_FAILED, DESKTOP_TRANSPORT_FAILED, DESKTOP_TUNNEL_CLEANUP_UNKNOWN,
                DESKTOP_SESSION_QUERY_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private HttpStatus statusForTransfer(TransferErrorCode code) {
        return switch (code) {
            case INVALID_REQUEST, UNSAFE_PATH, PATH_OUTSIDE_ALLOWED_ROOT, UNSAFE_ANCESTOR, UNSUPPORTED_ACE,
                SECURITY_DESCRIPTOR_TOO_LARGE, WINDOWS_COMMAND_TOO_LARGE -> HttpStatus.BAD_REQUEST;
            case PERMISSION_DENIED, UNTRUSTED_OWNER, MISSING_DACL, UNTRUSTED_WRITER -> HttpStatus.FORBIDDEN;
            case PARENT_NOT_FOUND, FILE_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case DESTINATION_EXISTS, FILE_CHANGED, PATH_POLICY_UNSUPPORTED -> HttpStatus.CONFLICT;
            case STAGING_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case INSTALL_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }

    private HttpStatus statusForExecution(ExecutionErrorCode code) {
        return switch (code) {
            case ARTIFACT_QUOTA -> HttpStatus.INSUFFICIENT_STORAGE;
            case ARTIFACT_STORAGE_FULL -> HttpStatus.INSUFFICIENT_STORAGE;
            case OUTPUT_CAPACITY -> HttpStatus.CONTENT_TOO_LARGE;
            case SSH_CONNECT_FAILED, SSH_CHANNEL_OPEN_FAILED -> HttpStatus.BAD_GATEWAY;
            case SSH_EXECUTION_FAILED, OUTPUT_CAPTURE_FAILED, OPERATION_FAILED -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
