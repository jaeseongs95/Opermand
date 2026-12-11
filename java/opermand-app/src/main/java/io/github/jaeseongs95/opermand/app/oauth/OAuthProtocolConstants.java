package io.github.jaeseongs95.opermand.app.oauth;

/**
 * Shared OAuth 2.1 wire protocol tokens, prefixes, and audit actor labels.
 */
public final class OAuthProtocolConstants {

    public static final String GRANT_TYPE_AUTHORIZATION_CODE = "authorization_code";
    public static final String GRANT_TYPE_REFRESH_TOKEN = "refresh_token";
    public static final String RESPONSE_TYPE_CODE = "code";
    public static final String PKCE_METHOD_S256 = "S256";
    public static final String TOKEN_TYPE_BEARER = "Bearer";
    public static final String AUTH_METHOD_NONE = "none";
    public static final String ERROR_ACCESS_DENIED = "access_denied";

    public static final String CLIENT_ID_PREFIX = "oc_";
    public static final String CLIENT_SECRET_PREFIX = "ocs_";
    public static final String REFRESH_TOKEN_PREFIX = "ort_";

    public static final String ACTOR_SYSTEM = "system";
    public static final String ACTOR_CLIENT = "client";
    public static final String ACTOR_DCR = "dcr";
    public static final String SUBJECT_POLICY = "policy";
    public static final String DEFAULT_DCR_CLIENT_NAME = "Remote MCP Client";

    private OAuthProtocolConstants() {
    }
}
