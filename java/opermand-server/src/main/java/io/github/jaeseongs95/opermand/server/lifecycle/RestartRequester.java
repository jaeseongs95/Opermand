package io.github.jaeseongs95.opermand.server.lifecycle;

/** Port for initiating a supervised process restart (stage 4 design A.10, S4-RS-01,02,07,08). */
public interface RestartRequester {

    RestartOutcome requestRestart(RestartReason reason);
}
