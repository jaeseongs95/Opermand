package io.github.jaeseongs95.opermand.desktop.model;

import io.github.jaeseongs95.opermand.app.remote.CancelToken;

/**
 * Factory opening {@link RfbClientPort} connections to a host/port endpoint (typically a loopback SSH forward).
 */
public interface RfbClientFactory {

    RfbClientPort open(String host, int port, RfbSessionOptions options, CancelToken cancel);
}
