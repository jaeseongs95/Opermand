package io.github.jaeseongs95.opermand.ssh.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The profile file of the SSH adapter (vendor rules PF-01 to PF-28, cases VR-319 to VR-374 of vendor-ssh-mcp-rules.md, section 3.6). The expectations were traced from the
 * vendor source (config/loader.js, config/schema.js) before the first run. The parser is Jackson's TOML module and the schema is Jakarta Validation; the files are real files
 * in a temporary folder.
 */
@VeridgerKind("UNIT")
class TomlProfileLoaderTest {

    private static final ValidatorFactory VALIDATOR_FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

    @AfterAll
    static void closeValidatorFactory() {
        VALIDATOR_FACTORY.close();
    }

    @TempDir
    Path directory;

    private final TomlProfileLoader loader = new TomlProfileLoader(VALIDATOR);

    private Path write(String toml) throws IOException {
        return Files.writeString(directory.resolve("config.toml"), toml);
    }

    /** A file with one profile {@code a} (name, host and user only) and the keys of {@code profileBody} added to it. */
    private String document(String profileBody) {
        return "[[profiles]]\nname = \"a\"\nhost = \"h\"\nuser = \"u\"\n" + profileBody + "\n";
    }

    private ProfileCatalog load(String toml) throws IOException {
        return loader.load(write(toml));
    }

    private ProfileOptions optionsOfFirst(ProfileCatalog catalog) {
        return catalog.entries().getFirst().options();
    }

    private ConnectionProfile connectionOfFirst(ProfileCatalog catalog) {
        return catalog.entries().getFirst().connection();
    }

    private void assertValidationError(String toml, String... fragments) throws IOException {
        Path path = write(toml);
        assertThatThrownBy(() -> loader.load(path)).isInstanceOf(ProfileConfigException.class).hasMessageStartingWith("Config validation error:")
            .hasMessageContainingAll(fragments);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4208")
    @Test
    @DisplayName("PF-01: a file that uses every key of the schema loads, and every key reaches the profile or the defaults")
    void aFileWithEveryKeyLoads() throws IOException {
        Path file = directory.resolve("full.toml");
        try (InputStream resource = getClass().getResourceAsStream("/profile/full.toml")) {
            assertThat(resource).isNotNull();
            Files.write(file, resource.readAllBytes());
        }

        ProfileCatalog catalog = loader.load(file);

        assertThat(catalog.entries()).extracting(entry -> entry.alias().value()).containsExactly("build", "jump", "db");
        ProfileEntry build = catalog.entries().getFirst();
        assertThat(build.connection()).isEqualTo(new ConnectionProfile("build.example.test", 2222, "deploy", Setting.given("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"),
            Setting.unset(), AuthMethod.KEY, Setting.given("keys/deploy"), Setting.given("/srv/build"), AccessMode.READ_ONLY, TtyMode.TTY));
        assertThat(build.options().cert()).isTrue();
        assertThat(catalog.wantsCertificate(new ProfileAlias("build"))).isTrue();
        assertThat(catalog.entries().get(2).connection().via()).isEqualTo(Setting.given(new ProfileAlias("jump")));
        assertThat(catalog.entries().get(2).connection().auth()).isEqualTo(AuthMethod.KEYCHAIN);
        assertThat(catalog.entries().get(2).options().keychainEntry()).isEqualTo(Setting.given("ssh-mcp/db"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4209")
    @Test
    @DisplayName("Legacy [policy] table is rejected cleanly as an unrecognized configuration key")
    void thePolicyTableIsRejectedAsUnknownKey() throws IOException {
        assertValidationError(document("") + "\n[policy]\ndenylist = [\"rm -rf /\"]\n", "policy");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4210")
    @Test
    @DisplayName("(replaces VR-319, VR-325 to VR-329): a file and a folder that other accounts may read and change load, nothing is refused and nothing is reported for the rights")
    void aFileThatOthersMayUseLoads() throws IOException {
        Path path = write(document(""));
        TestFiles.openUp(path);
        TestFiles.openUp(directory);

        ProfileCatalog catalog = loader.load(path);

        assertThat(catalog.entries()).extracting(entry -> entry.alias().value()).containsExactly("a");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4211")
    @Test
    @Tag("fs-links")
    @DisplayName("a profile path that is a symbolic link to the profile file is followed and the profiles load (runs where symbolic links can be made)")
    void aProfileFileReachedByALinkLoads() throws IOException {
        Path real = write(document(""));
        Path link = directory.resolve("profiles-link.toml");
        TestFiles.requireOrSkip("links", TestFiles.canLink(link, real),
            "the file store or the account of the test cannot make symbolic links (a Windows user token); the Linux CI requires them (-Pportal.test.require=posix,links) and fails instead of skipping");

        assertThat(loader.load(link).entries()).extracting(entry -> entry.alias().value()).containsExactly("a");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4212")
    @Test
    @DisplayName("a folder in place of the profile file is UNREADABLE and a file that is not TOML is reported for its text, never for its rights")
    void aFolderInPlaceOfTheFileIsUnreadable() throws IOException {
        Path folder = Files.createDirectory(directory.resolve("profiles.toml"));
        Path notToml = write("this is = = not toml [[[");

        assertThatThrownBy(() -> loader.load(folder)).isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.UNREADABLE))
            .hasMessageEndingWith("is not a regular file");
        assertThatThrownBy(() -> loader.load(notToml)).isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.NOT_TOML))
            .hasMessageContaining("Failed to parse");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4213")
    @Test
    @DisplayName("an empty profile file is refused for what it is (UNREADABLE, the file is empty), not reported as a missing profile; a file with a comment only is not empty")
    void anEmptyProfileFileIsRefused() throws IOException {
        Path empty = Files.writeString(directory.resolve("empty.toml"), "");

        assertThatThrownBy(() -> loader.load(empty)).isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.UNREADABLE))
            .hasMessageEndingWith("is empty");
        assertThatThrownBy(() -> loader.load(write("# nothing yet\n"))).as("a comment is a file with content: it is refused by the schema, not as empty")
            .isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isNotEqualTo(ProfileConfigException.Code.UNREADABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4214")
    @Test
    @Tag("fs-posix")
    @org.junit.jupiter.api.Timeout(30)
    @DisplayName("a FIFO in place of the profile file is refused before any read starts (it would block); runs where permission bits exist, the FIFO made by mkfifo")
    void aFifoInPlaceOfTheFileIsRefusedBeforeReading() throws Exception {
        TestFiles.requireOrSkip("posix", Files.getFileStore(directory).supportsFileAttributeView("posix"),
            "the file store of the test folder has no posix view (it is an NTFS volume); the Linux CI requires it (-Pportal.test.require=posix) and fails instead of skipping");
        Path fifo = directory.resolve("profiles.fifo");
        // Java has no API to create a FIFO, so the system tool does it (the product itself starts no local process, only this test does, and only to make the fixture).
        TestFiles.HelperProcessResult made = TestFiles.runHelperProcess(new ProcessBuilder("mkfifo", "--", fifo.toString()), new byte[0], 10);
        assertThat(made.finished()).as("mkfifo finished: %s", made.output()).isTrue();
        assertThat(made.exitCode()).as("mkfifo exit: %s", made.output()).isZero();

        // Preemptive: a loader that starts reading the FIFO would block forever, and the test must fail instead of hanging.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThatThrownBy(() -> loader.load(fifo))
            .isInstanceOfSatisfying(ProfileConfigException.class, e -> assertThat(e.code()).isEqualTo(ProfileConfigException.Code.UNREADABLE))
            .hasMessageEndingWith("is not a regular file"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4215")
    @Test
    @DisplayName("VR-320: a path with a ~ is used as it is: the file is not found and the error names the path as given")
    void aTildeIsNotExpanded() {
        Path tilde = Path.of("~/c.toml");

        assertThatThrownBy(() -> loader.load(tilde)).isInstanceOfSatisfying(ConfigNotFoundException.class, e -> assertThat(e.path()).startsWith("~").endsWith("c.toml"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4216")
    @Test
    @DisplayName("VR-323: a path that does not exist is a ConfigNotFoundException that names the path")
    void aMissingFileIsNotFound() {
        Path missing = directory.resolve("missing.toml");

        assertThatThrownBy(() -> loader.load(missing)).isInstanceOf(ConfigNotFoundException.class).hasMessageContaining(missing.toString());
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4217")
    @Test
    @DisplayName("VR-324: a path that is a folder is refused, and it is not a not-found error")
    void aFolderCannotBeRead() {
        assertThatThrownBy(() -> loader.load(directory)).isNotInstanceOf(ConfigNotFoundException.class).isInstanceOf(ProfileConfigException.class)
            .hasMessageStartingWith("Config file " + directory).hasMessageEndingWith("is not a regular file");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4218")
    @Test
    @DisplayName("VR-330: a file that is not TOML is reported as Failed to parse TOML config at <path>")
    void aSyntaxErrorIsReported() throws IOException {
        Path path = write("[[profiles]\nname = \n");

        assertThatThrownBy(() -> loader.load(path)).isInstanceOf(ProfileConfigException.class).hasMessageStartingWith("Failed to parse TOML config at " + path + ":");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4219")
    @Test
    @DisplayName("Known legacy [defaults] and deprecated profile keys load for upgrade compatibility while unknown keys fail strictly")
    void anUnknownDefaultsTableOrRemovedProfileKeyIsRefused() throws IOException {
        assertThat(load("[defaults]\ncommandTimeoutMs = 1000\n[[profiles]]\nname = \"a\"\nhost = \"h\"\nuser = \"u\"\napprovalPolicy = \"auto\"\n").entries())
            .hasSize(1);
        assertValidationError("[defaults]\nunknownOption = 1\n[[profiles]]\nname = \"a\"\nhost = \"h\"\nuser = \"u\"\n", "defaults.unknownOption");
        assertValidationError(document("unknownProfileKey = \"auto\""), "profiles.0.unknownProfileKey");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4220")
    @Test
    @DisplayName("VR-332: an unknown table at the root is refused")
    void anUnknownRootTableIsRefused() throws IOException {
        assertValidationError(document("") + "\n[extra]\nx = 1\n", "extra");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4221")
    @Test
    @DisplayName("VR-333: an unknown key in a profile is refused with the index of the profile")
    void anUnknownProfileKeyIsRefused() throws IOException {
        assertValidationError(document("nme = \"x\""), "profiles.0.nme");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4222")
    @Test
    @DisplayName("An unknown key in a legacy [policy] section is refused")
    void anUnknownPolicyKeyIsRefused() throws IOException {
        assertValidationError(document("") + "\n[policy]\nfoo = 1\n", "policy");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4223")
    @Test
    @DisplayName("VR-335: a file without [[profiles]] and a file with profiles = [] are refused")
    void thereMustBeAProfile() throws IOException {
        assertValidationError("# no profiles\n", "profiles");
        assertValidationError("profiles = []\n", "profiles");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4224")
    @Test
    @DisplayName("VR-336: a minimal profile with name, host and user loads with default connection attributes")
    void aMinimalFileLoadsWithTheDefaults() throws IOException {
        ProfileCatalog catalog = load(document(""));

        ConnectionProfile connection = connectionOfFirst(catalog);
        assertThat(connection).isEqualTo(new ConnectionProfile("h", 22, "u", Setting.unset(), Setting.unset(), AuthMethod.AGENT, Setting.unset(), Setting.unset(),
            AccessMode.READ_WRITE, TtyMode.NO_TTY));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4225")
    @ParameterizedTest(name = "VR-337: the profile without {0} is refused")
    @ValueSource(strings = {"name", "host", "user"})
    @DisplayName("VR-337")
    void aProfileNeedsANameAHostAndAUser(String missing) throws IOException {
        String body = "[[profiles]]\n" + ("name".equals(missing) ? "" : "name = \"a\"\n") + ("host".equals(missing) ? "" : "host = \"h\"\n")
            + ("user".equals(missing) ? "" : "user = \"u\"\n");

        assertValidationError(body, "profiles.0." + missing);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4226")
    @Test
    @DisplayName("VR-344: a port that is left out is 22; 0, 65536 and 22.5 are refused (2.x와 다름: a TOML float is never taken for an integer, so 22.0 is refused too, where 2.x's JavaScript number took it; stricter, no value is converted)")
    void thePortHasADefaultAndABound() throws IOException {
        assertThat(connectionOfFirst(load(document(""))).port()).isEqualTo(22);
        assertValidationError(document("port = 0"), "profiles.0.port");
        assertValidationError(document("port = 65536"), "profiles.0.port");
        assertValidationError(document("port = 22.5"), "profiles.0.port");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4227")
    @Test
    @DisplayName("VR-345: auth is agent when left out, the four methods are accepted and token is refused")
    void theAuthenticationMethodIsOneOfFour() throws IOException {
        assertThat(connectionOfFirst(load(document(""))).auth()).isEqualTo(AuthMethod.AGENT);
        assertThat(connectionOfFirst(load(document("auth = \"key\""))).auth()).isEqualTo(AuthMethod.KEY);
        assertThat(connectionOfFirst(load(document("auth = \"password\""))).auth()).isEqualTo(AuthMethod.PASSWORD);
        assertThat(connectionOfFirst(load(document("auth = \"keychain\""))).auth()).isEqualTo(AuthMethod.KEYCHAIN);
        assertThat(connectionOfFirst(load(document("auth = \"agent\""))).auth()).isEqualTo(AuthMethod.AGENT);
        assertValidationError(document("auth = \"token\""), "profiles.0.auth");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4228")
    @Test
    @DisplayName("VR-346, VR-402 (profile half): tty, readOnly and cert are false when left out")
    void theSwitchesHaveTheirDefaults() throws IOException {
        ProfileCatalog catalog = load(document(""));

        assertThat(connectionOfFirst(catalog).tty()).isEqualTo(TtyMode.NO_TTY);
        assertThat(connectionOfFirst(catalog).access()).isEqualTo(AccessMode.READ_WRITE);
        assertThat(optionsOfFirst(catalog).cert()).isFalse();
        assertThat(optionsOfFirst(load(document("cert = true"))).cert()).isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4229")
    @Test
    @DisplayName("VR-348: readOnly = \"true\" (a text) is refused, a TOML boolean is accepted")
    void aBooleanIsATomlBoolean() throws IOException {
        assertValidationError(document("readOnly = \"true\""), "profiles.0.readOnly");
        assertThat(connectionOfFirst(load(document("readOnly = true"))).access()).isEqualTo(AccessMode.READ_ONLY);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4230")
    @ParameterizedTest(name = "VR-349: trustedHostKey = \"{0}\" is refused")
    @ValueSource(strings = {"", "   "})
    @DisplayName("VR-349")
    void anEmptyPinIsRefused(String pin) throws IOException {
        assertValidationError(document("trustedHostKey = \"" + pin + "\""), "profiles.0.trustedHostKey", "trustedHostKey cannot be empty");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4231")
    @Test
    @DisplayName("VR-350: the blanks around a pinned host key are removed")
    void thePinIsTrimmed() throws IOException {
        assertThat(connectionOfFirst(load(document("trustedHostKey = \"  SHA256:abc  \""))).pinnedHostKey()).isEqualTo(Setting.given("SHA256:abc"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4232")
    @ParameterizedTest(name = "VR-351: {0} = \"\" is refused")
    @ValueSource(strings = {"name", "host", "user"})
    @DisplayName("VR-351")
    void anEmptyNameHostOrUserIsRefused(String key) throws IOException {
        String body = "[[profiles]]\nname = " + ("name".equals(key) ? "\"\"" : "\"a\"") + "\nhost = " + ("host".equals(key) ? "\"\"" : "\"h\"") + "\nuser = "
            + ("user".equals(key) ? "\"\"" : "\"u\"") + "\n";

        assertValidationError(body, "profiles.0." + key);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4233")
    @Test
    @DisplayName("VR-352: two profiles of one name load, and find takes the first")
    void twoProfilesOfOneNameLoad() throws IOException {
        ProfileCatalog catalog = load("[[profiles]]\nname = \"a\"\nhost = \"first\"\nuser = \"u\"\n[[profiles]]\nname = \"a\"\nhost = \"second\"\nuser = \"u\"\n");

        assertThat(catalog.entries()).hasSize(2);
        assertThat(catalog.find(new ProfileAlias("a"))).get().satisfies(selected -> assertThat(selected.connection().host()).isEqualTo("first"));
        assertThat(catalog.wantsCertificate(new ProfileAlias("missing"))).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4234")
    @Test
    @DisplayName("VR-353: a via that names no profile is not checked when the file is loaded")
    void aViaIsNotCheckedAtLoad() throws IOException {
        assertThat(connectionOfFirst(load(document("via = \"no-such-profile\""))).via()).isEqualTo(Setting.given(new ProfileAlias("no-such-profile")));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4235")
    @Test
    @DisplayName("EV-01, (2.x와 다름: 2.x let a-b and a_b read each other's SSH_MCP_ variables; refused at load so no credential is read by the wrong profile): two profile names that give one credential prefix are refused when the file is loaded")
    void namesWithOneCredentialPrefixAreRefused() throws IOException {
        Path path = write("[[profiles]]\nname = \"a-b\"\nhost = \"h\"\nuser = \"u\"\n[[profiles]]\nname = \"a_b\"\nhost = \"h\"\nuser = \"u\"\n");
        assertThatThrownBy(() -> loader.load(path)).isInstanceOf(ProfileConfigException.class).hasMessageContainingAll("SSH_MCP_A_B", "a-b", "a_b");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4236")
    @Test
    @DisplayName("PF-11 (2.x와 다름: the vendor schema took any text as a name; the domain type ProfileAlias is the rule, so a name with a blank or a symbol is refused at load, not at the first use): a profile name that is not a valid ProfileAlias is refused with its index")
    void aNameThatIsNotAnAliasIsRefused() throws IOException {
        assertValidationError("[[profiles]]\nname = \"a b\"\nhost = \"h\"\nuser = \"u\"\n", "profiles.0");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4237")
    @Test
    @DisplayName("Legacy [defaults] and deprecated profile keys (group, role, timeouts, etc.) load cleanly for upgrades while rejecting unknown keys and bad types")
    void legacyDefaultsAndProfileKeysRemainBackwardsCompatible() throws IOException {
        String legacyToml = """
            [defaults]
            defaultProfile = "prod"
            sessionMaxPerConnection = 5
            sessionIdleTimeoutMs = 600000
            sessionBackgroundMaxMs = 3600000
            commandTimeoutMs = 60000
            commandMaxChars = 5000
            commandMaxOutputBytes = 1048576
            connectionIdleReapMs = 900000
            commandQuotaPerDay = 0
            approvalGrantTtlMs = 0
            approvalMode = "ask-destructive"
            transferRoot = "/tmp"
            transferMaxBytes = 268435456
            transferTimeoutMs = 300000

            [[profiles]]
            name = "prod"
            host = "10.0.0.10"
            port = 22
            user = "ubuntu"
            auth = "key"
            keyRef = "keys/prod"
            group = "prod"
            role = "operator"
            announceAgent = true
            timeout = 30000
            maxChars = 8000
            maxOutputBytes = 2097152
            approvalPolicy = "ask-destructive"
            sessionMaxPerConnection = 4
            sessionIdleTimeoutMs = 300000
            sessionBackgroundMaxMs = 1800000
            commandQuotaPerDay = 100
            transferMaxBytes = 67108864
            transferTimeoutMs = 120000
            """;

        ProfileCatalog catalog = load(legacyToml);
        assertThat(catalog.entries()).hasSize(1);
        assertThat(connectionOfFirst(catalog).host()).isEqualTo("10.0.0.10");
        assertThat(connectionOfFirst(catalog).auth()).isEqualTo(AuthMethod.KEY);

        assertValidationError("[defaults]\nunknownDefault = 1\n[[profiles]]\nname = \"a\"\nhost = \"h\"\nuser = \"u\"\n", "defaults.unknownDefault");
        assertValidationError(document("unknownKey = \"x\""), "profiles.0.unknownKey");
        assertValidationError(document("timeout = \"30s\""), "profiles.0.timeout");
    }
}
