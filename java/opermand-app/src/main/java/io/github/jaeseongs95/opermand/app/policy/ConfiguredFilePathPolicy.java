package io.github.jaeseongs95.opermand.app.policy;

import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import io.github.jaeseongs95.opermand.app.remote.FilePathPolicy;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyDecision;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.command.RuleLookup;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.path.PosixRemotePath;
import io.github.jaeseongs95.opermand.domain.path.RemotePath;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.TargetLookup;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.WindowsDirectory;

/**
 * Default {@link FilePathPolicy} resolving allowed-root confinement and test-server bypass from configured targets,
 * optional explicit root bindings, and the current {@link CommandPolicyStore}.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>Unknown target returns {@link PathPolicyDecision.Unconfirmed} (fail-closed).</li>
 *   <li>Active {@code testServer} rule (when test-server capability is available) returns {@link PathPolicyDecision.Bypass}.</li>
 *   <li>Explicitly configured allowed root for {@code target} returns {@link PathPolicyDecision.Enforce}.</li>
 *   <li>Windows target with configured {@code windows.workdir} confines paths to that directory; Windows target without
 *       any configured root fails closed with {@link PathPolicyDecision.Unconfirmed}.</li>
 *   <li>POSIX/Linux target with configured non-root {@code allowedRoot} confines paths via {@link PathPolicyDecision.Enforce}.</li>
 *   <li>POSIX/Linux target without an explicit or configured {@code allowedRoot} returns {@link PathPolicyDecision.NotApplicable}
 *       for owner-approved transfers, while automatic transfers fail closed to owner review in {@link io.github.jaeseongs95.opermand.app.operation.ApprovalJudge}
 *       unless {@code testServer} bypasses policy.</li>
 * </ol>
 */
public final class ConfiguredFilePathPolicy implements FilePathPolicy {

    private final TargetSource targets;
    private final CommandPolicyStore policies;
    private final Map<TargetId, RemotePath> explicitRoots;
    private final BooleanSupplier testServerAvailable;

    public ConfiguredFilePathPolicy(TargetSource targets, CommandPolicyStore policies) {
        this(targets, policies, Map.of(), () -> true);
    }

    public ConfiguredFilePathPolicy(
        TargetSource targets,
        CommandPolicyStore policies,
        Map<TargetId, RemotePath> explicitRoots,
        BooleanSupplier testServerAvailable
    ) {
        this.targets = Objects.requireNonNull(targets, "targets");
        this.policies = Objects.requireNonNull(policies, "policies");
        this.explicitRoots = Map.copyOf(Objects.requireNonNull(explicitRoots, "explicitRoots"));
        this.testServerAvailable = Objects.requireNonNull(testServerAvailable, "testServerAvailable");
    }

    @Override
    public PathPolicyDecision decide(TargetId target, RemotePath path) {
        if (target == null || !(targets.lookup(target) instanceof TargetLookup.Found found)) {
            return new PathPolicyDecision.Unconfirmed();
        }
        ResolvedTarget resolved = found.target();
        TargetPolicy targetPolicy = policies.targetPolicy(target);
        RuleLookup lookup = targetPolicy.ruleFor(target, resolved.connection(), resolved.target().writeProfile(), resolved.target().os());
        if (lookup instanceof RuleLookup.Rule rule && rule.rule().testServer().isOn() && testServerAvailable.getAsBoolean()) {
            return new PathPolicyDecision.Bypass();
        }
        RemotePath explicit = explicitRoots.get(target);
        if (explicit != null) {
            return new PathPolicyDecision.Enforce(explicit);
        }
        if (resolved.target().os() == TargetOs.WINDOWS) {
            if (resolved.target().windows().workdir() instanceof Setting.Given<WindowsDirectory> workdir
                && !workdir.value().isDriveRoot()) {
                return new PathPolicyDecision.Enforce(PathSyntax.WINDOWS.path(workdir.value().value()));
            }
            return new PathPolicyDecision.Unconfirmed();
        }
        if (resolved.target().os() == TargetOs.LINUX
            && resolved.target().allowedRoot() instanceof Setting.Given<PosixRemotePath> root
            && !root.value().basename().isEmpty()) {
            return new PathPolicyDecision.Enforce(root.value());
        }
        return new PathPolicyDecision.NotApplicable();
    }
}
