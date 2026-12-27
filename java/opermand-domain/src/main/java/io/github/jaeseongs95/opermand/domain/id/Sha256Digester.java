package io.github.jaeseongs95.opermand.domain.id;

import java.util.Objects;

/**
 * The SHA-256 implementation of {@link Digester}.
 */
public final class Sha256Digester implements Digester {

    @Override
    public Digest digest(byte[] data) {
        Objects.requireNonNull(data, "data");
        return StreamDigest.sha256().update(data).finishSha256();
    }
}
