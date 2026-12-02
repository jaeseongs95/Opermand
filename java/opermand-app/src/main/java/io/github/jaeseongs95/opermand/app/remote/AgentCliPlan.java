package io.github.jaeseongs95.opermand.app.remote;

import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;

/**
 * What it takes to install an agent CLI on one kind of target: the release and the fixed commands, in order, that unpack it, check it and switch to it
 * ({@code TargetPlatform#agentCliPlan}). The commands are portal constants (see {@link FixedRemoteCommand}); no part of a caller's input is in them.
 *
 * @param provider the tool
 * @param release the release the registry announced and the owner approved
 * @param commands the fixed commands the installer runs on the target, at least one
 */
public record AgentCliPlan(AgentCliProviderId provider, AgentRelease release, List<FixedRemoteCommand> commands) {

    /** Label of the unpack command required in every agent CLI installation plan. */
    public static final String UNPACK_STEP = "unpack";

    public AgentCliPlan {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(release, "release");
        commands = List.copyOf(commands);
        if (!release.provider().equals(provider)) {
            throw new IllegalArgumentException("The release is of another provider");
        }
        if (commands.isEmpty()) {
            throw new IllegalArgumentException("A plan has at least one command");
        }
    }

    /** Returns the unique unpack command for this plan; fails if the platform produced zero or multiple matching steps. */
    public FixedRemoteCommand unpackCommand() {
        List<FixedRemoteCommand> matching = commands.stream().filter(command -> command.label().equals(UNPACK_STEP)).toList();
        if (matching.size() != 1) {
            throw new IllegalStateException("The agent CLI plan has " + matching.size() + " commands for the step " + UNPACK_STEP);
        }
        return matching.get(0);
    }
}
