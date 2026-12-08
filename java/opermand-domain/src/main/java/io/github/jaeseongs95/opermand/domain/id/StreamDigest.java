package io.github.jaeseongs95.opermand.domain.id;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Incremental cryptographic digest and byte counter for streaming transfers, files, and fingerprints.
 * Access to the underlying digest stream is synchronized so instances are safe even if handed across threads.
 */
public final class StreamDigest {

    private static final int STREAM_BUFFER_BYTES = 65_536;

    private final DigestOutputStream stream;
    private long count;

    private StreamDigest(String algorithm) {
        try {
            MessageDigest localDigest = MessageDigest.getInstance(algorithm);
            this.stream = new DigestOutputStream(OutputStream.nullOutputStream(), localDigest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is required of every Java platform", e);
        }
    }

    /** Creates an incremental SHA-256 stream digester. */
    public static StreamDigest sha256() {
        return new StreamDigest("SHA-256");
    }

    /** Creates an incremental SHA-512 stream digester. */
    public static StreamDigest sha512() {
        return new StreamDigest("SHA-512");
    }

    /** Feeds all bytes of {@code bytes} into this digest. */
    public StreamDigest update(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return update(bytes, 0, bytes.length);
    }

    /** Feeds {@code length} bytes of {@code bytes} starting at {@code offset} into this digest. */
    public synchronized StreamDigest update(byte[] bytes, int offset, int length) {
        Objects.requireNonNull(bytes, "bytes");
        Objects.checkFromIndexSize(offset, length, bytes.length);
        try {
            stream.write(bytes, offset, length);
        } catch (IOException impossible) {
            throw new IllegalStateException("Null sink unexpectedly failed during digest update", impossible);
        }
        count += length;
        return this;
    }

    /** Streams and hashes a regular file without following symbolic links. */
    public StreamDigest updateFile(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read > 0) {
                    update(buffer, 0, read);
                }
            }
        }
        return this;
    }

    /** Total bytes fed into this digest so far. */
    public synchronized long count() {
        return count;
    }

    /** Finishes and resets this stream, returning a typed SHA-256 {@link Digest}. */
    public Digest finishSha256() {
        return Digest.of(finish());
    }

    /** Finishes and resets this stream, returning lowercase hexadecimal characters. */
    public String finishHex() {
        return HexFormat.of().formatHex(finish());
    }

    /** Finishes and resets this stream, returning raw digest bytes. */
    public synchronized byte[] finish() {
        byte[] result = stream.getMessageDigest().digest();
        count = 0L;
        return result;
    }
}
