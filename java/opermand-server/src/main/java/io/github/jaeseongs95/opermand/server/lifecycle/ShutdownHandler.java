package io.github.jaeseongs95.opermand.server.lifecycle;

/** Callback invoked to close the application context gracefully and exit the JVM with the chosen status code. */
@FunctionalInterface
public interface ShutdownHandler {

    void shutdown(int exitStatus);
}
