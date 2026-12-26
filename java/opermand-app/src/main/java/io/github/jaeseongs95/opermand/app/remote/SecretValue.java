package io.github.jaeseongs95.opermand.app.remote;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;

/**
 * A secret text (a password, a passphrase, a private key) that does not appear when it is printed, logged or put in an exception message: {@link #toString()} is a
 * fixed text, and so is the text of every record that holds one. The characters are copied in and out, and {@link #reveal()} is the one way to read them; its caller
 * is the code that hands the secret to the SSH library. The value is not cleared on a garbage collection and not a defense against a memory dump.
 */
public final class SecretValue {

    private final char[] characters;

    private SecretValue(char[] characters) {
        this.characters = characters;
    }

    /** A secret of the text, which is not empty. */
    public static SecretValue of(CharSequence text) {
        Objects.requireNonNull(text, "text");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("A secret is not empty");
        }
        char[] copy = new char[text.length()];
        for (int i = 0; i < copy.length; i++) {
            copy[i] = text.charAt(i);
        }
        return new SecretValue(copy);
    }

    /** A copy of the characters; the caller clears it when it is done. */
    public char[] reveal() {
        return characters.clone();
    }

    /** The number of characters. */
    public int length() {
        return characters.length;
    }

    /** Constant-time UTF-8 equality check against another secret without leaving temporary byte buffers uncleared. */
    public boolean constantTimeEquals(SecretValue other) {
        if (other == null) {
            return false;
        }
        char[] c1 = reveal();
        char[] c2 = other.reveal();
        try {
            byte[] b1 = encodeUtf8(c1);
            byte[] b2 = encodeUtf8(c2);
            try {
                return MessageDigest.isEqual(b1, b2);
            } finally {
                Arrays.fill(b1, (byte) 0);
                Arrays.fill(b2, (byte) 0);
            }
        } finally {
            Arrays.fill(c1, '\0');
            Arrays.fill(c2, '\0');
        }
    }

    /** Constant-time UTF-8 equality check against a candidate string without leaving temporary byte buffers uncleared. */
    public boolean constantTimeEquals(String presented) {
        if (presented == null || presented.isEmpty()) {
            return false;
        }
        char[] expected = reveal();
        try {
            byte[] expectedBytes = encodeUtf8(expected);
            byte[] presentedBytes = presented.getBytes(StandardCharsets.UTF_8);
            try {
                return MessageDigest.isEqual(expectedBytes, presentedBytes);
            } finally {
                Arrays.fill(expectedBytes, (byte) 0);
                Arrays.fill(presentedBytes, (byte) 0);
            }
        } finally {
            Arrays.fill(expected, '\0');
        }
    }

    /** Encodes {@code chars} as UTF-8 bytes and zeroes any backing array of the intermediate {@link ByteBuffer}. */
    public static byte[] encodeUtf8(char[] chars) {
        Objects.requireNonNull(chars, "chars");
        ByteBuffer buf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars));
        try {
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            return bytes;
        } finally {
            if (buf.hasArray()) {
                Arrays.fill(buf.array(), (byte) 0);
            }
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SecretValue secret && Arrays.equals(characters, secret.characters);
    }

    /** The length only, so the hash code tells nothing about the characters. */
    @Override
    public int hashCode() {
        return Integer.hashCode(characters.length);
    }

    @Override
    public String toString() {
        return "SecretValue[redacted]";
    }
}
