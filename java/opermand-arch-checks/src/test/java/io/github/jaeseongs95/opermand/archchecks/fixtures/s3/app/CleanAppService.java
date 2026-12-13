package io.github.jaeseongs95.opermand.archchecks.fixtures.s3.app;

/** Clean fixture for A-OAUTH-APP-ISOLATION: an {@code opermand-app} class outside {@code app.oauth} with no OAuth dependency. */
public class CleanAppService {

    public String status() {
        return "ready";
    }
}
