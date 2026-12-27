package io.github.jaeseongs95.opermand.domain.text;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Text that can be written as UTF-8: no lone surrogate. It knows the text rules every command, path and context shares: its UTF-8 length, the "hidden" characters
 * that change how text is shown without being visible, and the white space rules of 2.x (a JavaScript {@code trim}, which also removes the no-break space and the
 * byte order mark that {@link String#strip()} keeps).
 */
public record Utf8Text(String value) {

    /** The layout a shell command may contain: paired CR LF, LF and TAB. */
    private static final Pattern LAYOUT = Pattern.compile("\\r\\n|\\n|\\t");

    public Utf8Text {
        Objects.requireNonNull(value, "value");
        if (!isWellFormed(value)) {
            throw new IllegalArgumentException("The text has a lone surrogate and cannot be written as UTF-8");
        }
    }

    /** The number of bytes of the UTF-8 encoding. */
    public int byteLength() {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    /** True when the text is empty or only white space in the JavaScript sense. */
    public boolean isBlank() {
        return value.codePoints().allMatch(Utf8Text::isEcmaWhitespace);
    }

    /** True when the first or the last character is white space in the JavaScript sense. */
    public boolean hasOuterWhitespace() {
        if (value.isEmpty()) {
            return false;
        }
        return isEcmaWhitespace(value.codePointAt(0)) || isEcmaWhitespace(value.codePointBefore(value.length()));
    }

    /** The text without the leading and trailing white space of the JavaScript sense. */
    public Utf8Text trimmed() {
        int start = 0;
        int end = value.length();
        while (start < end && isEcmaWhitespace(value.codePointAt(start))) {
            start += Character.charCount(value.codePointAt(start));
        }
        while (end > start && isEcmaWhitespace(value.codePointBefore(end))) {
            end -= Character.charCount(value.codePointBefore(end));
        }
        return new Utf8Text(value.substring(start, end));
    }

    /** True when any hidden, control, bidirectional, invisible-filler, or format character is present. */
    public boolean hasHiddenCharacters() {
        return value.codePoints().anyMatch(Utf8Text::isHiddenCodePoint);
    }

    /** True when the text has a lone surrogate or any hidden, control, bidirectional, invisible-filler, or format character. */
    public static boolean hasInvalidOrHiddenCharacters(String text) {
        return !isWellFormed(text) || new Utf8Text(text).hasHiddenCharacters();
    }

    /** True when a hidden character is present after the layout (paired CR LF, LF, TAB) is taken out. A lone CR is hidden. */
    public boolean hasHiddenCharactersBesidesLayout() {
        return LAYOUT.matcher(value).replaceAll("").codePoints().anyMatch(Utf8Text::isHiddenCodePoint);
    }

    /**
     * Rejects hidden characters that can disguise commands, contexts, or filenames in approval UIs.
     *
     * <p>Covered categories include control (Cc), format (Cf — including BiDi marks/overrides, ZWSP/ZWNJ/ZWJ, soft hyphen, BOM, and Unicode Tag characters),
     * and line/paragraph separators (Zl/Zp).
     * Also rejected are assigned Mongolian Free Variation Selectors ({@code U+180B..U+180F}), remaining {@code Default_Ignorable_Code_Point} ranges
     * ({@code U+2060..U+206F}, {@code U+E0000..U+E0FFF}), and Variation Selectors ({@code U+FE00..U+FE0F}, {@code U+E0100..U+E01EF}).
     * The remaining rejected points are Braille Pattern Blank ({@code U+2800}), Object Replacement and Replacement Characters ({@code U+FFFC..U+FFFD}),
     * interlinear annotations/specials ({@code U+FFF0..U+FFFB}), and Unicode noncharacters ({@code U+FDD0..U+FDEF} and {@code U+xxFFFE..U+xxFFFF} across planes 0..16).
     * Finally, invisible filler code points ({@code U+034F}, {@code U+115F}, {@code U+1160}, {@code U+17B4}, {@code U+17B5}, {@code U+3164}, {@code U+FFA0}) are rejected.
     */
    public static boolean isHiddenCodePoint(int cp) {
        int type = Character.getType(cp);
        if (type == Character.CONTROL || type == Character.FORMAT
            || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
            return true;
        }
        return cp == 0x034F || cp == 0x115F || cp == 0x1160 || cp == 0x17B4 || cp == 0x17B5
            || cp == 0x2800 || cp == 0x3164 || cp == 0xFFA0
            || (cp >= 0x180B && cp <= 0x180F)
            || (cp >= 0x2060 && cp <= 0x206F)
            || (cp >= 0xFDD0 && cp <= 0xFDEF)
            || (cp >= 0xFE00 && cp <= 0xFE0F)
            || (cp >= 0xFFF0 && cp <= 0xFFFF)
            || (cp >= 0xE0000 && cp <= 0xE0FFF)
            || (cp >= 0 && cp <= 0x10FFFF && (cp & 0xFFFF) >= 0xFFFE);
    }

    private static boolean isEcmaWhitespace(int codePoint) {
        return codePoint == '\t' || codePoint == '\n' || codePoint == 0x0B || codePoint == 0x0C || codePoint == '\r' || codePoint == 0xFEFF
            || codePoint == 0x2028 || codePoint == 0x2029 || Character.getType(codePoint) == Character.SPACE_SEPARATOR;
    }

    /** True when the text has no lone surrogate, that is, when it can be written as UTF-8. A pure judgment of the argument; no exception is thrown for a bad text. */
    public static boolean isWellFormed(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    i++;
                } else {
                    return false;
                }
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }
}
