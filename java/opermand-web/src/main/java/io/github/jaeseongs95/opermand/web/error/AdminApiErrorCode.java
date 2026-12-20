package io.github.jaeseongs95.opermand.web.error;

/**
 * HTTP-boundary refusal error codes emitted by admin REST endpoints via {@link io.github.jaeseongs95.opermand.web.presentation.AdminApiException}
 * or {@code application/problem+json} responses. Domain error codes live in {@code opermand-domain}
 * and web security filter codes live in {@code WebLayerErrorCode}.
 */
public enum AdminApiErrorCode {
    INVALID_JSON,
    JSON_REQUIRED,
    OWNER_REAUTH_REQUIRED,
    OPERATION_OBSERVATION_FAILED,
    SESSION_STORE_UNAVAILABLE,
    CAPACITY_BODY_TOO_LARGE,
    DESKTOP_BODY_TOO_LARGE,
    SELF_UPDATE_UNAVAILABLE,
    INVALID_ARTIFACT_ROUTE,
    INVALID_ARTIFACT_FIELDS,
    UNSUPPORTED_ARTIFACT_CONTENT_TYPE,
    ARTIFACT_AUTHORIZATION_CHANGED,
    ARTIFACT_REQUEST_TOO_LARGE,
    INVALID_TARGET_CONFIG,
    TARGET_BODY_TOO_LARGE,
    TARGET_NOT_FOUND,
    TARGET_ALREADY_EXISTS,
    TARGET_BUSY,
    PROFILE_IN_USE,
    TARGET_SECRET_ERROR,
    ENV_ACKNOWLEDGEMENT_REQUIRED,
    ENV_REVISION_CONFLICT,
    ENV_KEY_REMOVED,
    ENV_KEY_DISALLOWED,
    ENV_KEY_READ_ONLY,
    OAUTH_DISABLED,
    OAUTH_CLIENT_NOT_FOUND,
    OAUTH_CONNECTION_NOT_FOUND,
    OAUTH_CONSENT_CHANGED,
    OAUTH_FORCED_OFF,
    OAUTH_URLS_LOCKED,
    OAUTH_INVALID_URL,
    OAUTH_KEY_RING_UNAVAILABLE,
    OAUTH_SETTINGS_NOT_SAVED;

    public String wireCode() {
        return name();
    }
}
