package io.github.jaeseongs95.opermand.domain.command;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The names one side of a rule lists (approved or denied): at most 128, no two with the same comparison key (command-policy.mjs:43-71). The order the owner
 * wrote is kept.
 */
public final class CommandNames {

    /** The most names a rule lists on one side. */
    public static final int MAX_NAMES = 128;

    private final List<PolicyName> names;
    private final Set<String> keyIndex;

    public CommandNames(List<PolicyName> names) {
        List<PolicyName> copy = List.copyOf(names);
        if (copy.size() > MAX_NAMES) {
            throw new IllegalArgumentException("A rule lists at most " + MAX_NAMES + " command names");
        }
        Set<String> seen = new HashSet<>(Math.max(16, copy.size() * 2));
        for (PolicyName name : copy) {
            if (!seen.add(name.key())) {
                throw new IllegalArgumentException("A rule lists a command name once: " + name.text());
            }
        }
        this.names = copy;
        this.keyIndex = Set.copyOf(seen);
    }

    /** The command names in configured order. */
    public List<PolicyName> names() {
        return names;
    }

    /** No name at all. */
    public static CommandNames none() {
        return new CommandNames(List.of());
    }

    public boolean isEmpty() {
        return names.isEmpty();
    }

    /** True when a listed name has this comparison key. */
    public boolean containsKey(String key) {
        return key != null && keyIndex.contains(key);
    }

    /** True when every given key is listed. */
    public boolean containsAllKeys(List<String> keys) {
        return keyIndex.containsAll(keys);
    }

    /** The comparison keys, in the order the names were written. */
    public List<String> keys() {
        return names.stream().map(PolicyName::key).toList();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CommandNames that && names.equals(that.names);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(names);
    }

    @Override
    public String toString() {
        return "CommandNames[names=" + names + "]";
    }
}
