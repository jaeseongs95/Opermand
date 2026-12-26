package io.github.jaeseongs95.opermand.ssh.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import io.github.jaeseongs95.opermand.app.remote.CredentialLookup;
import io.github.jaeseongs95.opermand.app.remote.CredentialMiss;
import io.github.jaeseongs95.opermand.app.remote.CredentialPart;
import io.github.jaeseongs95.opermand.app.remote.ProfileLookup;
import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.ssh.session.JumpResolution;
import io.github.jaeseongs95.opermand.ssh.session.ProxyJumpResolver;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The credentials of a profile from the {@code SSH_MCP_*} settings (vendor rules EV-01 to EV-13, cases VR-375 to VR-403 of vendor-ssh-mcp-rules.md, section 4.3). The
 * environment is a Spring {@link StandardEnvironment} that holds only the values of the test (no variable of the machine), the profiles come from a real profile file, and the
 * keys are real files in a temporary folder. The expectations were traced from vendor config/credential-resolver.js before the first run.
 */
@VeridgerKind("SEC")
@org.junit.jupiter.api.parallel.ResourceLock("logback")
class EnvironmentCredentialSourceTest {

    private static final ValidatorFactory VALIDATOR_FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

    @AfterAll
    static void closeValidatorFactory() {
        VALIDATOR_FACTORY.close();
    }

    @TempDir
    Path directory;

    private final TomlProfileLoader loader = new TomlProfileLoader(VALIDATOR);

    private StandardEnvironment environment(Map<String, String> values) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("test", new HashMap<>(values)));
        return environment;
    }

    /** A TOML literal string (no escapes), so that a Windows path can be written as it is. */
    private String literal(Path path) {
        return "'" + path + "'";
    }

    private Path file(String name, String text) throws IOException {
        Path file = directory.resolve(name);
        Files.createDirectories(file.getParent());
        TestFiles.privateFiles().createPrivateFile(file);
        return Files.writeString(file, text, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
    }

    /** Loads a file with the one profile {@code aws-local} that has the keys of {@code profileKeys}, and resolves its credential from the values. */
    private CredentialLookup resolve(String profileKeys, Map<String, String> values) throws IOException {
        Path config = Files.writeString(directory.resolve("config-aws-local.toml"), "[[profiles]]\nname = \"aws-local\"\nhost = \"h\"\nuser = \"u\"\n"
            + profileKeys + "\n");
        ProfileCatalog catalog = loader.load(config);
        ProfileEntry entry = catalog.entries().getFirst();
        return new EnvironmentCredentialSource(environment(values), catalog).resolve(entry.alias(), entry.connection());
    }

    private String revealed(SecretValue secret) {
        return new String(secret.reveal());
    }

    private SshCredential.Password passwordOf(CredentialLookup lookup) {
        assertThat(lookup).isInstanceOf(CredentialLookup.Resolved.class);
        assertThat(((CredentialLookup.Resolved) lookup).credential()).isInstanceOf(SshCredential.Password.class);
        return (SshCredential.Password) ((CredentialLookup.Resolved) lookup).credential();
    }

    private SshCredential.PrivateKey keyOf(CredentialLookup lookup) {
        assertThat(lookup).isInstanceOf(CredentialLookup.Resolved.class);
        assertThat(((CredentialLookup.Resolved) lookup).credential()).isInstanceOf(SshCredential.PrivateKey.class);
        return (SshCredential.PrivateKey) ((CredentialLookup.Resolved) lookup).credential();
    }

    private List<CredentialMiss> missesOf(CredentialLookup lookup) {
        assertThat(lookup).isInstanceOf(CredentialLookup.Missing.class);
        return ((CredentialLookup.Missing) lookup).misses();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0795")
    @Test
    @DisplayName("VR-375: the prefix of the profile aws-local is SSH_MCP_AWS_LOCAL")
    void theCredentialPrefixIsTheUpperCaseName() {
        assertThat(CredentialPrefix.of("aws-local").value()).isEqualTo("SSH_MCP_AWS_LOCAL");
        assertThat(CredentialPrefix.of("aws-local").variable("PASSWORD")).isEqualTo("SSH_MCP_AWS_LOCAL_PASSWORD");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0796")
    @ParameterizedTest(name = "VR-376: the name {0} gives the prefix {1}")
    @CsvSource({"a--b,SSH_MCP_A__B", "my.host_1,SSH_MCP_MY_HOST_1", "a b,SSH_MCP_A_B", "ß,SSH_MCP_SS"})
    @DisplayName("VR-376")
    void everyCharacterThatIsNotALetterOrDigitIsAnUnderscore(String name, String expected) {
        assertThat(CredentialPrefix.of(name).value()).isEqualTo(expected);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0797")
    @Test
    @DisplayName("VR-377: the password variable of the profile wins over the global one")
    void theProfilePasswordWins() throws IOException {
        CredentialLookup lookup = resolve("auth = \"password\"", Map.of("SSH_MCP_AWS_LOCAL_PASSWORD", "p1", "SSH_MCP_PASSWORD", "p2"));

        assertThat(revealed(passwordOf(lookup).password())).isEqualTo("p1");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0798")
    @Test
    @DisplayName("VR-378: the global password is used when the profile has none")
    void theGlobalPasswordIsTheFallback() throws IOException {
        assertThat(revealed(passwordOf(resolve("auth = \"password\"", Map.of("SSH_MCP_PASSWORD", "p2"))).password())).isEqualTo("p2");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0799")
    @Test
    @DisplayName("VR-379: an empty variable of the profile is no variable, so the global password is used")
    void anEmptyVariableCountsAsNone() throws IOException {
        CredentialLookup lookup = resolve("auth = \"password\"", Map.of("SSH_MCP_AWS_LOCAL_PASSWORD", "", "SSH_MCP_PASSWORD", "p2"));

        assertThat(revealed(passwordOf(lookup).password())).isEqualTo("p2");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0800")
    @Test
    @DisplayName("VR-380: the sudo password variables are not read (2.x never used them): they neither make a password nor take its place")
    void theSudoPasswordIsNotRead() throws IOException {
        Map<String, String> values = Map.of("SSH_MCP_AWS_LOCAL_SUDO_PASSWORD", "s1", "SSH_MCP_SUDO_PASSWORD", "s2");

        assertThat(missesOf(resolve("auth = \"password\"", values))).extracting(CredentialMiss::place).containsExactly("SSH_MCP_AWS_LOCAL_PASSWORD",
            "SSH_MCP_PASSWORD");
        assertThat(revealed(passwordOf(resolve("auth = \"password\"", Map.of("SSH_MCP_PASSWORD", "p", "SSH_MCP_SUDO_PASSWORD", "s2"))).password())).isEqualTo("p");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0801")
    @Test
    @DisplayName("VR-381: the passphrase variable of the profile wins over the global one, and the global one is the fallback")
    void thePassphraseFollowsTheSameOrder() throws IOException {
        Path key = file("keys/id", "PRIVATE KEY TEXT\n");
        String keyRef = "auth = \"key\"\nkeyRef = " + literal(key);

        SshCredential.PrivateKey own = keyOf(resolve(keyRef, Map.of("SSH_MCP_AWS_LOCAL_PASSPHRASE", "f1", "SSH_MCP_PASSPHRASE", "f2")));
        SshCredential.PrivateKey global = keyOf(resolve(keyRef, Map.of("SSH_MCP_PASSPHRASE", "f2")));
        SshCredential.PrivateKey none = keyOf(resolve(keyRef, Map.of()));

        assertThat(own.passphrase()).isEqualTo(Setting.given(SecretValue.of("f1")));
        assertThat(global.passphrase()).isEqualTo(Setting.given(SecretValue.of("f2")));
        assertThat(none.passphrase().isGiven()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0802")
    @Test
    @DisplayName("VR-382, VR-383, VR-384: the key file is the keyRef of the profile, then SSH_MCP_<PROFILE>_KEY, then SSH_MCP_KEY")
    void theKeyFileComesFromThreePlaces() throws IOException {
        Path a = file("keys/a", "key a\n");
        Path b = file("keys/b", "key b\n");
        Path c = file("keys/c", "key c\n");
        Map<String, String> values = Map.of("SSH_MCP_AWS_LOCAL_KEY", b.toString(), "SSH_MCP_KEY", c.toString());

        assertThat(revealed(keyOf(resolve("auth = \"key\"\nkeyRef = " + literal(a), values)).pem())).isEqualTo("key a\n");
        assertThat(revealed(keyOf(resolve("auth = \"key\"", values)).pem())).isEqualTo("key b\n");
        assertThat(revealed(keyOf(resolve("auth = \"key\"", Map.of("SSH_MCP_KEY", c.toString()))).pem())).isEqualTo("key c\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0803")
    @Test
    @DisplayName("VR-385: a leading ~ of the key path is the home folder")
    void aTildeIsTheHomeFolder() throws IOException {
        Path home = directory.resolve("home");
        file("home/.ssh/id", "home key\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~/.ssh/id'", Map.of("HOME", home.toString()));

        assertThat(revealed(keyOf(lookup).pem())).isEqualTo("home key\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0804")
    @Test
    @DisplayName("VR-386 (2.x와 다름: 2.x turned ~u/x into HOME + u/x and read a file of another name; a name with a user after the ~ is not a home path, so it is not expanded): the key is not found")
    void aTildeBeforeAUserNameIsNotExpanded() throws IOException {
        Path home = directory.resolve("h");
        file("hu/x", "the file 2.x would have read\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~u/x'", Map.of("HOME", home.toString()));

        assertThat(missesOf(lookup)).extracting(CredentialMiss::place).singleElement().asString().contains("does not exist");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0805")
    @Test
    @DisplayName("VR-387 (2.x와 다름: 2.x read a folder named ~ under the working directory; a path is never searched in the working directory by accident): ~/k with no home known is not expanded and is not found")
    void aTildeWithoutAHomeIsNotExpanded() throws IOException {
        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~/k'", Map.of());

        assertThat(missesOf(lookup)).extracting(CredentialMiss::place).singleElement().asString().contains("does not exist");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0806")
    @Test
    @DisplayName("VR-387 (2.x와 다름: 2.x had no home on Windows, where HOME is not set; user.home is the home folder of the account the product runs as): without HOME the user.home setting is the home folder")
    void theUserHomeIsTheFallbackHome() throws IOException {
        file("userhome/k", "fallback key\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~/k'", Map.of("user.home", directory.resolve("userhome").toString()));

        assertThat(revealed(keyOf(lookup).pem())).isEqualTo("fallback key\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0807")
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"relative/home", "."})
    @DisplayName("a HOME that is not an absolute path on this system (Git Bash gives /c/Users/x on Windows, which has no drive) is not the home folder: user.home is")
    void aHomeThatIsNotAbsoluteHereIsIgnored(String home) throws IOException {
        file("userhome/k", "fallback key\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~/k'", Map.of("HOME", home, "user.home", directory.resolve("userhome").toString()));

        assertThat(revealed(keyOf(lookup).pem())).isEqualTo("fallback key\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0808")
    @Test
    @DisplayName("a HOME that is not a path at all is not the home folder either, and does not end the lookup with an exception")
    void aHomeThatIsNotAPathIsIgnored() throws IOException {
        file("userhome/k", "fallback key\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = '~/k'", Map.of("HOME", "\0bad", "user.home", directory.resolve("userhome").toString()));

        assertThat(revealed(keyOf(lookup).pem())).isEqualTo("fallback key\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0809")
    @Test
    @DisplayName("VR-388: a key file that does not exist is skipped by a profile that does not use a key, and the password is used")
    void aMissingKeyDoesNotStopAPasswordProfile() throws IOException {
        CredentialLookup lookup = resolve("auth = \"password\"\nkeyRef = " + literal(directory.resolve("no-such-key")), Map.of("SSH_MCP_PASSWORD", "p"));

        assertThat(revealed(passwordOf(lookup).password())).isEqualTo("p");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0810")
    @Test
    @DisplayName("VR-388 (2.x와 다름: 2.x skipped a missing key file and went on with the other sources; a key profile with no key is a failure that names where the key was set, not a silent fallback to a weaker method): a profile that uses a key and whose key file does not exist gets a miss that names the source of the key, not the path")
    void aMissingKeyFileIsAMiss() throws IOException {
        Path missing = directory.resolve("no-such-key");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(missing), Map.of("SSH_MCP_PASSWORD", "p"));

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.PRIVATE_KEY);
            assertThat(miss.place()).contains("keyRef of the profile").contains("does not exist").doesNotContain(missing.toString());
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0811")
    @Test
    @DisplayName("VR-389, (2.x와 다름: 2.x threw the read error; the port answers with a result, not an exception): a key path that is a folder is not skipped and not read: the lookup is a miss that says it is not a regular file")
    void aKeyPathThatIsAFolderIsNotSkipped() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("a-folder"));

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(folder), Map.of("SSH_MCP_PASSWORD", "p"));

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("keyRef of the profile").contains("is not a regular file").doesNotContain(folder.toString()));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0812")
    @Test
    @DisplayName("an empty key file is a miss that says it is empty")
    void anEmptyKeyFileIsAMiss() throws IOException {
        Path empty = file("keys/empty", "");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(empty), Map.of());

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("keyRef of the profile").contains("is empty").doesNotContain(empty.toString()));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0813")
    @Test
    @DisplayName("a key file that other accounts may read or change is refused and its path is omitted from logs and misses")
    void aKeyFileThatOthersMayUseIsRefused() throws IOException {
        Path key = file("keys/wide", "key wide\n");
        TestFiles.openUp(key);
        TestFiles.openUp(key.getParent());

        Logger logger = (Logger) LoggerFactory.getLogger(EnvironmentCredentialSource.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        CredentialLookup lookup;
        try {
            lookup = resolve("auth = \"key\"\nkeyRef = " + literal(key), Map.of());
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.PRIVATE_KEY);
            assertThat(miss.place()).contains("owner-only").doesNotContain(key.toString());
        });
        assertThat(appender.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(key.toString());
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0814")
    @Test
    @Tag("fs-links")
    @DisplayName("a key path that is a symbolic link to an owner-only key file is refused without following the link (runs where symbolic links can be made)")
    void aKeyReachedByALinkIsRefused() throws IOException {
        Path real = file("keys/real", "key by link\n");
        Path link = directory.resolve("keys").resolve("link");
        TestFiles.requireOrSkip("links", TestFiles.canLink(link, real),
            "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(link), Map.of());
        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.PRIVATE_KEY);
            assertThat(miss.place()).contains("owner-only").doesNotContain(link.toString()).doesNotContain(real.toString());
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0815")
    @Test
    @DisplayName("a key file owned by another account with wide permissions is refused without leaking its path")
    void aKeyFileOfAnotherOwnerIsRefused() throws IOException {
        Path foreign = TestFiles.foreignOwnedFile();

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(foreign), Map.of());

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.PRIVATE_KEY);
            assertThat(miss.place()).contains("owner-only").doesNotContain(foreign.toString());
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0816")
    @Test
    @DisplayName("VR-390: with cert = true the certificate is read from <key>-cert.pub")
    void theCertificateIsNamedAfterTheKey() throws IOException {
        Path key = file("keys/id", "the key\n");
        file("keys/id-cert.pub", "the certificate\n");

        SshCredential.PrivateKey credential = keyOf(resolve("auth = \"key\"\ncert = true\nkeyRef = " + literal(key), Map.of()));

        assertThat(revealed(credential.pem())).isEqualTo("the key\n");
        assertThat(credential.certificate()).isEqualTo(Setting.given("the certificate\n"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0817")
    @Test
    @DisplayName("VR-391: the .pub of a key path is dropped before -cert.pub is added")
    void aPubSuffixIsDropped() throws IOException {
        Path key = file("keys/id.pub", "the key\n");
        file("keys/id-cert.pub", "the certificate\n");

        SshCredential.PrivateKey credential = keyOf(resolve("auth = \"key\"\ncert = true\nkeyRef = " + literal(key), Map.of()));

        assertThat(credential.certificate()).isEqualTo(Setting.given("the certificate\n"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0818")
    @Test
    @DisplayName("VR-392: SSH_MCP_<PROFILE>_CERT names the certificate file")
    void theCertificateVariableWins() throws IOException {
        Path key = file("keys/id", "the key\n");
        Path certificate = file("elsewhere/x", "another certificate\n");

        SshCredential.PrivateKey credential = keyOf(resolve("auth = \"key\"\ncert = true\nkeyRef = " + literal(key),
            Map.of("SSH_MCP_AWS_LOCAL_CERT", certificate.toString())));

        assertThat(credential.certificate()).isEqualTo(Setting.given("another certificate\n"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0819")
    @Test
    @DisplayName("VR-393: a certificate file that does not exist is skipped, and a profile with cert = false never reads one")
    void aMissingCertificateIsSkipped() throws IOException {
        Path key = file("keys/id", "the key\n");

        assertThat(keyOf(resolve("auth = \"key\"\ncert = true\nkeyRef = " + literal(key), Map.of())).certificate().isGiven()).isFalse();
        file("keys/id-cert.pub", "the certificate\n");
        assertThat(keyOf(resolve("auth = \"key\"\nkeyRef = " + literal(key), Map.of())).certificate().isGiven()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0820")
    @Test
    @DisplayName("an empty certificate file is a miss that says it is empty, like an empty key file (it is not used as no certificate)")
    void anEmptyCertificateFileIsAMiss() throws IOException {
        Path key = file("keys/id", "the key\n");
        Path certificate = file("keys/id-cert.pub", "");

        CredentialLookup lookup = resolve("auth = \"key\"\ncert = true\nkeyRef = " + literal(key), Map.of());

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.CERTIFICATE);
            assertThat(miss.place()).contains("the certificate next to the key named by keyRef of the profile").contains("is empty").doesNotContain(certificate.toString());
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0821")
    @Test
    @DisplayName("VR-394: an agent profile gets the agent when SSH_AUTH_SOCK is set")
    void anAgentProfileGetsTheAgent() throws IOException {
        CredentialLookup lookup = resolve("auth = \"agent\"", Map.of("SSH_AUTH_SOCK", "/run/agent.sock"));

        assertThat(lookup).isEqualTo(new CredentialLookup.Resolved(new SshCredential.Agent()));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0822")
    @Test
    @DisplayName("VR-395: a key profile does not use the agent")
    void aKeyProfileDoesNotUseTheAgent() throws IOException {
        Path key = file("keys/id", "the key\n");

        CredentialLookup lookup = resolve("auth = \"key\"\nkeyRef = " + literal(key), Map.of("SSH_AUTH_SOCK", "/run/agent.sock"));

        assertThat(keyOf(lookup).pem().reveal()).isEqualTo("the key\n".toCharArray());
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0823")
    @Test
    @DisplayName("VR-396, VR-397: a keychain profile is unsupported, whatever its entry says")
    void aKeychainProfileIsUnsupported() throws IOException {
        assertThat(resolve("auth = \"keychain\"\nkeychainEntry = \"svc/acct\"\nkeyRef = " + literal(file("keys/id", "k\n")), Map.of("SSH_MCP_PASSWORD", "p")))
            .isEqualTo(new CredentialLookup.Unsupported(AuthMethod.KEYCHAIN));
        assertThat(resolve("auth = \"keychain\"\nkeychainEntry = \"/\"", Map.of())).isEqualTo(new CredentialLookup.Unsupported(AuthMethod.KEYCHAIN));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0824")
    @Test
    @DisplayName("VR-398 (2.x와 다름: 2.x collected every source whatever the method; the credential type has one variant per method, so a profile gets what its method uses and nothing weaker is offered): a password profile gets the password only")
    void aPasswordProfileGetsThePasswordOnly() throws IOException {
        Path key = file("keys/id", "the key\n");

        CredentialLookup lookup = resolve("auth = \"password\"\nkeyRef = " + literal(key), Map.of("SSH_MCP_PASSWORD", "p"));

        assertThat(revealed(passwordOf(lookup).password())).isEqualTo("p");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0825")
    @Test
    @DisplayName("VR-399 (2.x와 다름: 2.x threw a sentence; the port answers with the misses, each naming a variable, and the caller words the error): a password profile with no password variable gets a miss that names both variables")
    void aMissingPasswordNamesBothVariables() throws IOException {
        CredentialLookup lookup = resolve("auth = \"password\"", Map.of());

        assertThat(missesOf(lookup)).containsExactly(new CredentialMiss(CredentialPart.PASSWORD, "SSH_MCP_AWS_LOCAL_PASSWORD"),
            new CredentialMiss(CredentialPart.PASSWORD, "SSH_MCP_PASSWORD"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0826")
    @Test
    @DisplayName("VR-400: an agent profile with no key, no password and no SSH_AUTH_SOCK gets a miss for every place that was searched")
    void aMissingAgentNamesEveryPlace() throws IOException {
        assertThat(missesOf(resolve("auth = \"agent\"", Map.of()))).extracting(CredentialMiss::place).containsExactly("keyRef of the profile",
            "SSH_MCP_AWS_LOCAL_KEY", "SSH_MCP_KEY", "SSH_MCP_AWS_LOCAL_PASSWORD", "SSH_MCP_PASSWORD", "SSH_AUTH_SOCK");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0827")
    @Test
    @DisplayName("a profile without auth (the agent method) with SSH_MCP_<PROFILE>_KEY gets the key, as in 2.x (EV-10)")
    void aProfileWithoutAuthGetsTheKey() throws IOException {
        Path key = file("keys/id", "the key\n");

        CredentialLookup lookup = resolve("", Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString()));

        assertThat(revealed(keyOf(lookup).pem())).isEqualTo("the key\n");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0828")
    @Test
    @DisplayName("a profile without auth with only SSH_MCP_PASSWORD gets the password")
    void aProfileWithoutAuthGetsThePassword() throws IOException {
        assertThat(revealed(passwordOf(resolve("", Map.of("SSH_MCP_PASSWORD", "p"))).password())).isEqualTo("p");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0829")
    @Test
    @DisplayName("an agent profile with both a key and a password returns KeyAndPassword so MINA tries the key first and falls back to the password")
    void theKeyComesBeforeThePassword() throws IOException {
        Path a = file("keys/a", "key a\n");
        Path b = file("keys/b", "key b\n");

        CredentialLookup byVariableLookup = resolve("", Map.of("SSH_MCP_KEY", b.toString(), "SSH_MCP_PASSWORD", "p", "SSH_MCP_PASSPHRASE", "f"));
        CredentialLookup byReferenceLookup = resolve("auth = \"agent\"\nkeyRef = " + literal(a), Map.of("SSH_MCP_KEY", b.toString(), "SSH_MCP_PASSWORD", "p"));

        assertThat(byVariableLookup).isInstanceOfSatisfying(CredentialLookup.Resolved.class, resolved ->
            assertThat(resolved.credential()).isInstanceOfSatisfying(SshCredential.KeyAndPassword.class, both -> {
                assertThat(revealed(both.privateKey().pem())).isEqualTo("key b\n");
                assertThat(both.privateKey().passphrase()).isEqualTo(Setting.given(SecretValue.of("f")));
                assertThat(revealed(both.password().password())).isEqualTo("p");
            }));
        assertThat(byReferenceLookup).isInstanceOfSatisfying(CredentialLookup.Resolved.class, resolved ->
            assertThat(resolved.credential()).isInstanceOfSatisfying(SshCredential.KeyAndPassword.class, both -> {
                assertThat(revealed(both.privateKey().pem())).isEqualTo("key a\n");
                assertThat(revealed(both.password().password())).isEqualTo("p");
            }));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0830")
    @Test
    @DisplayName("an agent profile with only SSH_AUTH_SOCK still gets the agent, and a password takes its place when there is one")
    void theSocketIsTheLastResort() throws IOException {
        assertThat(resolve("", Map.of("SSH_AUTH_SOCK", "/run/agent.sock"))).isEqualTo(new CredentialLookup.Resolved(new SshCredential.Agent()));
        assertThat(revealed(passwordOf(resolve("", Map.of("SSH_AUTH_SOCK", "/run/agent.sock", "SSH_MCP_PASSWORD", "p"))).password())).isEqualTo("p");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0831")
    @Test
    @DisplayName("(2.x와 다름: 2.x skipped a named key file that did not exist and went on; a named key that is not there is a miss that names the source of the key, never a quiet fallback to the password): an agent profile whose named key file does not exist gets a miss that names the source of the key, not the path")
    void aNamedKeyFileThatIsMissingIsAMiss() throws IOException {
        Path missing = directory.resolve("no-such-key");

        CredentialLookup lookup = resolve("", Map.of("SSH_MCP_AWS_LOCAL_KEY", missing.toString(), "SSH_MCP_PASSWORD", "p", "SSH_AUTH_SOCK", "/run/agent.sock"));

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("SSH_MCP_AWS_LOCAL_KEY").contains("does not exist").doesNotContain(missing.toString()));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0832")
    @Test
    @DisplayName("a profile with auth = \"password\" and only a key variable gets a miss for the password variables (an explicit method is not widened)")
    void anExplicitPasswordProfileIgnoresTheKey() throws IOException {
        Path key = file("keys/id", "the key\n");

        assertThat(missesOf(resolve("auth = \"password\"", Map.of("SSH_MCP_KEY", key.toString())))).extracting(CredentialMiss::place)
            .containsExactly("SSH_MCP_AWS_LOCAL_PASSWORD", "SSH_MCP_PASSWORD");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0833")
    @Test
    @DisplayName("an agent profile whose key file is empty gets a miss that says so, and does not fall back to the password")
    void anEmptyKeyFileOfAnAgentProfileIsAMiss() throws IOException {
        Path empty = file("keys/empty", "");

        CredentialLookup lookup = resolve("", Map.of("SSH_MCP_AWS_LOCAL_KEY", empty.toString(), "SSH_MCP_PASSWORD", "p"));

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("SSH_MCP_AWS_LOCAL_KEY").contains("is empty"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0834")
    @Test
    @DisplayName("an agent profile whose key path is not a valid path (a NUL character, invalid on every system) gets a miss, and does not fall back to the password")
    void anInvalidKeyPathOfAnAgentProfileIsAMiss() throws IOException {
        CredentialLookup lookup = resolve("", Map.of("SSH_MCP_KEY", "bad\0key", "SSH_MCP_PASSWORD", "p"));

        assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("SSH_MCP_KEY").contains("cannot be read"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0835")
    @Test
    @DisplayName("an agent profile with cert = true and a certificate file next to the key gets the certificate with the key")
    void anAgentProfileGetsTheCertificate() throws IOException {
        Path key = file("keys/id", "the key\n");
        file("keys/id-cert.pub", "the certificate\n");

        SshCredential.PrivateKey credential = keyOf(resolve("cert = true", Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString())));

        assertThat(revealed(credential.pem())).isEqualTo("the key\n");
        assertThat(credential.certificate()).isEqualTo(Setting.given("the certificate\n"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0836")
    @Test
    @DisplayName("a key text put in a key variable instead of a path is not in the miss, whatever the profile's method")
    void aKeyTextInAKeyVariableIsNeverInAMessage() throws IOException {
        String pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nSECRETBODY\n-----END OPENSSH PRIVATE KEY-----\n";

        for (String profileKeys : List.of("", "auth = \"key\"")) {
            CredentialLookup lookup = resolve(profileKeys, Map.of("SSH_MCP_KEY", pem, "SSH_MCP_PASSWORD", "p"));

            assertThat(lookup).isInstanceOf(CredentialLookup.Missing.class);
            assertThat(lookup.toString()).doesNotContain("SECRETBODY").doesNotContain("BEGIN");
            assertThat(missesOf(lookup)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("SSH_MCP_KEY"));
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0837")
    @Test
    @DisplayName("a certificate path that is not a regular file (a folder) is a miss that names where it was set, for a variable and for the file next to the key")
    void anUnreadableCertificateNamesItsSource() throws IOException {
        Path key = file("keys/id", "the key\n");
        Files.createDirectories(directory.resolve("keys/id-cert.pub"));
        Path folder = Files.createDirectory(directory.resolve("cert-folder"));

        CredentialLookup next = resolve("cert = true", Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString()));
        CredentialLookup named = resolve("cert = true", Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString(), "SSH_MCP_AWS_LOCAL_CERT", folder.toString()));

        assertThat(missesOf(next)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.CERTIFICATE);
            assertThat(miss.place()).contains("next to the key named by SSH_MCP_AWS_LOCAL_KEY").contains("is not a regular file");
        });
        assertThat(missesOf(named)).singleElement().satisfies(miss -> assertThat(miss.place()).contains("named by SSH_MCP_AWS_LOCAL_CERT").contains("is not a regular file"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0838")
    @Test
    @Tag("fs-links")
    @DisplayName("a broken symbolic link at the certificate or key path is refused as not a regular file, never silently treated as absent")
    void aBrokenSymlinkCertificateIsRefused() throws IOException {
        Path key = file("keys/id", "the key\n");
        Path missingTarget = directory.resolve("keys/no-such-cert");
        Path brokenCert = directory.resolve("keys/id-cert.pub");
        TestFiles.requireOrSkip("links", TestFiles.canLink(brokenCert, missingTarget),
            "the file store or the account of the test cannot make symbolic links; CI requires them (-Pportal.test.require=posix,links or acl,links) and fails instead of skipping");
        Path brokenKey = directory.resolve("keys/broken-key");
        Files.createSymbolicLink(brokenKey, missingTarget);

        CredentialLookup certLookup = resolve("cert = true", Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString()));
        CredentialLookup keyLookup = resolve("", Map.of("SSH_MCP_AWS_LOCAL_KEY", brokenKey.toString(), "SSH_MCP_PASSWORD", "p"));

        assertThat(missesOf(certLookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.CERTIFICATE);
            assertThat(miss.place()).contains("next to the key named by SSH_MCP_AWS_LOCAL_KEY").contains("is not a regular file");
        });
        assertThat(missesOf(keyLookup)).singleElement().satisfies(miss -> {
            assertThat(miss.part()).isEqualTo(CredentialPart.PRIVATE_KEY);
            assertThat(miss.place()).contains("SSH_MCP_AWS_LOCAL_KEY").contains("is not a regular file");
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0839")
    @Test
    @DisplayName("the warning for a key path that is not valid names the source and never holds the value, in the message or in its arguments")
    void theLogNeverHoldsTheKeyValue() throws IOException {
        Logger logger = (Logger) LoggerFactory.getLogger(EnvironmentCredentialSource.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            resolve("", Map.of("SSH_MCP_KEY", "-----BEGIN OPENSSH PRIVATE KEY-----\nSECRETBODY\0\n-----END OPENSSH PRIVATE KEY-----\n"));
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).contains("SSH_MCP_KEY").doesNotContain("SECRETBODY").doesNotContain("BEGIN");
            assertThat(String.valueOf(Arrays.asList(event.getArgumentArray()))).doesNotContain("SECRETBODY");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0840")
    @Test
    @DisplayName("a profile without auth and with a key variable goes through the jump resolver as Resolved with the key (not AGENT_UNSUPPORTED or CREDENTIAL_MISSING)")
    void aProfileWithoutAuthIsResolvedByTheJumpResolver() throws IOException {
        Path key = file("keys/id", "the key\n");
        Path config = Files.writeString(directory.resolve("config-jump.toml"), "[[profiles]]\nname = \"aws-local\"\nhost = \"h\"\nuser = \"u\"\n");
        ProfileCatalog catalog = loader.load(config);
        ProfileEntry entry = catalog.entries().getFirst();
        ProxyJumpResolver resolver = new ProxyJumpResolver(_ -> new ProfileLookup.Found(entry.connection()),
            new EnvironmentCredentialSource(environment(Map.of("SSH_MCP_AWS_LOCAL_KEY", key.toString())), catalog));

        JumpResolution resolution = resolver.resolve(entry.alias());

        assertThat(resolution).isInstanceOf(JumpResolution.Resolved.class);
        assertThat(((JumpResolution.Resolved) resolution).hops()).singleElement().satisfies(hop -> assertThat(hop.credential()).isInstanceOf(SshCredential.PrivateKey.class));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0841")
    @Test
    @DisplayName("ProxyJumpResolver logs every searched credential place when credential lookup returns Missing")
    void proxyJumpResolverLogsSearchedPlacesOnMissing() throws IOException {
        Path config = Files.writeString(directory.resolve("config-missing-jump.toml"), "[[profiles]]\nname = \"aws-local\"\nhost = \"h\"\nuser = \"u\"\nauth = \"password\"\n");
        ProfileCatalog catalog = loader.load(config);
        ProfileEntry entry = catalog.entries().getFirst();
        ProxyJumpResolver resolver = new ProxyJumpResolver(_ -> new ProfileLookup.Found(entry.connection()),
            new EnvironmentCredentialSource(environment(Map.of()), catalog));

        Logger logger = (Logger) LoggerFactory.getLogger(ProxyJumpResolver.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            JumpResolution resolution = resolver.resolve(entry.alias());
            assertThat(resolution).isInstanceOf(JumpResolution.Failed.class);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list).anySatisfy(event ->
            assertThat(event.getFormattedMessage())
                .contains("aws-local")
                .contains("SSH_MCP_AWS_LOCAL_PASSWORD")
                .contains("SSH_MCP_PASSWORD"));
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0842")
    @Test
    @DisplayName("VR-400: a key profile that names no key anywhere gets a miss for each place that was searched")
    void aKeyProfileWithoutAKeyNamesThePlaces() throws IOException {
        assertThat(missesOf(resolve("auth = \"key\"", Map.of()))).extracting(CredentialMiss::place).containsExactly("keyRef of the profile", "SSH_MCP_AWS_LOCAL_KEY",
            "SSH_MCP_KEY");
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0843")
    @Test
    @DisplayName("VR-401: SSH_MCP_TEST and SSH_MCP_DISABLE_MAIN are switches of the vendor program and mean nothing here")
    void theVendorSwitchesMeanNothing() throws IOException {
        CredentialLookup lookup = resolve("auth = \"password\"", Map.of("SSH_MCP_TEST", "1", "SSH_MCP_DISABLE_MAIN", "1"));

        assertThat(missesOf(lookup)).hasSize(2);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0844")
    @Test
    @DisplayName("EV-02, no secret is in the text of a credential, of a lookup or of a miss")
    void noSecretIsInAnyText() throws IOException {
        Path key = file("keys/id", "TOP SECRET KEY TEXT\n");

        CredentialLookup password = resolve("auth = \"password\"", Map.of("SSH_MCP_PASSWORD", "hunter2"));
        CredentialLookup privateKey = resolve("auth = \"key\"\nkeyRef = " + literal(key), Map.of("SSH_MCP_PASSPHRASE", "open sesame"));
        CredentialLookup missing = resolve("auth = \"key\"\nkeyRef = " + literal(directory.resolve("none")), Map.of("SSH_MCP_PASSWORD", "hunter2"));

        assertThat(password.toString()).doesNotContain("hunter2");
        assertThat(privateKey.toString()).doesNotContain("TOP SECRET").doesNotContain("open sesame");
        assertThat(missing.toString()).doesNotContain("hunter2");
    }
}
