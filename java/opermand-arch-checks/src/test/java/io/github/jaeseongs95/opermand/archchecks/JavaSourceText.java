package io.github.jaeseongs95.opermand.archchecks;

import java.util.List;
import java.util.Locale;

/**
 * Shared package-private Java source lexing, Unicode escape translation, and printf formatting helpers
 * used by {@link AuditRecordSqlScanner} and {@link SourceRules} so the two scanners never drift.
 */
final class JavaSourceText {

    private JavaSourceText() {
    }

    /**
     * Implements JLS 3.3 Unicode escape translation: an odd backslash followed by one or more {@code 'u'} characters
     * and four hex digits becomes the corresponding UTF-16 code unit; backslash pairs pass through unchanged so
     * {@code \\u0044} does not decode.
     */
    static String translateJavaUnicodeEscapes(String source) {
        if (!source.contains("\\u")) {
            return source;
        }
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        for (int i = 0; i < len; i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                if (i + 1 < len && source.charAt(i + 1) == '\\') {
                    out.append("\\\\");
                    i++;
                    continue;
                }
                int u = i + 1;
                while (u < len && source.charAt(u) == 'u') {
                    u++;
                }
                if (u > i + 1 && u + 4 <= len) {
                    int value = parseHex(source, u, 4);
                    if (value >= 0) {
                        out.append((char) value);
                        i = u + 3;
                        continue;
                    }
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    static int parseHex(String text, int start, int length) {
        int value = 0;
        for (int i = 0; i < length; i++) {
            int digit = asciiHexDigit(text.charAt(start + i));
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    static int asciiHexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }

    static int skipJavaTrivia(String text, int start) {
        int pos = start;
        int len = text.length();
        while (pos < len) {
            char ch = text.charAt(pos);
            if (Character.isWhitespace(ch)) {
                pos++;
            } else if (ch == '/' && pos + 1 < len && (text.charAt(pos + 1) == '/' || text.charAt(pos + 1) == '*')) {
                pos = skipComment(text, pos);
            } else {
                break;
            }
        }
        return pos;
    }

    static int skipComment(String text, int start) {
        int len = text.length();
        if (text.charAt(start + 1) == '/') {
            return skipToLineBreak(text, start + 2);
        }
        int end = text.indexOf("*/", start + 2);
        return end < 0 ? len : end + 2;
    }

    static int skipToLineBreak(String text, int start) {
        int i = start;
        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    static int skipJavaLiteral(String text, int start) {
        int len = text.length();
        char quote = text.charAt(start);
        if (quote == '"' && start + 2 < len && text.charAt(start + 1) == '"' && text.charAt(start + 2) == '"') {
            int i = start + 3;
            while (i < len) {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < len) {
                    i += 2;
                } else if (c == '"' && i + 2 < len && text.charAt(i + 1) == '"' && text.charAt(i + 2) == '"') {
                    return i + 3;
                } else {
                    i++;
                }
            }
            return len;
        }
        int i = start + 1;
        while (i < len) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i += 2;
            } else if (c == quote) {
                return i + 1;
            } else {
                i++;
            }
        }
        return len;
    }

    static int findMatchingCloseParen(String source, int startAfterOpen) {
        int depth = 1;
        int len = source.length();
        for (int i = startAfterOpen; i < len; ) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = skipComment(source, i);
                continue;
            }
            if (c == '"' || c == '\'') {
                i = skipJavaLiteral(source, i);
                continue;
            }
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return -1;
    }

    static boolean isWordBoundaryBefore(String source, int index) {
        return index == 0 || !Character.isJavaIdentifierPart(source.charAt(index - 1));
    }

    /**
     * Parses a decimal argument position immediately before {@code '$'} with bounded length (max 9 digits) so
     * adversarial inputs like {@code %9999999999999$s} cannot overflow {@code int}.
     */
    static int parseBoundedPosition(String digits) {
        if (digits.isEmpty() || digits.length() > 9) {
            return -1;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * Substitutes sequential ({@code %s}, {@code %S}) and positional ({@code %1$s}, {@code %2$S}) format specifiers
     * using {@code args}, unescaping {@code %%}.
     */
    static String applyPrintfFormat(String template, List<String> args) {
        StringBuilder out = new StringBuilder(template.length() + 16);
        int argIndex = 0;
        int i = 0;
        int len = template.length();
        while (i < len) {
            char c = template.charAt(i);
            if (c == '%' && i + 1 < len) {
                if (template.charAt(i + 1) == '%') {
                    out.append('%');
                    i += 2;
                    continue;
                }
                int p = i + 1;
                int digitsStart = p;
                while (p < len && Character.isDigit(template.charAt(p))) {
                    p++;
                }
                int explicitPos = -1;
                if (p > digitsStart && p < len && template.charAt(p) == '$') {
                    explicitPos = parseBoundedPosition(template.substring(digitsStart, p));
                    p++;
                } else {
                    p = i + 1;
                }
                while (p < len && (template.charAt(p) == '-' || template.charAt(p) == '+' || template.charAt(p) == '0'
                    || template.charAt(p) == ' ' || Character.isDigit(template.charAt(p)) || template.charAt(p) == '.')) {
                    p++;
                }
                if (p < len && (template.charAt(p) == 's' || template.charAt(p) == 'S'
                    || template.charAt(p) == 'c' || template.charAt(p) == 'C')) {
                    int idx = explicitPos > 0 ? explicitPos - 1 : argIndex++;
                    if (idx >= 0 && idx < args.size()) {
                        String val = args.get(idx);
                        char conv = template.charAt(p);
                        out.append((conv == 'S' || conv == 'C') ? val.toUpperCase(Locale.ROOT) : val);
                    }
                    i = p + 1;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /**
     * Skips a {@code String.join(...)} collection wrapper prefix such as {@code List.of(}, {@code Set.of(},
     * {@code Arrays.asList(}, or {@code new String[]{}.
     */
    static int trySkipJoinWrapper(String source, int start) {
        int i = start;
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        if (source.startsWith("List", i) || source.startsWith("Set", i)) {
            int typeLen = source.startsWith("List", i) ? 4 : 3;
            int dot = skipJavaTrivia(source, i + typeLen);
            if (dot < source.length() && source.charAt(dot) == '.') {
                int m = skipJavaTrivia(source, dot + 1);
                if (source.startsWith("of", m) && (m + 2 >= source.length() || !Character.isJavaIdentifierPart(source.charAt(m + 2)))) {
                    int open = skipJavaTrivia(source, m + 2);
                    if (open < source.length() && source.charAt(open) == '(') {
                        return open + 1;
                    }
                }
            }
        }
        if (source.startsWith("Arrays", i)) {
            int dot = skipJavaTrivia(source, i + 6);
            if (dot < source.length() && source.charAt(dot) == '.') {
                int m = skipJavaTrivia(source, dot + 1);
                if (source.startsWith("asList", m) && (m + 6 >= source.length() || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                    int open = skipJavaTrivia(source, m + 6);
                    if (open < source.length() && source.charAt(open) == '(') {
                        return open + 1;
                    }
                }
            }
        }
        if (source.startsWith("new", start)) {
            int p = skipJavaTrivia(source, start + 3);
            if (source.startsWith("java.lang.", p)) {
                p += "java.lang.".length();
            }
            if (source.startsWith("String", p)) {
                p = skipJavaTrivia(source, p + 6);
                if (p < source.length() && source.charAt(p) == '[') {
                    p = skipJavaTrivia(source, p + 1);
                    if (p < source.length() && source.charAt(p) == ']') {
                        p = skipJavaTrivia(source, p + 1);
                        if (p < source.length() && source.charAt(p) == '{') {
                            return p + 1;
                        }
                    }
                }
            }
        }
        return -1;
    }

    /** Parses {@code new String(new byte[]{...} [, charset])} into raw UTF-8/ISO-8859-1 bytes text. */
    static int tryReadByteArrayString(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipJavaTrivia(source, start + 3);
        if (source.startsWith("java.lang.", i)) {
            i += "java.lang.".length();
        }
        if (!source.startsWith("String", i) || (i + 6 < len && Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
            return -1;
        }
        i = skipJavaTrivia(source, i + 6);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("new", i) || (i + 3 < len && Character.isJavaIdentifierPart(source.charAt(i + 3)))) {
            return -1;
        }
        i = skipJavaTrivia(source, i + 3);
        if (!source.startsWith("byte", i) || (i + 4 < len && Character.isJavaIdentifierPart(source.charAt(i + 4)))) {
            return -1;
        }
        i = skipJavaTrivia(source, i + 4);
        if (i >= len || source.charAt(i) != '[') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != ']') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != '{') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        while (i < len && source.charAt(i) != '}') {
            i = skipOptionalByteCast(source, i);
            if (i >= len) {
                return -1;
            }
            if (source.charAt(i) == '\'') {
                StringBuilder chOut = new StringBuilder(1);
                int nextPos = readJavaStringOrCharLiteral(source, i, chOut);
                if (nextPos <= i || chOut.length() != 1) {
                    return -1;
                }
                bytes.write(chOut.charAt(0) & 0xFF);
                i = nextPos;
            } else {
                int numStart = i;
                if (source.charAt(i) == '-') {
                    i++;
                }
                if (i + 1 < len && source.charAt(i) == '0' && (source.charAt(i + 1) == 'x' || source.charAt(i + 1) == 'X')) {
                    i += 2;
                    int hexStart = i;
                    while (i < len && asciiHexDigit(source.charAt(i)) >= 0) {
                        i++;
                    }
                    if (i == hexStart) {
                        return -1;
                    }
                    int val = parseHex(source, hexStart, i - hexStart);
                    if (val < 0 || val > 255) {
                        return -1;
                    }
                    bytes.write(val);
                } else {
                    int decStart = i;
                    while (i < len && Character.isDigit(source.charAt(i))) {
                        i++;
                    }
                    if (i == decStart) {
                        return -1;
                    }
                    try {
                        String rawNum = source.substring(numStart, i);
                        int parsed = (rawNum.length() > 1 && rawNum.charAt(0) == '0')
                            ? Integer.parseInt(rawNum, 8)
                            : Integer.parseInt(rawNum);
                        bytes.write(parsed & 0xFF);
                    } catch (NumberFormatException ignored) {
                        return -1;
                    }
                }
            }
            i = skipJavaTrivia(source, i);
            if (i < len && source.charAt(i) == ',') {
                i = skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != '}' || bytes.size() == 0) {
            return -1;
        }
        int close = findMatchingCloseParen(source, i + 1);
        if (close < 0) {
            return -1;
        }
        out.append(bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        return close;
    }

    /** Parses {@code new String(new char[]{...})} (and bare {@code new char[]{...}}). */
    static int tryReadCharArrayString(String source, int start, StringBuilder out) {
        int len = source.length();
        int i = skipJavaTrivia(source, start + 3);
        boolean wrappedInNewString = false;
        int tmp = i;
        if (source.startsWith("java.lang.", tmp)) {
            tmp += "java.lang.".length();
        }
        if (source.startsWith("String", tmp) && (tmp + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(tmp + 6)))) {
            int open = skipJavaTrivia(source, tmp + 6);
            if (open < len && source.charAt(open) == '(') {
                int innerNew = skipJavaTrivia(source, open + 1);
                if (source.startsWith("new", innerNew) && (innerNew + 3 >= len || !Character.isJavaIdentifierPart(source.charAt(innerNew + 3)))) {
                    wrappedInNewString = true;
                    i = skipJavaTrivia(source, innerNew + 3);
                }
            }
        }
        if (!source.startsWith("char", i) || (i + 4 < len && Character.isJavaIdentifierPart(source.charAt(i + 4)))) {
            return -1;
        }
        i = skipJavaTrivia(source, i + 4);
        if (i >= len || source.charAt(i) != '[') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != ']') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (i >= len || source.charAt(i) != '{') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        while (i < len && source.charAt(i) != '}') {
            if (source.charAt(i) == '\'') {
                int j = i + 1;
                if (j >= len) {
                    return -1;
                }
                char ch;
                if (source.charAt(j) == '\\' && j + 1 < len) {
                    j++;
                    char esc = source.charAt(j++);
                    ch = switch (esc) {
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        case '\\' -> '\\';
                        case '\'' -> '\'';
                        case '"' -> '"';
                        default -> esc;
                    };
                } else {
                    ch = source.charAt(j++);
                }
                if (j >= len || source.charAt(j) != '\'') {
                    return -1;
                }
                out.append(ch);
                i = j + 1;
            } else if (Character.isDigit(source.charAt(i))) {
                int numStart = i;
                while (i < len && Character.isDigit(source.charAt(i))) {
                    i++;
                }
                try {
                    out.append((char) Integer.parseInt(source.substring(numStart, i)));
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            } else {
                return -1;
            }
            i = skipJavaTrivia(source, i);
            if (i < len && source.charAt(i) == ',') {
                i = skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != '}' || out.isEmpty()) {
            return -1;
        }
        int afterBrace = i + 1;
        if (!wrappedInNewString) {
            return afterBrace;
        }
        int close = findMatchingCloseParen(source, afterBrace);
        return close < 0 ? -1 : close;
    }

    /** Parses {@code new [java.lang.]StringBuilder([capacity|string]).append(...)[.toString()]}. */
    static int skipStringBuilderCtorPrefix(String source, int start) {
        int len = source.length();
        int i = skipJavaTrivia(source, start + 3);
        if (source.startsWith("java.lang.", i)) {
            i += "java.lang.".length();
        }
        if (source.startsWith("StringBuilder", i)) {
            i += "StringBuilder".length();
        } else if (source.startsWith("StringBuffer", i)) {
            i += "StringBuffer".length();
        } else {
            return -1;
        }
        return skipJavaTrivia(source, i);
    }

    private static int skipOptionalByteCast(String source, int start) {
        int len = source.length();
        int p = skipJavaTrivia(source, start);
        if (p >= len || source.charAt(p) != '(') {
            return p;
        }
        int inner = skipJavaTrivia(source, p + 1);
        if (!source.startsWith("byte", inner) || (inner + 4 < len && Character.isJavaIdentifierPart(source.charAt(inner + 4)))) {
            return p;
        }
        int close = skipJavaTrivia(source, inner + 4);
        if (close < len && source.charAt(close) == ')') {
            return skipJavaTrivia(source, close + 1);
        }
        return p;
    }

    /**
     * Reads a Java string literal, text block, or character literal starting at {@code start}, decoding JLS escapes
     * including octal escapes ({@code \0..\377}), text-block line continuations ({@code \<newline>}), and {@code \s}.
     */
    static int readJavaStringOrCharLiteral(String source, int start, StringBuilder out) {
        int len = source.length();
        if (start >= len) {
            return -1;
        }
        char quote = source.charAt(start);
        if (quote != '"' && quote != '\'') {
            return -1;
        }
        if (quote == '"' && start + 2 < len && source.charAt(start + 1) == '"' && source.charAt(start + 2) == '"') {
            int i = start + 3;
            while (i < len && (source.charAt(i) == ' ' || source.charAt(i) == '\t' || source.charAt(i) == '\f')) {
                i++;
            }
            if (i < len && source.charAt(i) == '\r') {
                i++;
            }
            if (i < len && source.charAt(i) == '\n') {
                i++;
            }
            while (i < len) {
                char c = source.charAt(i);
                if (c == '\\' && i + 1 < len) {
                    char next = source.charAt(i + 1);
                    if (next == '\n') {
                        i += 2;
                        continue;
                    }
                    if (next == '\r') {
                        i += (i + 2 < len && source.charAt(i + 2) == '\n') ? 3 : 2;
                        continue;
                    }
                    i = appendDecodedJavaEscape(source, i + 1, out);
                } else if (c == '"' && i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    return i + 3;
                } else {
                    out.append(c);
                    i++;
                }
            }
            return -1;
        }
        int i = start + 1;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendDecodedJavaEscape(source, i + 1, out);
            } else if (c == quote) {
                return i + 1;
            } else {
                out.append(c);
                i++;
            }
        }
        return -1;
    }

    static int appendDecodedJavaEscape(String source, int escPos, StringBuilder out) {
        char esc = source.charAt(escPos);
        switch (esc) {
            case 'n' -> {
                out.append('\n');
                return escPos + 1;
            }
            case 'r' -> {
                out.append('\r');
                return escPos + 1;
            }
            case 't' -> {
                out.append('\t');
                return escPos + 1;
            }
            case 'b' -> {
                out.append('\b');
                return escPos + 1;
            }
            case 'f' -> {
                out.append('\f');
                return escPos + 1;
            }
            case 's' -> {
                out.append(' ');
                return escPos + 1;
            }
            case '\\', '"', '\'' -> {
                out.append(esc);
                return escPos + 1;
            }
            default -> {
                if (esc >= '0' && esc <= '7') {
                    int val = esc - '0';
                    int p = escPos + 1;
                    int maxDigits = esc <= '3' ? 3 : 2;
                    int count = 1;
                    while (count < maxDigits && p < source.length()) {
                        char d = source.charAt(p);
                        if (d < '0' || d > '7') {
                            break;
                        }
                        val = (val << 3) | (d - '0');
                        p++;
                        count++;
                    }
                    out.append((char) val);
                    return p;
                }
                out.append(esc);
                return escPos + 1;
            }
        }
    }

    /** Evaluates static {@code .substring(begin)} or {@code .substring(begin, end)} on {@code base}. */
    static String applyStaticSubstring(String base, String argsBody) {
        String trimmed = argsBody.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int comma = trimmed.indexOf(',');
        try {
            if (comma < 0) {
                int begin = Integer.parseInt(trimmed);
                return begin >= 0 && begin <= base.length() ? base.substring(begin) : null;
            }
            int begin = Integer.parseInt(trimmed.substring(0, comma).trim());
            int end = Integer.parseInt(trimmed.substring(comma + 1).trim());
            return begin >= 0 && end >= begin && end <= base.length() ? base.substring(begin, end) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** Returns true if {@code source[start..end)} is a plain decimal integer literal (e.g. {@code StringBuilder(64)}). */
    static boolean isDecimalIntegerLiteral(String source, int start, int end) {
        int s = skipJavaTrivia(source, start);
        int e = end;
        while (e > s && Character.isWhitespace(source.charAt(e - 1))) {
            e--;
        }
        if (s >= e) {
            return false;
        }
        for (int i = s; i < e; i++) {
            char ch = source.charAt(i);
            if (!Character.isDigit(ch) && ch != '_') {
                return false;
            }
        }
        return true;
    }
}
