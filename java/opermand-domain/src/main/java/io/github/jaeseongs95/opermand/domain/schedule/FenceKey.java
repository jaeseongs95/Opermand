package io.github.jaeseongs95.opermand.domain.schedule;

import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.util.Objects;

/** A fenced resource: a conflict key on a target at a revision. While an operation holds or has left it unknown, no other operation on it is started (2.x operation-store.mjs:257). */
public record FenceKey(TargetId targetId, TargetRevision targetRevision, String conflictKey) {

    public FenceKey {
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(targetRevision, "targetRevision");
        Objects.requireNonNull(conflictKey, "conflictKey");
        if (conflictKey.isEmpty() || conflictKey.length() > 512 || Utf8Text.hasInvalidOrHiddenCharacters(conflictKey)) {
            throw new IllegalArgumentException("A conflict key is 1 to 512 visible characters");
        }
    }
}
