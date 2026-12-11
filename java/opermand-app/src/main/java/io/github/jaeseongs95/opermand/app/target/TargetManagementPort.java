package io.github.jaeseongs95.opermand.app.target;

import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;

/**
 * Primary use-case port for dynamic target server attachment, update, live hot-reload,
 * connection probing, and safe detachment from the Admin Console.
 */
public interface TargetManagementPort {

    ManagedInventoryView list();

    ManagedTargetMutationResult attach(AttachTargetCommand command, String actor);

    ManagedTargetMutationResult update(TargetId id, UpdateTargetCommand command, String actor);

    ManagedTargetDeleteResult detach(TargetId id, long expectedVersion, String actor);

    TargetConnectionTestView testConnection(TargetId id, String actor);

    record AttachTargetCommand(
        long expectedVersion,
        String targetId,
        String displayName,
        TargetOs os,
        boolean enabled,
        ProfileMode profileMode,
        String host,
        int port,
        String user,
        String trustedHostKey,
        String via,
        AuthMethod auth,
        String keyRef,
        String workdir,
        boolean cert,
        String keychainEntry,
        boolean tty,
        SecretValue privateKey,
        SecretValue password,
        SecretValue passphrase,
        String readProfile,
        String writeProfile,
        String allowedRoot,
        String posixPython,
        String windowsWorkdir,
        String windowsPython,
        Integer queueCapacity,
        Integer maxConcurrency,
        DesktopSettings desktop
    ) {
        public AttachTargetCommand {
            desktop = desktop != null ? desktop : new DesktopSettings.NoDesktop();
        }

        public AttachTargetCommand(
            long expectedVersion,
            String targetId,
            String displayName,
            TargetOs os,
            boolean enabled,
            ProfileMode profileMode,
            String host,
            int port,
            String user,
            String trustedHostKey,
            String via,
            AuthMethod auth,
            String keyRef,
            String workdir,
            boolean cert,
            String keychainEntry,
            boolean tty,
            SecretValue privateKey,
            SecretValue password,
            SecretValue passphrase,
            String readProfile,
            String writeProfile,
            String allowedRoot,
            String posixPython,
            String windowsWorkdir,
            String windowsPython,
            Integer queueCapacity,
            Integer maxConcurrency
        ) {
            this(
                expectedVersion, targetId, displayName, os, enabled, profileMode,
                host, port, user, trustedHostKey, via, auth, keyRef, workdir, cert, keychainEntry, tty,
                privateKey, password, passphrase, readProfile, writeProfile,
                allowedRoot, posixPython, windowsWorkdir, windowsPython, queueCapacity, maxConcurrency,
                new DesktopSettings.NoDesktop()
            );
        }
    }

    record UpdateTargetCommand(
        long expectedVersion,
        String displayName,
        TargetOs os,
        boolean enabled,
        ProfileMode profileMode,
        String host,
        int port,
        String user,
        String trustedHostKey,
        String via,
        AuthMethod auth,
        String keyRef,
        String workdir,
        boolean cert,
        String keychainEntry,
        boolean tty,
        SecretUpdateAction privateKeyAction,
        SecretValue privateKey,
        SecretUpdateAction passwordAction,
        SecretValue password,
        SecretUpdateAction passphraseAction,
        SecretValue passphrase,
        String readProfile,
        String writeProfile,
        String allowedRoot,
        String posixPython,
        String windowsWorkdir,
        String windowsPython,
        Integer queueCapacity,
        Integer maxConcurrency
    ) {
    }

    record ManagedInventoryView(
        long version,
        String updatedAt,
        List<ManagedTargetView> targets,
        List<ProfileChoice> profiles
    ) {

        public ManagedInventoryView {
            Objects.requireNonNull(updatedAt, "updatedAt");
            targets = List.copyOf(Objects.requireNonNull(targets, "targets"));
            profiles = List.copyOf(Objects.requireNonNull(profiles, "profiles"));
        }
    }

    record ManagedTargetView(
        String id,
        String displayName,
        String origin,
        String profileMode,
        boolean enabled,
        String os,
        String readProfile,
        String writeProfile,
        String credentialRevision,
        String host,
        int port,
        String user,
        String trustedHostKey,
        String via,
        String auth,
        String keyRef,
        String workdir,
        boolean cert,
        String keychainEntry,
        boolean tty,
        boolean hasStoredKey,
        boolean hasStoredPassword,
        boolean hasStoredPassphrase,
        String allowedRoot,
        String posixPython,
        String windowsWorkdir,
        String windowsPython,
        Integer queueCapacity,
        Integer maxConcurrency,
        String updatedAt
    ) {
    }

    record ProfileChoice(
        String alias,
        String host,
        int port,
        String user,
        String auth,
        String accessMode,
        String origin,
        String ownerTargetId
    ) {
    }

    record ManagedTargetMutationResult(long version, ManagedTargetView target) {

        public ManagedTargetMutationResult {
            Objects.requireNonNull(target, "target");
        }
    }

    record ManagedTargetDeleteResult(long version, String id) {

        public ManagedTargetDeleteResult {
            Objects.requireNonNull(id, "id");
        }
    }

    record TargetConnectionTestView(
        String id,
        boolean reachable,
        String statusCode,
        String summary,
        long latencyMs
    ) {

        public TargetConnectionTestView {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(statusCode, "statusCode");
            Objects.requireNonNull(summary, "summary");
        }
    }
}
