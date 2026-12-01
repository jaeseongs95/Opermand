package io.github.jaeseongs95.opermand.domain.attachment;

import java.util.HexFormat;
import java.util.Objects;
import java.util.random.RandomGenerator;

import org.springframework.stereotype.Component;

/** Makes attachment ids: 24 random bytes as 48 lowercase hex characters. */
@Component
public final class AttachmentIdGenerator {

    private static final int RANDOM_BYTES = 24;

    private final RandomGenerator random;

    public AttachmentIdGenerator(RandomGenerator random) {
        this.random = Objects.requireNonNull(random, "random");
    }

    public AttachmentId next() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return new AttachmentId(HexFormat.of().formatHex(bytes));
    }
}
