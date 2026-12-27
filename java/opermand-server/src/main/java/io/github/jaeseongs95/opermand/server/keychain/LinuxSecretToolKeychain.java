package io.github.jaeseongs95.opermand.server.keychain;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.core.env.Environment;
import org.springframework.core.task.SimpleAsyncTaskExecutor;

import io.github.jaeseongs95.opermand.app.remote.KeychainCredentialProvider;
import io.github.jaeseongs95.opermand.app.remote.KeychainLookupResult;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;

/**
 * Linux freedesktop Secret Service keychain adapter invoking {@code secret-tool lookup service <s> account <a>}
 * with bounded timeout and output size, keeping zero external third-party dependencies.
 * Lives in {@code opermand-server} so {@code opermand-ssh} remains free of local OS process execution ({@code A-NO-LOCAL-PROCESS}).
 */
public final class LinuxSecretToolKeychain implements KeychainCredentialProvider {

    private static final long TIMEOUT_SECONDS = 5L;
    private static final int MAX_STDOUT_BYTES = 128 * 1024;
    private static final String DBUS_ENV = "DBUS_SESSION_BUS_ADDRESS";
    private static final Set<String> ALLOWED_CHILD_ENV_KEYS = Set.of(
        "PATH",
        "HOME",
        "USER",
        "LOGNAME",
        "XDG_RUNTIME_DIR",
        "XDG_DATA_DIRS",
        "XDG_CONFIG_HOME",
        "LANG",
        "DISPLAY",
        "WAYLAND_DISPLAY",
        "TMPDIR",
        DBUS_ENV
    );

    @FunctionalInterface
    interface CommandRunner {
        CommandOutput run(List<String> command, long timeoutSeconds) throws IOException, InterruptedException;
    }

    record CommandOutput(int exitCode, String stdout, boolean timedOut, boolean truncated) {
        CommandOutput(int exitCode, String stdout, boolean timedOut) {
            this(exitCode, stdout, timedOut, false);
        }
    }

    record BoundedOutput(String text, boolean truncated) {
    }

    private final Environment environment;
    private final boolean posixSupported;
    private final CommandRunner runner;

    private static final CommandRunner DEFAULT_RUNNER = LinuxSecretToolKeychain::runProcess;

    public LinuxSecretToolKeychain(Environment environment) {
        this(
            environment,
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
            DEFAULT_RUNNER
        );
    }

    LinuxSecretToolKeychain(Environment environment, boolean posixSupported, CommandRunner runner) {
        this.environment = Objects.requireNonNull(environment, "environment");
        this.posixSupported = posixSupported;
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    @Override
    public KeychainLookupResult lookup(String service, String account) {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(account, "account");
        if (isUnsafeAttributeValue(service) || isUnsafeAttributeValue(account)) {
            return new KeychainLookupResult.Unavailable("Invalid keychain attribute value");
        }
        if (!posixSupported) {
            return new KeychainLookupResult.Unavailable("Linux Secret Service requires a POSIX filesystem environment");
        }
        String dbus = environment.getProperty(DBUS_ENV);
        if (dbus == null || dbus.isBlank()) {
            return new KeychainLookupResult.Unavailable(DBUS_ENV + " is unset; Secret Service requires an unlocked user session D-Bus");
        }
        List<String> command = List.of("secret-tool", "lookup", "--", "service", service, "account", account);
        try {
            CommandOutput output = runWithDbus(command, dbus);
            if (output.timedOut()) {
                return new KeychainLookupResult.Unavailable("secret-tool timed out");
            }
            if (output.truncated()) {
                return new KeychainLookupResult.Unavailable("secret-tool output exceeded maximum allowed size (" + MAX_STDOUT_BYTES + " bytes)");
            }
            if (output.exitCode() == 1) {
                return new KeychainLookupResult.NotFound();
            }
            if (output.exitCode() != 0) {
                return new KeychainLookupResult.Unavailable("secret-tool exited with status " + output.exitCode());
            }
            String trimmed = stripTrailingNewlines(output.stdout());
            if (trimmed.isEmpty()) {
                return new KeychainLookupResult.NotFound();
            }
            return new KeychainLookupResult.Found(SecretValue.of(trimmed));
        } catch (IOException e) {
            return new KeychainLookupResult.Unavailable("secret-tool unavailable: " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new KeychainLookupResult.Unavailable("secret-tool lookup interrupted");
        }
    }

    private CommandOutput runWithDbus(List<String> command, String dbus)
            throws IOException, InterruptedException {
        if (runner == DEFAULT_RUNNER) {
            return runProcess(command, TIMEOUT_SECONDS, dbus);
        }
        return runner.run(command, TIMEOUT_SECONDS);
    }

    static boolean isUnsafeAttributeValue(String value) {
        if (value.isBlank() || value.charAt(0) == '-') {
            return true;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    static CommandOutput runProcess(List<String> command, long timeoutSeconds) throws IOException, InterruptedException {
        return runProcess(command, timeoutSeconds, null);
    }

    static CommandOutput runProcess(List<String> command, long timeoutSeconds, String dbusSessionBusAddress)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        scrubChildEnvironment(pb.environment(), dbusSessionBusAddress);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = pb.start();
        return runProcess(process, timeoutSeconds, _ -> { });
    }

    static CommandOutput runProcess(
            Process process,
            long timeoutSeconds,
            java.util.function.Consumer<CompletableFuture<BoundedOutput>> stdoutFutureObserver)
            throws IOException, InterruptedException {
        SimpleAsyncTaskExecutor drainExecutor = new SimpleAsyncTaskExecutor("secret-tool-");
        drainExecutor.setVirtualThreads(true);
        CompletableFuture<BoundedOutput> stdoutFuture = null;
        try {
            process.getOutputStream().close();
            // Drain stdout on a dedicated virtual thread before waitFor so secrets >64 KiB never deadlock the pipe or occupy commonPool.
            stdoutFuture = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = process.getInputStream()) {
                    return readBoundedOutput(in);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }, drainExecutor);
            stdoutFutureObserver.accept(stdoutFuture);
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                stdoutFuture.cancel(true);
                return new CommandOutput(-1, "", true, false);
            }
            BoundedOutput stdout = awaitStdout(stdoutFuture, timeoutSeconds);
            return new CommandOutput(process.exitValue(), stdout.text(), false, stdout.truncated());
        } finally {
            if (stdoutFuture != null && !stdoutFuture.isDone()) {
                stdoutFuture.cancel(true);
            }
            process.destroyForcibly();
            if (process.isAlive()) {
                try {
                    process.waitFor(2L, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static BoundedOutput awaitStdout(CompletableFuture<BoundedOutput> future, long timeoutSeconds)
            throws IOException, InterruptedException {
        try {
            return future.get(Math.max(1L, timeoutSeconds), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Error err) {
                throw err;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed reading secret-tool output", cause);
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IOException("Timed out draining secret-tool stdout", e);
        }
    }

    static String readBoundedUtf8(InputStream in) throws IOException {
        return readBoundedOutput(in).text();
    }

    static void scrubChildEnvironment(Map<String, String> env, String dbusSessionBusAddress) {
        env.keySet().removeIf(key -> {
            String upper = key.toUpperCase(Locale.ROOT);
            return !ALLOWED_CHILD_ENV_KEYS.contains(upper) && !upper.startsWith("LC_");
        });
        if (dbusSessionBusAddress != null && !dbusSessionBusAddress.isBlank()) {
            env.put(DBUS_ENV, dbusSessionBusAddress);
        }
    }

    static BoundedOutput readBoundedOutput(InputStream in) throws IOException {
        WipeableByteBuffer out = new WipeableByteBuffer();
        byte[] buf = new byte[4096];
        boolean truncated = false;
        try {
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                int remaining = MAX_STDOUT_BYTES - out.size();
                if (remaining > 0) {
                    int toWrite = Math.min(n, remaining);
                    out.write(buf, toWrite);
                    if (n > remaining) {
                        truncated = true;
                    }
                } else if (n > 0) {
                    truncated = true;
                }
                // Keep draining beyond MAX_STDOUT_BYTES until EOF so the child process cannot block on a full pipe.
            }
            return new BoundedOutput(out.toUtf8String(), truncated);
        } finally {
            out.wipe();
            Arrays.fill(buf, (byte) 0);
        }
    }

    static final class WipeableByteBuffer {
        static final int DEFAULT_INITIAL_CAPACITY = 4096;

        private byte[] buf;
        private int count;

        WipeableByteBuffer() {
            this(DEFAULT_INITIAL_CAPACITY);
        }

        WipeableByteBuffer(int initialCapacity) {
            if (initialCapacity <= 0) {
                throw new IllegalArgumentException("initialCapacity must be positive");
            }
            this.buf = new byte[initialCapacity];
        }

        int size() {
            return count;
        }

        byte[] backingArray() {
            return buf;
        }

        void write(byte[] src, int len) {
            if (len <= 0) {
                return;
            }
            ensureCapacity(count + len);
            System.arraycopy(src, 0, buf, count, len);
            count += len;
        }

        String toUtf8String() throws IOException {
            CharBuffer decoded = null;
            try {
                decoded = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buf, 0, count));
                return decoded.toString();
            } catch (CharacterCodingException ex) {
                throw new IOException("secret-tool output is not valid UTF-8", ex);
            } finally {
                if (decoded != null && decoded.hasArray()) {
                    Arrays.fill(decoded.array(), '\0');
                }
            }
        }

        void wipe() {
            Arrays.fill(buf, (byte) 0);
            count = 0;
        }

        private void ensureCapacity(int minCapacity) {
            if (minCapacity <= buf.length) {
                return;
            }
            int newCapacity = Math.max(minCapacity, buf.length * 2);
            byte[] oldBuf = buf;
            byte[] nextBuf = new byte[newCapacity];
            System.arraycopy(oldBuf, 0, nextBuf, 0, count);
            buf = nextBuf;
            Arrays.fill(oldBuf, (byte) 0);
        }
    }

    private static String stripTrailingNewlines(String value) {
        int end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
            end--;
        }
        return value.substring(0, end);
    }
}
