package io.github.jaeseongs95.opermand.web.mcp.oauth;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** RFC 6749 / RFC 7591 standard OAuth error JSON body (A-WEB compliant record DTO). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OAuthErrorBody(
    String error,
    @JsonProperty("error_description") String errorDescription
) {
    public OAuthErrorBody(String error) {
        this(error, null);
    }
}
