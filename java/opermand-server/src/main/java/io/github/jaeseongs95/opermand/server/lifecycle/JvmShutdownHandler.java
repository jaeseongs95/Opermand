package io.github.jaeseongs95.opermand.server.lifecycle;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import io.github.jaeseongs95.opermand.server.lifecycle.service.WindowsServiceEntry;

/**
 * Default {@link ShutdownHandler} that closes the Spring context and, when JVM termination is enabled,
 * schedules teardown and {@link System#exit(int)} on an independent non-bean non-daemon {@link ThreadPoolTaskScheduler}
 * so closing Tomcat/Hikari never stops the scheduler or drops the JVM exit code from {@code 75} to {@code 0}.
 */
public final class JvmShutdownHandler implements ShutdownHandler {

    public static final long DEFAULT_SHUTDOWN_DELAY_MILLIS = 250L;
    public static final String THREAD_NAME_PREFIX = "opermand-shutdown-";

    private static final Logger LOG = LoggerFactory.getLogger(JvmShutdownHandler.class);

    private final ConfigurableApplicationContext context;
    private final Clock clock;
    private final boolean exitJvmOnShutdown;
    private final long shutdownDelayMillis;
    private final IntConsumer jvmExiter;
    private final AtomicBoolean initiated = new AtomicBoolean(false);

    public JvmShutdownHandler(ConfigurableApplicationContext context, Clock clock, boolean exitJvmOnShutdown) {
        this(context, clock, exitJvmOnShutdown, DEFAULT_SHUTDOWN_DELAY_MILLIS, System::exit);
    }

    public JvmShutdownHandler(
        ConfigurableApplicationContext context,
        Clock clock,
        boolean exitJvmOnShutdown,
        long shutdownDelayMillis,
        IntConsumer jvmExiter
    ) {
        this.context = Objects.requireNonNull(context, "context");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.exitJvmOnShutdown = exitJvmOnShutdown;
        if (shutdownDelayMillis < 0L) {
            throw new IllegalArgumentException("shutdownDelayMillis must be non-negative");
        }
        this.shutdownDelayMillis = shutdownDelayMillis;
        this.jvmExiter = Objects.requireNonNull(jvmExiter, "jvmExiter");
    }

    /** Returns {@code true} when this handler terminates the JVM after closing the Spring context. */
    public boolean isExitJvmOnShutdown() {
        return exitJvmOnShutdown;
    }

    @Override
    public void shutdown(int exitStatus) {
        if (!initiated.compareAndSet(false, true)) {
            return;
        }
        // Always run context teardown off the caller thread (e.g. Tomcat HTTP request thread) using an
        // independent non-bean scheduler so graceful shutdown never self-deadlocks waiting on the current
        // HTTP request and non-daemon shutdown completes cleanly even after container threads stop.
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix(THREAD_NAME_PREFIX);
        scheduler.setDaemon(!exitJvmOnShutdown);
        scheduler.initialize();
        scheduler.schedule(
            () -> runShutdown(exitStatus, scheduler),
            clock.instant().plusMillis(shutdownDelayMillis)
        );
    }

    private void runShutdown(int exitStatus, ThreadPoolTaskScheduler scheduler) {
        int code = exitStatus;
        try {
            code = SpringApplication.exit(context, () -> exitStatus);
            if (exitJvmOnShutdown) {
                LOG.info("Application context closed; terminating JVM with exit code {}", code);
            } else {
                LOG.info("Application context closed with exit code {}", code);
            }
        } catch (RuntimeException ex) {
            if (exitJvmOnShutdown) {
                LOG.error("Application context close failed during shutdown; terminating JVM with exit code {}", exitStatus, ex);
            } else {
                LOG.error("Application context close failed during shutdown (exit code {})", exitStatus, ex);
            }
        } finally {
            try {
                WindowsServiceEntry.stop(new String[0]);
                if (exitJvmOnShutdown) {
                    jvmExiter.accept(code);
                }
            } finally {
                scheduler.shutdown();
            }
        }
    }
}
