package io.github.jaeseongs95.opermand.ssh.profile;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

/**
 * The profile file as it is written: one or more {@code [[profiles]]} tables.
 */
record TomlDocument(
    @NotEmpty(message = "must define at least one profile") @Valid List<TomlProfile> profiles) {
}
