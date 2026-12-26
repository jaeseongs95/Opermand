package io.github.jaeseongs95.opermand.web.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class ClientFingerprintTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3865")
    @Test
    @DisplayName("Classifies major browsers and operating systems while remaining immune to minor version bumps")
    void classifiesBrowsersAndOperatingSystems() {
        assertThat(ClientFingerprint.classify(null)).isEqualTo("Other / Other");

        MockHttpServletRequest blankReq = new MockHttpServletRequest();
        assertThat(ClientFingerprint.classify(blankReq)).isEqualTo("Other / Other");

        MockHttpServletRequest chromeWin = new MockHttpServletRequest();
        chromeWin.addHeader(HttpHeaders.USER_AGENT,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        assertThat(ClientFingerprint.classify(chromeWin)).isEqualTo("Chrome / Windows");
        assertThat(ClientFingerprint.fromRequest(chromeWin).family()).isEqualTo("Chrome / Windows");

        MockHttpServletRequest chromeWinUpdated = new MockHttpServletRequest();
        chromeWinUpdated.addHeader(HttpHeaders.USER_AGENT,
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.1.5 Safari/537.36");
        assertThat(ClientFingerprint.classify(chromeWinUpdated)).isEqualTo("Chrome / Windows");

        assertThat(ClientFingerprint.classifyUserAgent("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Edg/131.0"))
            .isEqualTo("Edge / macOS");
        assertThat(ClientFingerprint.classifyUserAgent("Mozilla/5.0 (X11; Linux x86_64; rv:130.0) Gecko/20100101 Firefox/130.0"))
            .isEqualTo("Firefox / Linux");
        assertThat(ClientFingerprint.classifyUserAgent("Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Safari/604.1"))
            .isEqualTo("Safari / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"))
            .isEqualTo("Safari / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPad; CPU OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"))
            .isEqualTo("Safari / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPod; CPU OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"))
            .isEqualTo("Safari / iOS");
        assertThat(ClientFingerprint.classifyUserAgent("CustomClient/1.0 (iPhone)"))
            .isEqualTo("Other / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/131.0.0.0 Mobile/15E148 Safari/604.1"))
            .isEqualTo("Chrome / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) FxiOS/130.0 Mobile/15E148 Safari/605.1.15"))
            .isEqualTo("Firefox / iOS");
        assertThat(ClientFingerprint.classifyUserAgent(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) EdgiOS/131.0 Mobile/15E148 Safari/605.1.15"))
            .isEqualTo("Edge / iOS");
        assertThat(ClientFingerprint.classifyUserAgent("Mozilla/5.0 (Linux; Android 14) OPR/80.0 Chrome/125.0"))
            .isEqualTo("Opera / Android");
        assertThat(ClientFingerprint.classifyUserAgent("Java-http-client/25")).isEqualTo("Java-HttpClient / Other");
        assertThat(ClientFingerprint.classifyUserAgent("curl/8.9.1")).isEqualTo("Curl / Other");
        assertThat(ClientFingerprint.classifyUserAgent("   ")).isEqualTo("Other / Other");

        // Long User-Agent strings are safely bounded to 512 chars
        String huge = "Mozilla/5.0 (Windows NT) " + "x".repeat(1000) + " Chrome/130.0";
        assertThat(ClientFingerprint.classifyUserAgent(huge)).isEqualTo("Other / Windows");
    }
}
