package io.github.jaeseongs95.opermand.server.lifecycle;

/** Port for initiating a supervised process restart. */
public interface RestartRequester {

    RestartOutcome requestRestart(RestartReason reason);
}
