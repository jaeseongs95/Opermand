package io.github.jaeseongs95.opermand.app.policy;

import java.util.List;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;

/**
 * Review summary returned before applying a {@link CommandPolicyDocument} replacement.
 * The caller echoes {@code reviewToken} with {@code acknowledged = true} to commit the replacement.
 */
public record PolicyReview(
    long expectedRevision,
    String reviewToken,
    CommandPolicyDocument document,
    List<String> addedTargets,
    List<String> removedTargets,
    List<String> changedTargets
) {
    public PolicyReview {
        Objects.requireNonNull(reviewToken, "reviewToken");
        Objects.requireNonNull(document, "document");
        addedTargets = List.copyOf(addedTargets);
        removedTargets = List.copyOf(removedTargets);
        changedTargets = List.copyOf(changedTargets);
    }
}
