package io.github.jaeseongs95.opermand.server.assembly;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.ssh.profile.ProfileCatalog;
import io.github.jaeseongs95.opermand.ssh.testkit.EmbeddedSshServer;
import io.github.jaeseongs95.opermand.ssh.testkit.ScriptedCommand;
import io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits;

/**
 * The context of the full assembly tests: {@link SettingsAssembly} as the product has it (the real storage adapters over the embedded H2 database and real files, the real use
 * cases, the real dispatcher, the real SSH adapter, and every bound value of {@link SettingsAssembly}) with only the world around it made by the test: a MINA SSH server
 * in this JVM on a free loopback port with an SFTP root, the profile file that names it, the storage settings below a temporary folder, one target, and the path policy of the
 * test-server mode. The beans of the test are {@code @Primary} where {@link SettingsAssembly} has a bean of the same type (the targets, the path policy), so no bean is
 * overridden by name. The limits of the storage are small numbers a test can reach: a 100,000 byte budget, files of at most 10,000 bytes.
 */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import({FullAssemblyApplication.TestEnvironmentBeans.class, SettingsAssembly.class})
class FullAssemblyApplication {

    /** The login of the embedded server and the value of {@code SSH_MCP_PASSWORD} that {@code EnvironmentCredentialSource} reads (set in {@link FullAssemblyTest}). */
    static final String USER = "tester";
    static final String PASSWORD = "embedded-test-password";

    /** The command the server answers: its exact text, what it prints. */
    static final String COMMAND = "touch ok";
    static final String COMMAND_OUTPUT = "ok\n";

    @Configuration(proxyBeanMethods = false)
    static class TestEnvironmentBeans implements DisposableBean {

        private final List<Path> tempDirs = new CopyOnWriteArrayList<>();

        private Path createManagedTempDir(String prefix) throws IOException {
            Path dir = Files.createTempDirectory(prefix);
            tempDirs.add(dir);
            return dir;
        }

        @Override
        public void destroy() {
            for (Path dir : tempDirs) {
                deleteRecursivelyQuietly(dir);
            }
            tempDirs.clear();
        }

        private static void deleteRecursivelyQuietly(Path root) {
            if (!Files.exists(root)) {
                return;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // Best-effort test temp directory cleanup.
                    }
                });
            } catch (IOException ignored) {
                // Best-effort test temp directory cleanup.
            }
        }

        @Bean
        EmbeddedSshServer sshServer() throws IOException {
            Path root = createManagedTempDir("portal-full-sftp");
            return EmbeddedSshServer.builder().password(USER, PASSWORD).script(COMMAND, new ScriptedCommand.Exits(0, COMMAND_OUTPUT, "")).sftp(root).start();
        }

        @Bean
        StorageSettings testStorageSettings() throws IOException {
            Path base = createManagedTempDir("portal-full");
            return new StorageSettings(base.resolve("artifacts"), base.resolve("outputs"),
                new ArtifactLimits(100_000L, 10_000L, ArtifactLimits.CHUNK_BYTES, ArtifactLimits.UPLOAD_TTL, 0L), new StagingTimes(Duration.ofMinutes(10), Duration.ofHours(1)));
        }

        /**
         * The two profiles of the embedded server, in a profile file (the loader does not look at who may use it): the read-only one and the read-write one, both pinned to the host key of the server, both logging in with the password.
         */
        @Bean
        ConnectionFiles testConnectionFiles(EmbeddedSshServer server) throws IOException {
            Path folder = createManagedTempDir("portal-full-config");
            Path profiles = Files.writeString(folder.resolve("profiles.toml"), profileFile(server), StandardCharsets.UTF_8);
            return new ConnectionFiles(profiles, folder.resolve("known_hosts"));
        }
    }

    @Bean
    @Primary
    EmbeddedTargets embeddedTargets(ProfileCatalog catalog, Digester digester) {
        return new EmbeddedTargets(catalog, digester);
    }

    /** The test-server mode: the root rule is lifted, the files of the embedded server are below its SFTP root anyway. */
    @Bean
    @Primary
    FilePathPolicy testServerPathPolicy() {
        return (target, path) -> new PathPolicyDecision.Bypass();
    }

    private static String profileFile(EmbeddedSshServer server) {
        return profile(EmbeddedTargets.READ_PROFILE.value(), server, true) + profile(EmbeddedTargets.WRITE_PROFILE.value(), server, false);
    }

    private static String profile(String name, EmbeddedSshServer server, boolean readOnly) {
        return "[[profiles]]\n"
            + "name = \"" + name + "\"\n"
            + "host = \"" + server.host() + "\"\n"
            + "port = " + server.port() + "\n"
            + "user = \"" + USER + "\"\n"
            + "auth = \"password\"\n"
            + "trustedHostKey = \"" + server.hostKeyFingerprint() + "\"\n"
            + "readOnly = " + readOnly + "\n\n";
    }
}
