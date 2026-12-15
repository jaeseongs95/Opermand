package io.github.jaeseongs95.opermand.domain.command;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the owner allowed for one target: which command names run without asking, which are never run, and the switches for sudo, file transfer, source code and the
 * test server (command-policy.mjs:43-71). A rule belongs to one target, its connection identity ({@link TargetConnection}), write profile and operating system (
 * ); a rule written for another machine, account, authentication method, write profile or operating system does not apply.
 *
 * <p>A switch that 2.x left out of a stored rule is {@link Toggle#OFF}; the rule never has an "unknown" switch.
 */
public record TargetRule(TargetId targetId, TargetConnection targetConnection, ProfileAlias profile, TargetOs os, CommandNames commands, CommandNames deniedCommands,
                         Toggle automaticUploads, Toggle automaticDownloads, Toggle automaticSudo, Toggle testServer, SourceContract sourceExecutionContract) {

    private static final String SUDO = "sudo";
    /** What splits a command line into the words a denied name is looked for in (command-policy.mjs:98): everything that cannot be part of a program name. */
    private static final Pattern NOT_A_NAME_CHARACTER = Pattern.compile("[^A-Za-z0-9_.+-]+");
    private static final Pattern POSIX_OBFUSCATION = Pattern.compile("['\"\\\\]+");
    private static final Pattern WINDOWS_OBFUSCATION = Pattern.compile("[`'^\"\\u2018-\\u201e]+");
    private static final Pattern PATH_SEPARATOR = Pattern.compile("[\\\\/]");

    public TargetRule {
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetConnection, "targetConnection");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(os, "os");
        Objects.requireNonNull(commands, "commands");
        Objects.requireNonNull(deniedCommands, "deniedCommands");
        Objects.requireNonNull(automaticUploads, "automaticUploads");
        Objects.requireNonNull(automaticDownloads, "automaticDownloads");
        Objects.requireNonNull(automaticSudo, "automaticSudo");
        Objects.requireNonNull(testServer, "testServer");
        Objects.requireNonNull(sourceExecutionContract, "sourceExecutionContract");
        requireNamesOfPlatform(commands, os);
        requireNamesOfPlatform(deniedCommands, os);
    }

    private static void requireNamesOfPlatform(CommandNames names, TargetOs os) {
        for (PolicyName name : names.names()) {
            boolean windowsName = name instanceof WindowsPolicyName;
            if (windowsName != (os == TargetOs.WINDOWS)) {
                throw new IllegalArgumentException("A rule for a " + os.wire() + " target lists " + os.wire() + " command names only: " + name.text());
            }
        }
    }

    /**
     * True when a denied name is among the names the grammar found in the command, or is one of the words of the command text. The second part is a
     * conservative scan that catches what a grammar does not know (a name inside an argument, a path, a quoted string): {@code sudo /bin/rm /tmp/x} is denied by a
     * rule that denies {@code rm} (command-policy.mjs:98).
     */
    public boolean denies(CommandLineAnalysis analysis, CommandText command) {
        return deniesWords(analysis, command.value());
    }

    /**
     * The same judgement for text that is not a command line but is run with one, such as the source and the arguments of a submitted program
     * (command-automation.mjs:25 {@code sourceDenied}).
     */
    public boolean deniesWords(CommandLineAnalysis analysis, String text) {
        if (deniedCommands.isEmpty()) {
            return false;
        }
        Set<String> words = new HashSet<>();
        if (os == TargetOs.WINDOWS) {
            String lower = text.toLowerCase(Locale.ROOT);
            words.addAll(List.of(NOT_A_NAME_CHARACTER.split(lower)));
            String stripped = WINDOWS_OBFUSCATION.matcher(lower).replaceAll("");
            words.addAll(List.of(NOT_A_NAME_CHARACTER.split(stripped)));
            for (String analyzed : analysis.names()) {
                words.add(analyzed.toLowerCase(Locale.ROOT));
            }
            for (String key : deniedCommands.keys()) {
                String lowerKey = key.toLowerCase(Locale.ROOT);
                if (words.contains(lowerKey)) {
                    return true;
                }
                String[] segments = PATH_SEPARATOR.split(lowerKey);
                if (words.contains(segments[segments.length - 1])) {
                    return true;
                }
            }
            return false;
        }
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(text)));
        String stripped = POSIX_OBFUSCATION.matcher(text).replaceAll("");
        words.addAll(List.of(NOT_A_NAME_CHARACTER.split(stripped)));
        words.addAll(analysis.names());
        return deniedCommands.keys().stream().anyMatch(words::contains);
    }

    /**
     * True when every name of the command is one the owner approved: the grammar is sure of all names, and each is listed (for {@code sudo}: the
     * {@code automaticSudo} switch is on). The command line may still need the full evaluation; this only answers the name match (command-automation.mjs:141).
     */
    public boolean approves(CommandLineAnalysis analysis) {
        if (!analysis.isComplete()) {
            return false;
        }
        for (String name : analysis.names()) {
            boolean approved = os == TargetOs.LINUX && SUDO.equals(name) ? automaticSudo.isOn() : commands.containsKey(name);
            if (!approved) {
                return false;
            }
        }
        return true;
    }

    /**
     * The names that count as pre-approved for the evaluator and for the statement of explicit approval: on a POSIX target the listed names without
     * {@code sudo}, plus {@code sudo} only when its switch is on; on Windows all listed names (command-automation.mjs:35).
     */
    public List<PolicyName> preapprovedNames() {
        List<PolicyName> approved = new ArrayList<>();
        for (PolicyName name : commands.names()) {
            if (os == TargetOs.LINUX && SUDO.equals(name.key())) {
                continue;
            }
            approved.add(name);
        }
        if (os == TargetOs.LINUX && automaticSudo.isOn()) {
            approved.add(new LinuxPolicyName(SUDO));
        }
        return List.copyOf(approved);
    }

    /** True when this rule matches the given target, connection identity, write profile and operating system. */
    public boolean appliesTo(TargetId target, TargetConnection connection, ProfileAlias writeProfile, TargetOs targetOs) {
        return targetId.equals(target) && targetConnection.equals(connection) && profile.equals(writeProfile) && os == targetOs;
    }
}
