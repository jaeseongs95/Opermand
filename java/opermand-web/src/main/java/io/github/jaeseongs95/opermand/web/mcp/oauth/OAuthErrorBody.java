package io.github.jaeseongs95.opermand.web.mcp.oauth;

/** RFC 6749 / RFC 7591 standard OAuth error JSON body (A-WEB compliant record DTO). */
public record OAuthErrorBody(String error) {
}
