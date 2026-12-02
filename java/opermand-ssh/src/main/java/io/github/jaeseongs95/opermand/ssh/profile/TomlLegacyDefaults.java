package io.github.jaeseongs95.opermand.ssh.profile;

/**
 * Legacy optional keys accepted in the {@code [defaults]} table for backwards-compatible upgrades from 2.x/3.4.1
 * profiles; unknown keys outside this legacy set continue to fail strict schema validation.
 */
record TomlLegacyDefaults(
    String defaultProfile,
    Long sessionMaxPerConnection,
    Long sessionIdleTimeoutMs,
    Long sessionBackgroundMaxMs,
    Long commandTimeoutMs,
    Long commandMaxChars,
    Long commandMaxOutputBytes,
    Long connectionIdleReapMs,
    Long commandQuotaPerDay,
    Long approvalGrantTtlMs,
    String approvalMode,
    String transferRoot,
    Long transferMaxBytes,
    Long transferTimeoutMs
) {
}
