package io.github.jaeseongs95.opermand.domain.device;

import io.github.jaeseongs95.opermand.domain.text.Utf8Text;
import java.time.Instant;
import java.util.Objects;

/**
 * Result of issuing a new device token.
 * {@link #token()} holds the full {@code pdt1.<id>.<secret>} string once for the creation response and is redacted from {@link #toString()}.
 */
public record IssuedDeviceToken(DeviceTokenId id, String name, Instant createdAt, String token) {

    public IssuedDeviceToken {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(token, "token");
        if (Utf8Text.hasInvalidOrHiddenCharacters(name)) {
            throw new IllegalArgumentException("Device token name must be 1.." + DeviceToken.MAX_NAME_CHARS + " visible characters");
        }
        String trimmed = new Utf8Text(name).trimmed().value();
        if (trimmed.isEmpty() || trimmed.length() > DeviceToken.MAX_NAME_CHARS) {
            throw new IllegalArgumentException("Device token name must be 1.." + DeviceToken.MAX_NAME_CHARS + " visible characters");
        }
        name = trimmed;
        String prefix = "pdt1." + id.value() + ".";
        if (!token.startsWith(prefix) || token.length() <= prefix.length() || Utf8Text.hasInvalidOrHiddenCharacters(token)) {
            throw new IllegalArgumentException("Issued token must match pdt1.<id>.<secret>");
        }
        String secret = token.substring(prefix.length());
        if (new Utf8Text(secret).isBlank()
            || secret.codePoints().anyMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp))) {
            throw new IllegalArgumentException("Issued token must match pdt1.<id>.<secret>");
        }
    }

    @Override
    public String toString() {
        return "IssuedDeviceToken[id=" + id.value() + ", name=" + name + ", createdAt=" + createdAt + ", token=[redacted]]";
    }
}
