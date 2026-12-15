package io.github.jaeseongs95.opermand.domain.text;

/** The source text of a script a caller asks to run: 1 to 16384 UTF-8 bytes, no NUL, and no hidden or control characters besides TAB, LF and CR LF. */
public record SourceText(String value) {

    /** The upper bound of a source text in UTF-8 bytes. */
    public static final int MAX_BYTES = 16384;

    public SourceText {
        Utf8Text text = new Utf8Text(value);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("A source text is not empty");
        }
        if (text.byteLength() > MAX_BYTES) {
            throw new IllegalArgumentException("A source text is at most " + MAX_BYTES + " UTF-8 bytes");
        }
        if (value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A source text has no NUL");
        }
        if (text.hasHiddenCharactersBesidesLayout()) {
            throw new IllegalArgumentException("A source text has a hidden or control character besides TAB, LF and CR LF");
        }
    }

    public int byteLength() {
        return new Utf8Text(value).byteLength();
    }
}
