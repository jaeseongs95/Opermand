package io.github.jaeseongs95.opermand.client.cli;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Entry point of {@code opermand-client.jar}.
 */
public final class ClientMain {

    private ClientMain() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        FileInputStream in = new FileInputStream(FileDescriptor.in);
        int exitCode = new ClientCliRunner(out, err, in).run(args);
        out.flush();
        err.flush();
        System.exit(exitCode);
    }
}
