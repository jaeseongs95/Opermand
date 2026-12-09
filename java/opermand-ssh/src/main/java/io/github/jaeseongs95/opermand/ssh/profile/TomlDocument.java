package io.github.jaeseongs95.opermand.ssh.profile;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

/**
 * The profile file as it is written: an optional legacy {@code [defaults]} table and one or more {@code [[profiles]]} tables.
 */
record TomlDocument(
    TomlLegacyDefaults defaults,
    @NotEmpty(message = "must define at least one profile") List<@Valid TomlProfile> profiles) {
}
