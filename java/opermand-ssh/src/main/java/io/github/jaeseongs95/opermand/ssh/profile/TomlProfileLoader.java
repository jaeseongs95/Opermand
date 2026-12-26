package io.github.jaeseongs95.opermand.ssh.profile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.dataformat.toml.TomlMapper;

/**
 * Reads the profile file of the SSH adapter, the TOML file that 2.x named by {@code BRIDGE_CONFIG_PATH} (vendor config/loader.js, config/schema.js). The order is the one
 * of 2.x (PF-01) without the check of who may use the file: read the file, parse the TOML, validate the schema, merge the defaults.
 *
 * <ul>
 * <li><b>The path</b> is used as it is given: {@code ~} and variables are not expanded (PF-02). A missing file is a {@link ConfigNotFoundException}; one that exists and
 * cannot be read is a {@link ProfileConfigException} of the code {@code UNREADABLE} (PF-03).
 * <li><b>Who may use the file</b> is not checked: 2.x refused a file or folder that the group or others could use (PF-04) or that another account could change through
 * an access control list (PF-05), and 3.0 does not (decision the owner of the installation trusts the machine; what the product creates is created private to its
 * owner, see {@link PrivateFiles}).
 * <li><b>The parser</b> is Jackson's TOML module (no parser of our own). A syntax error is {@code Failed to parse TOML config at <path>: ...} (PF-06). Unknown keys,
 * a text where a number or a boolean is written and a float where an integer is written are refused, never converted (PF-08, PF-11).
 * <li><b>The schema</b> is the Jakarta Validation constraints of the records {@code TomlDocument}, {@code TomlDefaults} and {@code TomlProfile}; the failure is
 * {@code Config validation error:} and a line {@code path: message} for each key (PF-07). Every profile name must be a valid {@code ProfileAlias} (a letter, digit or
 * underscore, then up to 79 of {@code A-Z a-z 0-9 _ . + -}), which is stricter than the vendor schema.
 * <li><b>Credential prefixes</b>: two names that give the same {@code SSH_MCP_} prefix ({@code a-b} and {@code a_b}) are refused, because they would read each other's
 * environment variables.
 * </ul>
 */
public final class TomlProfileLoader {

    private static final String VALIDATION_HEADER = "Config validation error:";
    private static final Logger LOG = LoggerFactory.getLogger(TomlProfileLoader.class);

    private final Validator validator;
    private final TomlMapper mapper;

    public TomlProfileLoader(Validator validator) {
        this.validator = Objects.requireNonNull(validator, "validator");
        // A mapper of its own (an exception to the rule "one JsonMapper bean" of Principles 2.2 category 2): that bean reads JSON, and Jackson's TOML module has no Boot bean.
        this.mapper = TomlMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();
    }

    /**
     * Loads the profiles of the file.
     *
     * @throws ConfigNotFoundException when there is no file at the path
     * @throws ProfileConfigException when the file cannot be used (it is not a regular file, it is empty, or reading failed), is not TOML, breaks the schema or has names with a shared credential prefix
     */
    public ProfileCatalog load(Path path) {
        Objects.requireNonNull(path, "path");
        String text = read(path);
        TomlDocument document = parse(path, text);
        validate(document);
        return normalize(document);
    }

    /**
     * The text of the file. What is at the path must be a regular file (a link is followed first), and it is checked before any byte is read: a folder, a FIFO, a device or a
     * socket is refused, so that reading a FIFO or {@code /dev/zero} never starts. A file with no bytes is refused too: the profile file holds what the owner wrote, and an empty
     * one is a mistake to name, not a configuration (decision).
     */
    private String read(Path path) {
        if (Files.exists(path) && !Files.isRegularFile(path)) {
            throw new ProfileConfigException(ProfileConfigException.Code.UNREADABLE, "Config file " + path + " is not a regular file");
        }
        String text = readText(path);
        if (text.isEmpty()) {
            throw new ProfileConfigException(ProfileConfigException.Code.UNREADABLE, "Config file " + path + " is empty");
        }
        return text;
    }

    private String readText(Path path) {
        try {
            byte[] raw = Files.readAllBytes(path);
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw))
                .toString();
        } catch (NoSuchFileException e) {
            throw new ConfigNotFoundException(path.toString(), e);
        } catch (IOException e) {
            throw new ProfileConfigException(ProfileConfigException.Code.UNREADABLE, "Config file " + path + " could not be read: " + e.getClass().getSimpleName(), e);
        }
    }

    private TomlDocument parse(Path path, String text) {
        try {
            return mapper.readValue(text, TomlDocument.class);
        } catch (StreamReadException e) {
            throw new ProfileConfigException(ProfileConfigException.Code.NOT_TOML, "Failed to parse TOML config at " + path + ": " + e.getOriginalMessage(), e);
        } catch (JacksonException e) {
            Throwable cause = e.getCause();
            String message = cause instanceof IllegalArgumentException ? cause.getMessage() : e.getOriginalMessage();
            throw new ProfileConfigException(ProfileConfigException.Code.INVALID_SCHEMA, VALIDATION_HEADER + "\n  " + pathOf(e) + ": " + message, e);
        }
    }

    /** The keys from the root to the failing one, joined by dots: {@code profiles.0.port}, or {@code (root)}. */
    private String pathOf(JacksonException failure) {
        List<String> parts = new ArrayList<>();
        for (JacksonException.Reference step : failure.getPath()) {
            parts.add(step.getPropertyName() != null ? step.getPropertyName() : Integer.toString(step.getIndex()));
        }
        return parts.isEmpty() ? "(root)" : String.join(".", parts);
    }

    private void validate(TomlDocument document) {
        Set<ConstraintViolation<TomlDocument>> violations = validator.validate(document);
        if (violations.isEmpty()) {
            return;
        }
        Set<String> lines = new TreeSet<>();
        for (ConstraintViolation<TomlDocument> violation : violations) {
            List<String> parts = new ArrayList<>();
            for (jakarta.validation.Path.Node node : violation.getPropertyPath()) {
                if (node.isInIterable() && node.getIndex() != null) {
                    parts.add(node.getIndex().toString());
                }
                if (node.getName() != null) {
                    parts.add(node.getName());
                }
            }
            lines.add("  " + String.join(".", parts) + ": " + violation.getMessage());
        }
        throw new ProfileConfigException(ProfileConfigException.Code.INVALID_SCHEMA, VALIDATION_HEADER + "\n" + String.join("\n", lines));
    }

    private ProfileCatalog normalize(TomlDocument document) {
        if (document.defaults() != null || document.profiles().stream().anyMatch(TomlProfile::hasLegacyKeys)) {
            LOG.warn("Loaded deprecated legacy profile/defaults keys from profiles configuration; these keys are ignored in Opermand 3.4+");
        }
        List<ProfileEntry> entries = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        for (int i = 0; i < document.profiles().size(); i++) {
            try {
                entries.add(document.profiles().get(i).entry());
            } catch (IllegalArgumentException e) {
                issues.add("  profiles." + i + ": " + e.getMessage());
            }
        }
        if (!issues.isEmpty()) {
            throw new ProfileConfigException(ProfileConfigException.Code.INVALID_SCHEMA, VALIDATION_HEADER + "\n" + String.join("\n", issues));
        }
        rejectSharedPrefixes(entries);
        return new ProfileCatalog(entries);
    }

    private void rejectSharedPrefixes(List<ProfileEntry> entries) {
        Map<String, ProfileAlias> nameOfPrefix = new LinkedHashMap<>();
        for (ProfileEntry entry : entries) {
            String prefix = CredentialPrefix.of(entry.alias().value()).value();
            ProfileAlias earlier = nameOfPrefix.putIfAbsent(prefix, entry.alias());
            if (earlier != null && !earlier.equals(entry.alias())) {
                throw new ProfileConfigException(ProfileConfigException.Code.CREDENTIAL_PREFIX_CLASH, "The profile names \"" + earlier.value() + "\" and \""
                    + entry.alias().value() + "\" share the credential prefix " + prefix + ", so they would read each other's SSH_MCP_ variables; rename one of them");
            }
        }
    }
}
