package io.github.jaeseongs95.opermand.server.keychain;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.core.env.Environment;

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

    @FunctionalInterface
    interface CommandRunner {
        CommandOutput run(List<String> command, long timeoutSeconds) throws IOException, InterruptedException;
    }

    record CommandOutput(int exitCode, String stdout, boolean timedOut) {
    }

    private final Environment environment;
    private final boolean posixSupported;
    private final CommandRunner runner;

    public LinuxSecretToolKeychain(Environment environment) {
        this(
            environment,
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
            LinuxSecretToolKeychain::runProcess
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
        if (!isSafeAttributeValue(service) || !isSafeAttributeValue(account)) {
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
            CommandOutput output = runner.run(command, TIMEOUT_SECONDS);
            if (output.timedOut()) {
                return new KeychainLookupResult.Unavailable("secret-tool timed out");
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

    static boolean isSafeAttributeValue(String value) {
        if (value.isBlank() || value.charAt(0) == '-') {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    static CommandOutput runProcess(List<String> command, long timeoutSeconds) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = pb.start();
        try {
            process.getOutputStream().close();
            // Drain stdout concurrently before waitFor so secrets or chatter >64 KiB never deadlock the pipe buffer.
            CompletableFuture<String> stdoutFuture = CompletableFuture.supplyAsync(() -> {
                try (InputStream in = process.getInputStream()) {
                    return readBoundedUtf8(in);
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            });
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                stdoutFuture.cancel(true);
                return new CommandOutput(-1, "", true);
            }
            String stdout = awaitStdout(stdoutFuture, timeoutSeconds);
            return new CommandOutput(process.exitValue(), stdout, false);
        } finally {
            process.destroyForcibly();
        }
    }

    private static String awaitStdout(CompletableFuture<String> future, long timeoutSeconds) throws IOException, InterruptedException {
        try {
            return future.get(Math.max(1L, timeoutSeconds), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed reading secret-tool output", e.getCause());
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IOException("Timed out draining secret-tool stdout", e);
        }
    }

    static String readBoundedUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                break;
            }
            int remaining = MAX_STDOUT_BYTES - out.size();
            if (remaining > 0) {
                out.write(buf, 0, Math.min(n, remaining));
            }
            // Keep draining beyond MAX_STDOUT_BYTES until EOF so the child process cannot block on a full pipe.
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String stripTrailingNewlines(String value) {
        int end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
            end--;
        }
        return value.substring(0, end);
    }
}
