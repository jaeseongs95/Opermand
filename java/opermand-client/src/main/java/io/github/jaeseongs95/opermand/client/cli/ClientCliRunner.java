package io.github.jaeseongs95.opermand.client.cli;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.Objects;

import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Boots the non-web Spring context for {@link ClientMain} so CLI execution uses Spring Environment, Boot JsonMapper, and Clock.
 */
final class ClientCliRunner {

    private final PrintStream out;
    private final PrintStream err;
    private final InputStream in;

    ClientCliRunner(PrintStream out, PrintStream err, InputStream in) {
        this.out = Objects.requireNonNull(out, "out");
        this.err = Objects.requireNonNull(err, "err");
        this.in = Objects.requireNonNull(in, "in");
    }

    int run(String[] args) {
        Invocation invocation = new Invocation(args, out, err, in);
        SpringApplication application = new SpringApplication(ClientCliConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setLogStartupInfo(false);
        ApplicationContextInitializer<GenericApplicationContext> initializer =
            context -> context.registerBean(Invocation.class, () -> invocation);
        application.addInitializers(initializer);
        application.run(new String[0]).close();
        return invocation.exitCode();
    }

    static final class Invocation {
        private final String[] rawArgs;
        private final PrintStream out;
        private final PrintStream err;
        private final InputStream in;
        private int exitCode = 1;

        Invocation(String[] rawArgs, PrintStream out, PrintStream err, InputStream in) {
            this.rawArgs = rawArgs;
            this.out = out;
            this.err = err;
            this.in = in;
        }

        String[] rawArgs() {
            return rawArgs;
        }

        PrintStream out() {
            return out;
        }

        PrintStream err() {
            return err;
        }

        InputStream in() {
            return in;
        }

        void setExitCode(int exitCode) {
            this.exitCode = exitCode;
        }

        int exitCode() {
            return exitCode;
        }
    }
}
