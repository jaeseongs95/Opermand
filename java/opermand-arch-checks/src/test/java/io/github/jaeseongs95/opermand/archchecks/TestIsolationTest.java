package io.github.jaeseongs95.opermand.archchecks;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Case F-03: the test JVM that Gradle forks is isolated from the host session that started the build (the root build.gradle.kts sets it up for every module).
 * The agent session that runs the build has CLAUDE*, CODEX* ... variables and a real home folder; none of it may reach a test.
 */
@VeridgerKind("SEC")
class TestIsolationTest {

    private static final Pattern HOST_SESSION_VARIABLE = Pattern.compile(
        "(CLAUDE|CODEX|GEMINI|ANTHROPIC|OPENAI|BRIDGE_|PORTAL_|OPERMAND_|JEV_).*",
        Pattern.CASE_INSENSITIVE
    );

    @VeridgerCase("SSH_PORTAL-TC-SEC-0208")
    @Test
    void noHostSessionVariableReachesTheTest() {
        // System.getenv is allowed here: a JUnit test outside Spring checks the environment of the test JVM; A-ENV binds the product code.
        assertThat(System.getenv().keySet()).noneMatch(name -> HOST_SESSION_VARIABLE.matcher(name).matches());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0209")
    @Test
    void homeAndTemporaryFoldersLieInsideTheModuleBuildFolder() throws IOException {
        // System.getProperty and System.getenv are allowed in this class: a JUnit test outside Spring checks what Gradle's test JVM setup hands over; A-ENV binds the product code.
        Path isolated = Path.of(System.getProperty("user.dir")).resolve("build/isolated").toRealPath();
        for (String variable : List.of("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TEMP", "TMP", "TMPDIR")) {
            assertThat(System.getenv(variable)).as(variable).isNotNull();
            assertThat(Path.of(System.getenv(variable)).toRealPath()).as(variable).startsWith(isolated);
        }
        // System.getProperty is allowed here (see the first line of this method).
        assertThat(Path.of(System.getProperty("user.home")).toRealPath()).startsWith(isolated);
        assertThat(Path.of(System.getProperty("java.io.tmpdir")).toRealPath()).startsWith(isolated);
    }

    /** Git stops looking for a repository at the isolated folders and does not read the system configuration. */
    @VeridgerCase("SSH_PORTAL-TC-SEC-0210")
    @Test
    void gitIsKeptOutOfTheCheckoutAndTheSystemConfiguration() throws IOException {
        // System.getProperty and System.getenv are allowed in this class: a JUnit test outside Spring checks what Gradle's test JVM setup hands over; A-ENV binds the product code.
        Path isolated = Path.of(System.getProperty("user.dir")).resolve("build/isolated").toRealPath();
        assertThat(System.getenv("GIT_CEILING_DIRECTORIES")).isNotNull();
        assertThat(Path.of(System.getenv("GIT_CEILING_DIRECTORIES")).toRealPath()).isEqualTo(isolated);
        assertThat(System.getenv("GIT_CONFIG_NOSYSTEM")).isEqualTo("1");
    }

    /** The host's JAVA_TOOL_OPTIONS and JDK_JAVA_OPTIONS do not reach the test JVM (they could add -Xmx or -XX:ActiveProcessorCount to it). */
    @VeridgerCase("SSH_PORTAL-TC-SEC-0211")
    @Test
    void hostJavaOptionsDoNotReachTheTest() {
        // System.getenv is allowed here: a JUnit test outside Spring checks the environment of the test JVM; A-ENV binds the product code.
        assertThat(System.getenv().keySet()).noneMatch(name -> name.equalsIgnoreCase("JAVA_TOOL_OPTIONS") || name.equalsIgnoreCase("JDK_JAVA_OPTIONS"));
    }
    // The size of the test JVM (processors, heap) is checked by TestJvmSizeTest. None is fixed here.
}
