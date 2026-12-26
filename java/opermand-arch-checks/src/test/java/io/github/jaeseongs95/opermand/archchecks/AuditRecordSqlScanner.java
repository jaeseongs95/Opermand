package io.github.jaeseongs95.opermand.archchecks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Lexer- and tokenizer-based detector for statements that mutate, drop, alter, import into, or change permissions on
 * the append-only {@code audit_record} table in PostgreSQL SQL or Java string/text-block expressions.
 *
 * <p>Java sources go through JLS 3.3 Unicode escape translation before scanning string/text-block/char literals
 * (including JLS 3.10.6 line-continuation/space escapes and JLS 3.10.7 octal escapes) and joining {@code +}
 * concatenations. SQL inputs are tokenized with arbitrary-depth dollar-quoting via an explicit worklist,
 * PostgreSQL Unicode dollar tags and identifiers, nested block comments, {@code E'...'} and {@code U&'...'}/{@code U&"..."}
 * decoding with comment- and whitespace-tolerant {@code UESCAPE} clauses, and dynamic {@code EXECUTE} string literals.
 */
final class AuditRecordSqlScanner {

    private static final String AUDIT_RECORD = "audit_record";
    private static final String ALLOWED_DROP_CONSTRAINT_PREFIX = "ck_audit_record_";
    private static final String ALLOWED_ADD_CONSTRAINT_PREFIX = "ck_";

    private enum TokenKind {
        WORD,
        QUOTED_IDENT,
        STRING,
        DOT,
        COMMA,
        SEMI,
        LPAREN,
        RPAREN,
        STAR,
        OTHER
    }

    private record Token(TokenKind kind, String text) {
        boolean isWord(String lowercase) {
            return kind == TokenKind.WORD && text.equals(lowercase);
        }

        boolean isIdent() {
            return kind == TokenKind.WORD || kind == TokenKind.QUOTED_IDENT;
        }
    }

    private record QualifiedTable(int nextPos, boolean sawOnly, boolean isAuditRecord) {
    }

    private AuditRecordSqlScanner() {
    }

    static boolean hasAuditRecordMutationInJava(String javaSource) {
        String translated = translateJavaUnicodeEscapes(javaSource);
        for (String expr : extractJavaSqlExpressions(translated)) {
            if (hasAuditRecordMutation(expr)) {
                return true;
            }
        }
        return false;
    }

    private static final int MAX_EXPR_DEPTH = 16;

    static boolean hasAuditRecordMutation(String sql) {
        Deque<String> worklist = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        pushWork(worklist, seen, sql);
        while (!worklist.isEmpty()) {
            String current = worklist.pop();
            List<Token> tokens = tokenizeSql(current, worklist, seen);
            if (hasMutationStatement(tokens, worklist, seen)) {
                return true;
            }
        }
        return false;
    }

    private static void pushWork(Deque<String> worklist, Set<String> seen, String sql) {
        if (sql != null && !sql.isEmpty() && seen.add(sql)) {
            worklist.push(sql);
        }
    }

    /**
     * Implements JLS 3.3 Unicode escape translation: an odd backslash followed by one or more {@code 'u'} characters
     * and four hex digits becomes the corresponding UTF-16 code unit; backslash pairs pass through unchanged so
     * {@code \\u0044} does not decode.
     */
    private static String translateJavaUnicodeEscapes(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int len = source.length();
        int i = 0;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '\\') {
                if (i + 1 < len && source.charAt(i + 1) == '\\') {
                    out.append("\\\\");
                    i += 2;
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
                        i = u + 4;
                        continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static List<String> extractJavaSqlExpressions(String source) {
        List<String> expressions = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int len = source.length();
        boolean prevWasLiteral = false;
        boolean sawPlus = false;
        int concatParenDepth = 0;
        StringBuilder pendingChar = new StringBuilder();
        for (int i = 0; i < len; ) {
            char c = source.charAt(i);
            char next = i + 1 < len ? source.charAt(i + 1) : 0;
            if (c == '/' && next == '/') {
                i = skipToLineBreak(source, i + 2);
                continue;
            }
            if (c == '/' && next == '*') {
                int close = source.indexOf("*/", i + 2);
                i = close >= 0 ? close + 2 : len;
                continue;
            }
            if (c == 'S' && source.startsWith("String", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i);
                if (call != null) {
                    if (prevWasLiteral && sawPlus) {
                        current.append(call.value);
                    } else {
                        flushExpression(expressions, current);
                        current.append(call.value);
                    }
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = call.nextPos;
                    continue;
                }
            }
            if (c == 'j' && source.startsWith("java.lang.String", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i + "java.lang.".length());
                if (call != null) {
                    if (prevWasLiteral && sawPlus) {
                        current.append(call.value);
                    } else {
                        flushExpression(expressions, current);
                        current.append(call.value);
                    }
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = call.nextPos;
                    continue;
                }
            }
            if ((c == 'M' && source.startsWith("MessageFormat", i) && isJavaWordBoundaryBefore(source, i))
                || (c == 'j' && source.startsWith("java.text.MessageFormat", i) && isJavaWordBoundaryBefore(source, i))) {
                int mfOffset = c == 'M' ? i : i + "java.text.".length();
                ParsedJavaString mf = tryParseMessageFormat(source, mfOffset);
                if (mf != null) {
                    if (prevWasLiteral && sawPlus) {
                        current.append(mf.value);
                    } else {
                        flushExpression(expressions, current);
                        current.append(mf.value);
                    }
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = mf.nextPos;
                    continue;
                }
            }
            if (c == 'n' && source.startsWith("new", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString sb = tryParseStringBuilderExpr(source, i);
                if (sb != null) {
                    if (prevWasLiteral && sawPlus) {
                        current.append(sb.value);
                    } else {
                        flushExpression(expressions, current);
                        current.append(sb.value);
                    }
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = sb.nextPos;
                    continue;
                }
            }
            if (c == '.' && (prevWasLiteral || !pendingChar.isEmpty())) {
                int afterDot = skipJavaTrivia(source, i + 1);
                if (source.startsWith("concat", afterDot)) {
                    int open = skipJavaTrivia(source, afterDot + 6);
                    if (open < len && source.charAt(open) == '(') {
                        ParsedJavaString arg = parseJavaStringExpr(source, open + 1);
                        if (arg != null) {
                            int close = skipJavaTrivia(source, arg.nextPos);
                            if (close < len && source.charAt(close) == ')') {
                                if (!prevWasLiteral && !pendingChar.isEmpty()) {
                                    current.append(pendingChar);
                                    pendingChar.setLength(0);
                                }
                                current.append(arg.value);
                                prevWasLiteral = true;
                                sawPlus = false;
                                i = close + 1;
                                continue;
                            }
                        }
                    }
                }
            }
            if (c == '?' && prevWasLiteral && !current.isEmpty()) {
                int tStart = skipJavaTrivia(source, i + 1);
                ParsedJavaString trueBranch = parseJavaStringExpr(source, tStart);
                if (trueBranch != null) {
                    int colon = skipJavaTrivia(source, trueBranch.nextPos);
                    if (colon < len && source.charAt(colon) == ':') {
                        ParsedJavaString falseBranch = parseJavaStringExpr(source, colon + 1);
                        if (falseBranch != null) {
                            String prefix = current.toString();
                            expressions.add(prefix + trueBranch.value);
                            expressions.add(prefix + falseBranch.value);
                            current.setLength(0);
                            prevWasLiteral = false;
                            sawPlus = false;
                            i = falseBranch.nextPos;
                            continue;
                        }
                    }
                }
            }
            if (c == '\'') {
                pendingChar.setLength(0);
                i = appendJavaCharLiteral(source, i + 1, pendingChar);
                if (prevWasLiteral && sawPlus) {
                    current.append(pendingChar);
                    pendingChar.setLength(0);
                } else {
                    flushExpression(expressions, current);
                    prevWasLiteral = false;
                    sawPlus = false;
                    concatParenDepth = 0;
                }
                continue;
            }
            if (c == '"') {
                if (prevWasLiteral && !sawPlus) {
                    flushExpression(expressions, current);
                    concatParenDepth = 0;
                } else if (!prevWasLiteral && !pendingChar.isEmpty() && sawPlus) {
                    current.append(pendingChar);
                    pendingChar.setLength(0);
                }
                if (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i = appendJavaTextBlock(source, i + 3, current);
                } else {
                    i = appendJavaString(source, i + 1, current);
                }
                prevWasLiteral = true;
                sawPlus = false;
                pendingChar.setLength(0);
                int formattedEnd = tryExtractDotFormatted(source, i, current.toString(), expressions);
                if (formattedEnd > i) {
                    current.setLength(0);
                    prevWasLiteral = false;
                    concatParenDepth = 0;
                    i = formattedEnd;
                }
                continue;
            }
            if (c == '+' && (prevWasLiteral || !pendingChar.isEmpty())) {
                sawPlus = true;
            } else if (c == '(' && prevWasLiteral && sawPlus && !current.isEmpty()) {
                int ternaryEnd = tryExtractParenthesizedTernary(source, i, current.toString(), expressions);
                if (ternaryEnd > i) {
                    current.setLength(0);
                    prevWasLiteral = false;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = ternaryEnd;
                    continue;
                }
                concatParenDepth++;
            } else if (c == '(' && (sawPlus || (!prevWasLiteral && pendingChar.isEmpty()))) {
                concatParenDepth++;
            } else if (c == ')' && concatParenDepth > 0 && prevWasLiteral) {
                concatParenDepth--;
                if (concatParenDepth == 0) {
                    int formattedEnd = tryExtractDotFormatted(source, i + 1, current.toString(), expressions);
                    if (formattedEnd > i + 1) {
                        current.setLength(0);
                        prevWasLiteral = false;
                        sawPlus = false;
                        i = formattedEnd;
                        continue;
                    }
                }
            } else if (!Character.isWhitespace(c)) {
                flushExpression(expressions, current);
                pendingChar.setLength(0);
                prevWasLiteral = false;
                sawPlus = false;
                concatParenDepth = 0;
            }
            i++;
        }
        flushExpression(expressions, current);
        return expressions;
    }

    private static boolean isJavaWordBoundaryBefore(String source, int index) {
        return index == 0 || !Character.isJavaIdentifierPart(source.charAt(index - 1));
    }

    private record ParsedJavaString(String value, int nextPos) {
    }

    private static ParsedJavaString parseJavaStringExpr(String source, int start) {
        int len = source.length();
        int i = skipJavaTrivia(source, start);
        StringBuilder out = new StringBuilder();
        boolean sawValue = false;
        while (i < len) {
            char c = source.charAt(i);
            if (c == '(') {
                ParsedJavaString inner = parseJavaStringExpr(source, i + 1);
                if (inner == null) {
                    return null;
                }
                int close = skipJavaTrivia(source, inner.nextPos);
                if (close >= len || source.charAt(close) != ')') {
                    return null;
                }
                out.append(inner.value);
                sawValue = true;
                i = close + 1;
            } else if (c == 'S' && source.startsWith("String", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i);
                if (call == null) {
                    break;
                }
                out.append(call.value);
                sawValue = true;
                i = call.nextPos;
            } else if (c == 'j' && source.startsWith("java.lang.String", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i + "java.lang.".length());
                if (call == null) {
                    break;
                }
                out.append(call.value);
                sawValue = true;
                i = call.nextPos;
            } else if (c == 'M' && source.startsWith("MessageFormat", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString mf = tryParseMessageFormat(source, i);
                if (mf == null) {
                    break;
                }
                out.append(mf.value);
                sawValue = true;
                i = mf.nextPos;
            } else if (c == 'n' && source.startsWith("new", i) && isJavaWordBoundaryBefore(source, i)) {
                ParsedJavaString sb = tryParseStringBuilderExpr(source, i);
                if (sb == null) {
                    break;
                }
                out.append(sb.value);
                sawValue = true;
                i = sb.nextPos;
            } else if (c == '"') {
                if (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i = appendJavaTextBlock(source, i + 3, out);
                } else {
                    i = appendJavaString(source, i + 1, out);
                }
                sawValue = true;
            } else if (c == '\'') {
                StringBuilder ch = new StringBuilder();
                i = appendJavaCharLiteral(source, i + 1, ch);
                out.append(ch);
                sawValue = true;
            } else {
                break;
            }
            int probe = skipJavaTrivia(source, i);
            if (probe < len && source.charAt(probe) == '.') {
                int afterDot = skipJavaTrivia(source, probe + 1);
                if (source.startsWith("concat", afterDot)) {
                    int open = skipJavaTrivia(source, afterDot + 6);
                    if (open < len && source.charAt(open) == '(') {
                        ParsedJavaString arg = parseJavaStringExpr(source, open + 1);
                        if (arg != null) {
                            int close = skipJavaTrivia(source, arg.nextPos);
                            if (close < len && source.charAt(close) == ')') {
                                out.append(arg.value);
                                i = close + 1;
                                continue;
                            }
                        }
                    }
                }
            }
            if (probe < len && source.charAt(probe) == '+') {
                i = skipJavaTrivia(source, probe + 1);
                continue;
            }
            return new ParsedJavaString(out.toString(), i);
        }
        return sawValue ? new ParsedJavaString(out.toString(), i) : null;
    }

    private static ParsedJavaString tryParseStringCall(String source, int start) {
        List<String> single = new ArrayList<>(1);
        int joinEnd = tryExtractStringJoin(source, start, single);
        if (joinEnd > start && !single.isEmpty()) {
            return new ParsedJavaString(single.getFirst(), joinEnd);
        }
        single.clear();
        int formatEnd = tryExtractStringFormat(source, start, single);
        if (formatEnd > start && !single.isEmpty()) {
            return new ParsedJavaString(single.getFirst(), formatEnd);
        }
        return null;
    }

    private static ParsedJavaString tryParseMessageFormat(String source, int start) {
        int len = source.length();
        int i = skipJavaTrivia(source, start + "MessageFormat".length());
        if (i >= len || source.charAt(i) != '.') {
            return null;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("format", i) || (i + 6 < len && Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
            return null;
        }
        i = skipJavaTrivia(source, i + 6);
        if (i >= len || source.charAt(i) != '(') {
            return null;
        }
        ParsedJavaString pattern = parseJavaStringExpr(source, i + 1);
        if (pattern == null) {
            return null;
        }
        int cursor = skipJavaTrivia(source, pattern.nextPos);
        List<String> args = new ArrayList<>();
        while (cursor < len && source.charAt(cursor) == ',') {
            ParsedJavaString arg = parseJavaStringExpr(source, cursor + 1);
            if (arg == null) {
                return null;
            }
            args.add(arg.value);
            cursor = skipJavaTrivia(source, arg.nextPos);
        }
        if (cursor >= len || source.charAt(cursor) != ')') {
            return null;
        }
        String result = pattern.value;
        for (int idx = 0; idx < args.size(); idx++) {
            result = result.replace("{" + idx + "}", args.get(idx));
        }
        return new ParsedJavaString(result, cursor + 1);
    }

    private static ParsedJavaString tryParseStringBuilderExpr(String source, int start) {
        int len = source.length();
        int i = skipJavaTrivia(source, start + 3);
        String type;
        if (source.startsWith("StringBuilder", i)) {
            type = "StringBuilder";
        } else if (source.startsWith("StringBuffer", i)) {
            type = "StringBuffer";
        } else {
            return null;
        }
        i = skipJavaTrivia(source, i + type.length());
        if (i >= len || source.charAt(i) != '(') {
            return null;
        }
        StringBuilder out = new StringBuilder();
        int argPos = skipJavaTrivia(source, i + 1);
        if (argPos < len && source.charAt(argPos) != ')') {
            ParsedJavaString init = parseJavaStringExpr(source, argPos);
            if (init == null) {
                return null;
            }
            out.append(init.value);
            argPos = skipJavaTrivia(source, init.nextPos);
        }
        if (argPos >= len || source.charAt(argPos) != ')') {
            return null;
        }
        int cursor = argPos + 1;
        while (cursor < len) {
            int dot = skipJavaTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = skipJavaTrivia(source, dot + 1);
            if (!source.startsWith("append", m) || (m + 6 < len && Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                break;
            }
            int open = skipJavaTrivia(source, m + 6);
            if (open >= len || source.charAt(open) != '(') {
                break;
            }
            ParsedJavaString part = parseJavaStringExpr(source, open + 1);
            if (part == null) {
                break;
            }
            int close = skipJavaTrivia(source, part.nextPos);
            if (close >= len || source.charAt(close) != ')') {
                break;
            }
            out.append(part.value);
            cursor = close + 1;
        }
        return out.isEmpty() ? null : new ParsedJavaString(out.toString(), cursor);
    }

    private static int tryExtractStringJoin(String source, int start, List<String> expressions) {
        int i = skipJavaTrivia(source, start + "String".length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("join", i)) {
            return -1;
        }
        int afterJoin = i + "join".length();
        if (afterJoin < source.length() && Character.isJavaIdentifierPart(source.charAt(afterJoin))) {
            return -1;
        }
        i = skipJavaTrivia(source, afterJoin);
        if (i >= source.length() || source.charAt(i) != '(') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        ParsedJavaString delim = parseJavaStringExpr(source, i);
        if (delim == null) {
            return -1;
        }
        i = skipJavaTrivia(source, delim.nextPos);
        if (i >= source.length() || source.charAt(i) != ',') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        int wrapperCloseChar = -1;
        int wrapperEnd = trySkipJoinWrapperPrefix(source, i);
        if (wrapperEnd > i) {
            wrapperCloseChar = source.charAt(wrapperEnd - 1) == '{' ? '}' : ')';
            i = skipJavaTrivia(source, wrapperEnd);
        }
        List<String> elements = new ArrayList<>();
        while (i < source.length() && source.charAt(i) != ')' && source.charAt(i) != '}') {
            ParsedJavaString part = parseJavaStringExpr(source, i);
            if (part == null) {
                return -1;
            }
            elements.add(part.value);
            i = skipJavaTrivia(source, part.nextPos);
            if (i < source.length() && source.charAt(i) == ',') {
                i = skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (wrapperCloseChar >= 0) {
            if (i >= source.length() || source.charAt(i) != wrapperCloseChar) {
                return -1;
            }
            i = skipJavaTrivia(source, i + 1);
        }
        if (i >= source.length() || source.charAt(i) != ')' || elements.isEmpty()) {
            return -1;
        }
        expressions.add(String.join(delim.value, elements));
        return i + 1;
    }

    private static int trySkipJoinWrapperPrefix(String source, int start) {
        int i = start;
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        for (String[] pair : new String[][] {{"List", "of"}, {"Set", "of"}, {"Arrays", "asList"}}) {
            int end = trySkipStaticCallPrefix(source, i, pair[0], pair[1]);
            if (end > i) {
                return end;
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

    private static int trySkipStaticCallPrefix(String source, int start, String type, String method) {
        if (!source.startsWith(type, start)) {
            return -1;
        }
        int i = skipJavaTrivia(source, start + type.length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith(method, i)) {
            return -1;
        }
        i = skipJavaTrivia(source, i + method.length());
        return i < source.length() && source.charAt(i) == '(' ? i + 1 : -1;
    }

    private static int tryExtractStringFormat(String source, int start, List<String> expressions) {
        int i = skipJavaTrivia(source, start + "String".length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("format", i)) {
            return -1;
        }
        int afterFormat = i + "format".length();
        if (afterFormat < source.length() && Character.isJavaIdentifierPart(source.charAt(afterFormat))) {
            return -1;
        }
        i = skipJavaTrivia(source, afterFormat);
        if (i >= source.length() || source.charAt(i) != '(') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        int localeEnd = trySkipLocaleArg(source, i);
        if (localeEnd > i) {
            i = skipJavaTrivia(source, localeEnd);
            if (i >= source.length() || source.charAt(i) != ',') {
                return -1;
            }
            i = skipJavaTrivia(source, i + 1);
        }
        ParsedJavaString template = parseJavaStringExpr(source, i);
        if (template == null) {
            return -1;
        }
        return parseFormatArgsAndEmit(source, template.value, template.nextPos, expressions);
    }

    private static int trySkipLocaleArg(String source, int start) {
        int i = start;
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        if (!source.startsWith("Locale.", i)) {
            return -1;
        }
        int p = i + "Locale.".length();
        while (p < source.length() && Character.isJavaIdentifierPart(source.charAt(p))) {
            p++;
        }
        if (p <= i + "Locale.".length()) {
            return -1;
        }
        int afterName = skipJavaTrivia(source, p);
        if (afterName < source.length() && source.charAt(afterName) == '(') {
            int close = findMatchingCloseParenJava(source, afterName + 1);
            return close > afterName ? close : -1;
        }
        return p;
    }

    private static int tryExtractParenthesizedTernary(String source, int openParen, String prefix, List<String> expressions) {
        int endAfterClose = findMatchingCloseParenJava(source, openParen + 1);
        if (endAfterClose < 0) {
            return -1;
        }
        int closeParen = endAfterClose - 1;
        int nestedParen = 0;
        int qPos = -1;
        for (int k = openParen + 1; k < closeParen; ) {
            char ch = source.charAt(k);
            if (ch == '/' && k + 1 < closeParen && (source.charAt(k + 1) == '/' || source.charAt(k + 1) == '*')) {
                k = source.charAt(k + 1) == '/'
                    ? skipLineCommentJava(source, k)
                    : (source.indexOf("*/", k + 2) >= 0 ? source.indexOf("*/", k + 2) + 2 : closeParen);
                continue;
            }
            if (ch == '"') {
                StringBuilder dummy = new StringBuilder();
                k = (k + 2 < closeParen && source.charAt(k + 1) == '"' && source.charAt(k + 2) == '"')
                    ? appendJavaTextBlock(source, k + 3, dummy)
                    : appendJavaString(source, k + 1, dummy);
                continue;
            }
            if (ch == '\'') {
                StringBuilder dummy = new StringBuilder();
                k = appendJavaCharLiteral(source, k + 1, dummy);
                continue;
            }
            if (ch == '(') {
                nestedParen++;
            } else if (ch == ')' && nestedParen > 0) {
                nestedParen--;
            } else if (ch == '?' && nestedParen == 0) {
                qPos = k;
                break;
            }
            k++;
        }
        if (qPos < 0) {
            return -1;
        }
        ParsedJavaString trueBranch = parseJavaStringExpr(source, qPos + 1);
        if (trueBranch == null) {
            return -1;
        }
        int colonPos = skipJavaTrivia(source, trueBranch.nextPos);
        if (colonPos >= closeParen || source.charAt(colonPos) != ':') {
            return -1;
        }
        ParsedJavaString falseBranch = parseJavaStringExpr(source, colonPos + 1);
        if (falseBranch == null || skipJavaTrivia(source, falseBranch.nextPos) != closeParen) {
            return -1;
        }
        expressions.add(prefix + trueBranch.value);
        expressions.add(prefix + falseBranch.value);
        return endAfterClose;
    }

    private static int findMatchingCloseParenJava(String source, int startAfterOpen) {
        int depth = 1;
        int len = source.length();
        for (int i = startAfterOpen; i < len; ) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                i = source.charAt(i + 1) == '/'
                    ? skipLineCommentJava(source, i)
                    : (source.indexOf("*/", i + 2) >= 0 ? source.indexOf("*/", i + 2) + 2 : len);
                continue;
            }
            if (c == '"') {
                StringBuilder dummy = new StringBuilder();
                i = (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"')
                    ? appendJavaTextBlock(source, i + 3, dummy)
                    : appendJavaString(source, i + 1, dummy);
                continue;
            }
            if (c == '\'') {
                StringBuilder dummy = new StringBuilder();
                i = appendJavaCharLiteral(source, i + 1, dummy);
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

    private static int skipLineCommentJava(String source, int start) {
        int pos = start + 2;
        while (pos < source.length() && source.charAt(pos) != '\n' && source.charAt(pos) != '\r') {
            pos++;
        }
        return pos;
    }

    private static int tryExtractDotFormatted(String source, int start, String template, List<String> expressions) {
        int len = source.length();
        int i = skipJavaTrivia(source, start);
        if (i >= len || source.charAt(i) != '.') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("formatted", i)) {
            return -1;
        }
        int afterName = i + "formatted".length();
        if (afterName < len && Character.isJavaIdentifierPart(source.charAt(afterName))) {
            return -1;
        }
        i = skipJavaTrivia(source, afterName);
        if (i >= len || source.charAt(i) != '(') {
            return -1;
        }
        return parseFormatArgsAndEmit(source, template, i + 1, expressions);
    }

    private static int parseFormatArgsAndEmit(String source, String template, int startAfterTemplateOrParen, List<String> expressions) {
        int len = source.length();
        int i = skipJavaTrivia(source, startAfterTemplateOrParen);
        List<String> args = new ArrayList<>();
        if (i < len && source.charAt(i) == ',') {
            i = skipJavaTrivia(source, i + 1);
        }
        while (i < len && source.charAt(i) != ')') {
            ParsedJavaString arg = parseJavaStringExpr(source, i);
            if (arg == null) {
                return -1;
            }
            args.add(arg.value);
            i = skipJavaTrivia(source, arg.nextPos);
            if (i < len && source.charAt(i) == ',') {
                i = skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        expressions.add(applyJavaFormat(template, args));
        return i + 1;
    }

    private static String applyJavaFormat(String template, List<String> args) {
        StringBuilder out = new StringBuilder(template.length() + 16);
        int len = template.length();
        int nextArg = 0;
        for (int i = 0; i < len; ) {
            char c = template.charAt(i);
            if (c != '%' || i + 1 >= len) {
                out.append(c);
                i++;
                continue;
            }
            int p = i + 1;
            char ch = template.charAt(p);
            if (ch == '%') {
                out.append('%');
                i += 2;
                continue;
            }
            if (ch == 'n') {
                out.append('\n');
                i += 2;
                continue;
            }
            int afterPos = parseFormatPosition(template, p);
            int explicitIndex = -1;
            if (afterPos > p) {
                explicitIndex = parseBoundedPosition(template, p, afterPos - 1) - 1;
                if (explicitIndex < -1) {
                    out.append(c);
                    i++;
                    continue;
                }
                p = afterPos;
            }
            while (p < len && "-+# 0,(".indexOf(template.charAt(p)) >= 0) {
                p++;
            }
            p = skipAsciiDigits(template, p);
            if (p < len && template.charAt(p) == '.') {
                p = skipAsciiDigits(template, p + 1);
            }
            if (p < len && (template.charAt(p) == 's' || template.charAt(p) == 'S')) {
                int idx = explicitIndex >= 0 ? explicitIndex : nextArg++;
                if (idx >= 0 && idx < args.size()) {
                    String value = args.get(idx);
                    out.append(template.charAt(p) == 'S' ? value.toUpperCase(Locale.ROOT) : value);
                }
                i = p + 1;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int skipJavaTrivia(String source, int start) {
        int i = start;
        int len = source.length();
        while (i < len) {
            char c = source.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '/' && i + 1 < len && source.charAt(i + 1) == '/') {
                i = skipToLineBreak(source, i + 2);
            } else if (c == '/' && i + 1 < len && source.charAt(i + 1) == '*') {
                int close = source.indexOf("*/", i + 2);
                i = close >= 0 ? close + 2 : len;
            } else {
                break;
            }
        }
        return i;
    }

    private static void flushExpression(List<String> expressions, StringBuilder current) {
        if (!current.isEmpty()) {
            expressions.add(current.toString());
            current.setLength(0);
        }
    }

    private static int skipToLineBreak(String text, int start) {
        int i = start;
        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int appendJavaCharLiteral(String text, int start, StringBuilder out) {
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendJavaEscape(text, i + 1, out, false);
            } else if (c == '\'') {
                return i + 1;
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendJavaString(String text, int start, StringBuilder out) {
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendJavaEscape(text, i + 1, out, false);
            } else if (c == '"') {
                return i + 1;
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendJavaTextBlock(String text, int start, StringBuilder out) {
        int len = text.length();
        int i = skipToLineBreak(text, start);
        if (i < len && text.charAt(i) == '\r') {
            i++;
        }
        if (i < len && text.charAt(i) == '\n') {
            i++;
        }
        for (; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendJavaEscape(text, i + 1, out, true);
            } else if (c == '"' && i + 2 < len && text.charAt(i + 1) == '"' && text.charAt(i + 2) == '"') {
                return i + 3;
            } else if (c == '\r') {
                out.append('\n');
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendJavaEscape(String text, int escapeIndex, StringBuilder out, boolean textBlock) {
        char escaped = text.charAt(escapeIndex);
        if (textBlock && (escaped == '\n' || escaped == '\r')) {
            if (escaped == '\r' && escapeIndex + 1 < text.length() && text.charAt(escapeIndex + 1) == '\n') {
                return escapeIndex + 1;
            }
            return escapeIndex;
        }
        if (escaped >= '0' && escaped <= '7') {
            int maxDigits = escaped <= '3' ? 3 : 2;
            int value = escaped - '0';
            int consumed = 1;
            while (consumed < maxDigits && escapeIndex + consumed < text.length()) {
                char digit = text.charAt(escapeIndex + consumed);
                if (digit < '0' || digit > '7') {
                    break;
                }
                value = (value << 3) | (digit - '0');
                consumed++;
            }
            out.append((char) value);
            return escapeIndex + consumed - 1;
        }
        switch (escaped) {
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            case 's' -> out.append(' ');
            case '"', '\'', '\\' -> out.append(escaped);
            default -> out.append('\\').append(escaped);
        }
        return escapeIndex;
    }

    private static List<Token> tokenizeSql(String sql, Deque<String> worklist, Set<String> seen) {
        List<Token> raw = new ArrayList<>();
        int len = sql.length();
        for (int i = 0; i < len; ) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            char next = i + 1 < len ? sql.charAt(i + 1) : 0;
            if (c == '/' && next == '*') {
                i = advanceBlockComment(sql, i + 2);
                continue;
            }
            if (c == '-' && next == '-') {
                i = skipToLineBreak(sql, i + 2);
                continue;
            }
            if ((c == 'U' || c == 'u') && next == '&' && i + 2 < len) {
                char quote = sql.charAt(i + 2);
                if (quote == '"') {
                    StringBuilder rawIdent = new StringBuilder();
                    i = readDoubleQuoted(sql, i + 3, rawIdent);
                    raw.add(new Token(TokenKind.OTHER, "\0U&IDENT"));
                    raw.add(new Token(TokenKind.QUOTED_IDENT, rawIdent.toString()));
                    continue;
                }
                if (quote == '\'') {
                    StringBuilder rawStr = new StringBuilder();
                    i = readSingleQuoted(sql, i + 3, rawStr);
                    raw.add(new Token(TokenKind.OTHER, "\0U&STR"));
                    raw.add(new Token(TokenKind.STRING, rawStr.toString()));
                    continue;
                }
            }
            if ((c == 'E' || c == 'e') && next == '\'') {
                StringBuilder decoded = new StringBuilder();
                i = readEscapeString(sql, i + 2, decoded);
                raw.add(new Token(TokenKind.STRING, decoded.toString()));
                continue;
            }
            if (c == '\'') {
                StringBuilder literal = new StringBuilder();
                i = readSingleQuoted(sql, i + 1, literal);
                raw.add(new Token(TokenKind.STRING, literal.toString()));
                continue;
            }
            if (c == '"') {
                StringBuilder ident = new StringBuilder();
                i = readDoubleQuoted(sql, i + 1, ident);
                raw.add(new Token(TokenKind.QUOTED_IDENT, ident.toString()));
                continue;
            }
            if (c == '`') {
                int close = sql.indexOf('`', i + 1);
                if (close >= 0 && sql.indexOf(';', i + 1) < 0 || close >= 0 && sql.indexOf(';', i + 1) > close) {
                    raw.add(new Token(TokenKind.QUOTED_IDENT, sql.substring(i + 1, close)));
                    i = close + 1;
                } else {
                    raw.add(new Token(TokenKind.OTHER, "`"));
                    i++;
                }
                continue;
            }
            if (c == '$') {
                int tagEnd = matchDollarTagEnd(sql, i);
                if (tagEnd > i) {
                    String tag = sql.substring(i, tagEnd + 1);
                    int close = sql.indexOf(tag, tagEnd + 1);
                    int bodyEnd = close >= 0 ? close : len;
                    String body = sql.substring(tagEnd + 1, bodyEnd);
                    pushWork(worklist, seen, body);
                    raw.add(new Token(TokenKind.STRING, body));
                    i = close >= 0 ? close + tag.length() : len;
                    continue;
                }
            }
            int cp = sql.codePointAt(i);
            if (isSqlIdentStart(cp)) {
                int start = i;
                i += Character.charCount(cp);
                while (i < len) {
                    int part = sql.codePointAt(i);
                    if (!isSqlIdentPart(part)) {
                        break;
                    }
                    i += Character.charCount(part);
                }
                raw.add(new Token(TokenKind.WORD, sql.substring(start, i).toLowerCase(Locale.ROOT)));
                continue;
            }
            if (c >= '0' && c <= '9') {
                int start = i;
                while (i < len && sql.charAt(i) >= '0' && sql.charAt(i) <= '9') {
                    i++;
                }
                raw.add(new Token(TokenKind.OTHER, sql.substring(start, i)));
                continue;
            }
            switch (c) {
                case '.' -> raw.add(new Token(TokenKind.DOT, "."));
                case ',' -> raw.add(new Token(TokenKind.COMMA, ","));
                case ';' -> raw.add(new Token(TokenKind.SEMI, ";"));
                case '(' -> raw.add(new Token(TokenKind.LPAREN, "("));
                case ')' -> raw.add(new Token(TokenKind.RPAREN, ")"));
                case '*' -> raw.add(new Token(TokenKind.STAR, "*"));
                default -> raw.add(new Token(TokenKind.OTHER, sql.substring(i, i + Character.charCount(cp))));
            }
            i += Character.charCount(cp);
        }
        return resolveUnicodeEscapes(raw);
    }

    /**
     * Resolves {@code U&"..."} and {@code U&'...'} tokens using an optional immediately following {@code UESCAPE '<char>'}
     * pair. Because comments and whitespace are already stripped during tokenization, zero-space and comment-separated
     * {@code UESCAPE} clauses are both matched identically to PostgreSQL.
     */
    private static List<Token> resolveUnicodeEscapes(List<Token> raw) {
        List<Token> resolved = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Token tok = raw.get(i);
            if (tok.kind == TokenKind.OTHER && ("\0U&IDENT".equals(tok.text) || "\0U&STR".equals(tok.text)) && i + 1 < raw.size()) {
                boolean isIdent = "\0U&IDENT".equals(tok.text);
                Token payload = raw.get(i + 1);
                char esc = '\\';
                int consumed = 1;
                if (i + 3 < raw.size()
                    && raw.get(i + 2).isWord("uescape")
                    && raw.get(i + 3).kind == TokenKind.STRING
                    && raw.get(i + 3).text.length() == 1) {
                    esc = raw.get(i + 3).text.charAt(0);
                    consumed = 3;
                }
                String decoded = decodeUnicodeEscapes(payload.text, esc);
                resolved.add(new Token(isIdent ? TokenKind.QUOTED_IDENT : TokenKind.STRING, decoded));
                i += consumed;
            } else {
                resolved.add(tok);
            }
        }
        return resolved;
    }

    private static boolean hasMutationStatement(List<Token> tokens, Deque<String> worklist, Set<String> seen) {
        int size = tokens.size();
        int[] nextSemicolon = buildNextSemicolonIndex(tokens);
        Map<String, String> stringVars = new HashMap<>();
        Deque<Integer> selectListDepths = new ArrayDeque<>();
        int parenDepth = 0;
        boolean atPlpgsqlStmtStart = true;
        boolean inDeclare = false;
        for (int i = 0; i < size; i++) {
            Token tok = tokens.get(i);
            Token prev = i > 0 ? tokens.get(i - 1) : null;
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
                atPlpgsqlStmtStart = false;
                continue;
            }
            if (tok.kind == TokenKind.RPAREN) {
                while (!selectListDepths.isEmpty() && selectListDepths.peek() == parenDepth) {
                    selectListDepths.pop();
                }
                if (parenDepth > 0) {
                    parenDepth--;
                }
                atPlpgsqlStmtStart = false;
                continue;
            }
            if (tok.kind == TokenKind.SEMI) {
                selectListDepths.clear();
                parenDepth = 0;
                atPlpgsqlStmtStart = true;
                continue;
            }
            if (tok.isWord("declare")) {
                inDeclare = true;
                atPlpgsqlStmtStart = true;
                continue;
            }
            if (tok.isWord("begin") || tok.isWord("then") || tok.isWord("else")
                || tok.isWord("elsif") || tok.isWord("loop")) {
                if (tok.isWord("begin")) {
                    inDeclare = false;
                }
                if (tok.isWord("loop")) {
                    while (!selectListDepths.isEmpty() && selectListDepths.peek() == parenDepth) {
                        selectListDepths.pop();
                    }
                }
                atPlpgsqlStmtStart = true;
                continue;
            }
            if (parenDepth == 0 && atPlpgsqlStmtStart && tok.isIdent() && !isPlpgsqlControlKeyword(tok.text)) {
                int assigned = tryCaptureStringVariable(tokens, i, nextSemicolon[i], inDeclare, stringVars);
                if (assigned > i) {
                    i = assigned - 1;
                    atPlpgsqlStmtStart = false;
                    continue;
                }
            }
            atPlpgsqlStmtStart = false;
            if (tok.isWord("select") && (prev == null || prev.kind != TokenKind.DOT)) {
                if (selectListDepths.isEmpty() || selectListDepths.peek() != parenDepth) {
                    selectListDepths.push(parenDepth);
                }
                continue;
            }
            if (tok.isWord("into") && !selectListDepths.isEmpty() && selectListDepths.peek() == parenDepth) {
                captureSelectIntoStringVariable(tokens, i, nextSemicolon[i], stringVars);
                selectListDepths.pop();
                continue;
            }
            if ((tok.isWord("from") || tok.isWord("union") || tok.isWord("intersect") || tok.isWord("except"))
                && !selectListDepths.isEmpty() && selectListDepths.peek() == parenDepth) {
                selectListDepths.pop();
                continue;
            }
            boolean inSelectList = !selectListDepths.isEmpty() && selectListDepths.peek() == parenDepth;
            if (tok.isWord("do")) {
                collectDoStringBody(tokens, i + 1, nextSemicolon[i + 1], worklist, seen);
                continue;
            }
            if (tok.isWord("execute")) {
                collectExecuteSql(tokens, i + 1, nextSemicolon[i + 1], stringVars, worklist, seen);
                continue;
            }
            if (tok.isWord("update")) {
                if (inSelectList || isNonStatementDmlContext(tokens, i, prev, true)) {
                    continue;
                }
                QualifiedTable target = parseQualifiedTable(tokens, i + 1, true);
                if (target != null && target.isAuditRecord) {
                    return true;
                }
            } else if (tok.isWord("delete")) {
                if (inSelectList || isNonStatementDmlContext(tokens, i, prev, false)) {
                    continue;
                }
                int pos = i + 1;
                if (pos < size && tokens.get(pos).isWord("from")) {
                    pos++;
                }
                QualifiedTable target = parseQualifiedTable(tokens, pos, true);
                if (target != null && target.isAuditRecord) {
                    return true;
                }
            } else if (tok.isWord("merge")) {
                int pos = i + 1;
                if (pos < size && tokens.get(pos).isWord("into")) {
                    pos++;
                }
                QualifiedTable target = parseQualifiedTable(tokens, pos, true);
                if (target != null && target.isAuditRecord) {
                    return true;
                }
            } else if (tok.isWord("truncate")) {
                int pos = i + 1;
                if (pos < size && tokens.get(pos).isWord("table")) {
                    pos++;
                }
                if (tableListMentionsAuditRecord(tokens, pos, true, true)) {
                    return true;
                }
            } else if (tok.isWord("drop")) {
                if (isDropMutationOnAuditRecord(tokens, i + 1, nextSemicolon)) {
                    return true;
                }
            } else if (tok.isWord("alter")) {
                if (isAlterMutationOnAuditRecord(tokens, i + 1, nextSemicolon)) {
                    return true;
                }
            } else if (tok.isWord("create")) {
                collectCreateFunctionBodies(tokens, i + 1, nextSemicolon, worklist, seen);
                if (isCreateMutationOnAuditRecord(tokens, i + 1, nextSemicolon)) {
                    return true;
                }
            } else if (tok.isWord("insert")) {
                if (isInsertOnConflictDoUpdateOnAuditRecord(tokens, i + 1, nextSemicolon)) {
                    return true;
                }
            } else if (tok.isWord("copy")) {
                if (isCopyFromAuditRecord(tokens, i + 1)) {
                    return true;
                }
            } else if (tok.isWord("grant") || tok.isWord("revoke")) {
                if (isGrantOrRevokeOnAuditRecord(tokens, i + 1, nextSemicolon)) {
                    return true;
                }
            } else if (tok.isWord("reassign")) {
                if (i + 2 < nextSemicolon[i] && tokens.get(i + 1).isWord("owned") && tokens.get(i + 2).isWord("by")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNonStatementDmlContext(List<Token> tokens, int index, Token prev, boolean isUpdate) {
        if (prev == null) {
            return false;
        }
        if (prev.kind == TokenKind.DOT || prev.kind == TokenKind.COMMA) {
            return true;
        }
        if (prev.isWord("as")) {
            // PREPARE name [(types)] AS DELETE/UPDATE/MERGE is a DML statement, not a column alias.
            for (int k = index - 2; k >= 0; k--) {
                Token t = tokens.get(k);
                if (t.kind == TokenKind.SEMI) {
                    break;
                }
                if (t.isWord("prepare")) {
                    return false;
                }
            }
            return true;
        }
        return prev.isWord("select") || (isUpdate && prev.isWord("for"));
    }

    private static boolean isPlpgsqlControlKeyword(String word) {
        return switch (word.toLowerCase(Locale.ROOT)) {
            case "if", "elsif", "else", "case", "when", "then", "end", "for", "while", "loop",
                 "return", "raise", "perform", "execute", "declare", "begin", "select", "insert",
                 "update", "delete", "merge", "create", "alter", "drop", "truncate", "do", "grant",
                 "revoke", "reassign", "prepare", "with" -> true;
            default -> false;
        };
    }

    private static void captureSelectIntoStringVariable(
        List<Token> tokens,
        int intoPos,
        int stmtEnd,
        Map<String, String> stringVars
    ) {
        int selectStart = intoPos - 1;
        while (selectStart >= 0 && !tokens.get(selectStart).isWord("select")) {
            selectStart--;
        }
        if (selectStart < 0 || selectStart + 1 >= intoPos) {
            return;
        }
        int targetPos = intoPos + 1;
        if (targetPos < stmtEnd && tokens.get(targetPos).isWord("strict")) {
            targetPos++;
        }
        if (targetPos >= stmtEnd || !tokens.get(targetPos).isIdent()) {
            return;
        }
        String value = evaluateSqlStringExpr(tokens, selectStart + 1, intoPos, stringVars, 0);
        if (value != null) {
            stringVars.put(tokens.get(targetPos).text.toLowerCase(Locale.ROOT), value);
        }
    }

    private static void collectDoStringBody(List<Token> tokens, int pos, int stmtEnd, Deque<String> worklist, Set<String> seen) {
        int cursor = pos;
        if (cursor + 1 < stmtEnd && tokens.get(cursor).isWord("language") && tokens.get(cursor + 1).isIdent()) {
            cursor += 2;
        }
        if (cursor < stmtEnd && tokens.get(cursor).kind == TokenKind.STRING) {
            pushWork(worklist, seen, tokens.get(cursor).text);
        }
    }

    private static void collectCreateFunctionBodies(
        List<Token> tokens,
        int pos,
        int[] nextSemicolon,
        Deque<String> worklist,
        Set<String> seen
    ) {
        int size = tokens.size();
        int cursor = pos;
        if (cursor + 1 < size && tokens.get(cursor).isWord("or") && tokens.get(cursor + 1).isWord("replace")) {
            cursor += 2;
        }
        if (cursor >= size || (!tokens.get(cursor).isWord("function") && !tokens.get(cursor).isWord("procedure"))) {
            return;
        }
        int stmtEnd = nextSemicolon[cursor + 1];
        int parenDepth = 0;
        for (int k = cursor + 1; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0 && tok.isWord("as")) {
                int bodyPos = k + 1;
                while (bodyPos < stmtEnd && tokens.get(bodyPos).kind == TokenKind.STRING) {
                    pushWork(worklist, seen, tokens.get(bodyPos).text);
                    bodyPos++;
                    if (bodyPos < stmtEnd && tokens.get(bodyPos).kind == TokenKind.COMMA) {
                        bodyPos++;
                    } else {
                        break;
                    }
                }
            }
        }
    }

    private static int tryCaptureStringVariable(List<Token> tokens, int start, int stmtEnd, boolean inDeclare, Map<String, String> stringVars) {
        String varName = tokens.get(start).text.toLowerCase(Locale.ROOT);
        int assignPos = -1;
        int exprStart = -1;
        int parenDepth = 0;
        for (int k = start + 1; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0) {
                if (tok.kind == TokenKind.OTHER && ":".equals(tok.text)
                    && k + 1 < stmtEnd && tokens.get(k + 1).kind == TokenKind.OTHER && "=".equals(tokens.get(k + 1).text)) {
                    assignPos = k;
                    exprStart = k + 2;
                    break;
                }
                if (k == start + 1 && tok.kind == TokenKind.OTHER && "=".equals(tok.text)) {
                    assignPos = k;
                    exprStart = k + 1;
                    break;
                }
                if (inDeclare && tok.isWord("default") && k > start + 1) {
                    assignPos = k;
                    exprStart = k + 1;
                    break;
                }
            }
        }
        if (assignPos < 0 || exprStart >= stmtEnd) {
            return -1;
        }
        String value = evaluateSqlStringExpr(tokens, exprStart, stmtEnd, stringVars, 0);
        if (value != null) {
            stringVars.put(varName, value);
            return stmtEnd;
        }
        // Do not skip the RHS when it is not a simple string expression, so CTEs or nested DML are still scanned.
        return -1;
    }

    private static int[] buildNextSemicolonIndex(List<Token> tokens) {
        int size = tokens.size();
        int[] nextSemicolon = new int[size + 1];
        int nextSemi = size;
        nextSemicolon[size] = size;
        for (int i = size - 1; i >= 0; i--) {
            if (tokens.get(i).kind == TokenKind.SEMI) {
                nextSemi = i;
            }
            nextSemicolon[i] = nextSemi;
        }
        return nextSemicolon;
    }

    private static void collectExecuteSql(
        List<Token> tokens,
        int pos,
        int stmtEnd,
        Map<String, String> stringVars,
        Deque<String> worklist,
        Set<String> seen
    ) {
        String evaluated = evaluateSqlStringExpr(tokens, pos, stmtEnd, stringVars, 0);
        if (evaluated != null && !evaluated.isEmpty()) {
            pushWork(worklist, seen, evaluated);
        }
    }

    private static String evaluateSqlStringExpr(
        List<Token> tokens,
        int start,
        int end,
        Map<String, String> stringVars,
        int depth
    ) {
        if (depth > MAX_EXPR_DEPTH) {
            return null;
        }
        StringBuilder assembled = new StringBuilder();
        int cursor = start;
        boolean sawValue = false;
        while (cursor < end) {
            Token tok = tokens.get(cursor);
            if (tok.kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 1);
                int innerEnd = close < 0 ? end : Math.min(close - 1, end);
                String inner = evaluateSqlStringExpr(tokens, cursor + 1, innerEnd, stringVars, depth + 1);
                if (inner != null) {
                    assembled.append(inner);
                    sawValue = true;
                }
                cursor = close < 0 ? end : Math.min(close, end);
                cursor = skipTypeCast(tokens, cursor, end);
                continue;
            }
            if (tok.kind == TokenKind.STRING) {
                assembled.append(tok.text);
                sawValue = true;
                cursor = skipTypeCast(tokens, cursor + 1, end);
                continue;
            }
            if (tok.kind == TokenKind.WORD && cursor + 1 < end && tokens.get(cursor + 1).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 2);
                int callEnd = close < 0 ? end : Math.min(close - 1, end);
                String fnValue = evaluateSqlStringFunction(tok.text, tokens, cursor + 2, callEnd, stringVars, depth + 1);
                if (fnValue != null) {
                    assembled.append(fnValue);
                    sawValue = true;
                    cursor = close < 0 ? end : Math.min(close, end);
                    cursor = skipTypeCast(tokens, cursor, end);
                    continue;
                }
            }
            if (tok.kind == TokenKind.WORD
                && "pg_catalog".equalsIgnoreCase(tok.text)
                && cursor + 3 < end
                && tokens.get(cursor + 1).kind == TokenKind.DOT
                && tokens.get(cursor + 2).kind == TokenKind.WORD
                && tokens.get(cursor + 3).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 4);
                int callEnd = close < 0 ? end : Math.min(close - 1, end);
                String fnValue = evaluateSqlStringFunction(tokens.get(cursor + 2).text, tokens, cursor + 4, callEnd, stringVars, depth + 1);
                if (fnValue != null) {
                    assembled.append(fnValue);
                    sawValue = true;
                    cursor = close < 0 ? end : Math.min(close, end);
                    cursor = skipTypeCast(tokens, cursor, end);
                    continue;
                }
            }
            if (tok.isIdent() && stringVars.containsKey(tok.text.toLowerCase(Locale.ROOT))) {
                assembled.append(stringVars.get(tok.text.toLowerCase(Locale.ROOT)));
                sawValue = true;
                cursor = skipTypeCast(tokens, cursor + 1, end);
                continue;
            }
            if (sawValue
                && tok.kind == TokenKind.OTHER && "|".equals(tok.text)
                && cursor + 1 < end && tokens.get(cursor + 1).kind == TokenKind.OTHER && "|".equals(tokens.get(cursor + 1).text)) {
                cursor += 2;
                continue;
            }
            break;
        }
        return sawValue ? assembled.toString() : null;
    }

    private static int skipTypeCast(List<Token> tokens, int pos, int end) {
        int cursor = pos;
        if (cursor + 2 < end
            && tokens.get(cursor).kind == TokenKind.OTHER && ":".equals(tokens.get(cursor).text)
            && tokens.get(cursor + 1).kind == TokenKind.OTHER && ":".equals(tokens.get(cursor + 1).text)
            && tokens.get(cursor + 2).isIdent()) {
            cursor += 3;
            if (cursor < end && tokens.get(cursor).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 1);
                cursor = close < 0 ? end : Math.min(close, end);
            }
        }
        return cursor;
    }

    private static String evaluateSqlStringFunction(
        String fnName,
        List<Token> tokens,
        int argStart,
        int argEnd,
        Map<String, String> stringVars,
        int depth
    ) {
        String lowerName = fnName.toLowerCase(Locale.ROOT);
        if ("substring".equals(lowerName)) {
            return evaluateSqlSubstring(tokens, argStart, argEnd, stringVars, depth);
        }
        if ("overlay".equals(lowerName)) {
            return evaluateSqlOverlay(tokens, argStart, argEnd, stringVars, depth);
        }
        List<String> args = splitTopLevelSqlArgs(tokens, argStart, argEnd, stringVars, depth);
        return switch (lowerName) {
            case "format" -> evaluateFormatCall(args);
            case "concat" -> evaluateConcat(args);
            case "concat_ws" -> evaluateConcatWs(args);
            case "array_to_string" -> args.size() >= 2 ? evaluateArrayToString(tokens, argStart, argEnd, stringVars, depth) : null;
            case "quote_ident" -> args.getFirst() == null ? null : pgQuoteIdent(args.getFirst());
            case "quote_literal", "quote_nullable" -> args.getFirst();
            case "lower" -> args.getFirst() == null ? null : args.getFirst().toLowerCase(Locale.ROOT);
            case "upper" -> args.getFirst() == null ? null : args.getFirst().toUpperCase(Locale.ROOT);
            case "reverse" -> args.getFirst() == null ? null : new StringBuilder(args.getFirst()).reverse().toString();
            case "chr" -> evaluateSqlChr(tokens, argStart, argEnd);
            case "replace" -> args.size() >= 3 && args.get(0) != null && args.get(1) != null && args.get(2) != null
                ? args.get(0).replace(args.get(1), args.get(2))
                : null;
            case "substr" -> evaluateSqlSubstr(tokens, argStart, argEnd, stringVars, depth);
            default -> null;
        };
    }

    private static String evaluateSqlChr(List<Token> tokens, int argStart, int argEnd) {
        Integer code = parseSqlIntToken(tokens, argStart, argEnd);
        if (code == null || !Character.isValidCodePoint(code)) {
            return null;
        }
        return new String(Character.toChars(code));
    }

    private static Integer parseSqlIntToken(List<Token> tokens, int start, int end) {
        if (start >= end || end - start != 1) {
            return null;
        }
        try {
            return Integer.parseInt(tokens.get(start).text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String evaluateSqlSubstr(List<Token> tokens, int argStart, int argEnd, Map<String, String> stringVars, int depth) {
        List<int[]> ranges = splitTopLevelSqlArgRanges(tokens, argStart, argEnd);
        if (ranges.size() < 2) {
            return null;
        }
        String src = evaluateSqlStringExpr(tokens, ranges.get(0)[0], ranges.get(0)[1], stringVars, depth);
        Integer from = parseSqlIntToken(tokens, ranges.get(1)[0], ranges.get(1)[1]);
        if (src == null || from == null) {
            return null;
        }
        int startIdx = Math.max(0, from - 1);
        if (startIdx >= src.length()) {
            return "";
        }
        if (ranges.size() >= 3) {
            Integer count = parseSqlIntToken(tokens, ranges.get(2)[0], ranges.get(2)[1]);
            if (count == null || count < 0) {
                return null;
            }
            return src.substring(startIdx, Math.min(src.length(), startIdx + count));
        }
        return src.substring(startIdx);
    }

    private static String evaluateSqlSubstring(List<Token> tokens, int argStart, int argEnd, Map<String, String> stringVars, int depth) {
        int fromIdx = findTopLevelWord(tokens, argStart, argEnd, "from");
        if (fromIdx < 0) {
            return evaluateSqlSubstr(tokens, argStart, argEnd, stringVars, depth);
        }
        int forIdx = findTopLevelWord(tokens, fromIdx + 1, argEnd, "for");
        String src = evaluateSqlStringExpr(tokens, argStart, fromIdx, stringVars, depth);
        int fromEnd = forIdx < 0 ? argEnd : forIdx;
        Integer from = parseSqlIntToken(tokens, fromIdx + 1, fromEnd);
        if (src == null || from == null) {
            return null;
        }
        int startIdx = Math.max(0, from - 1);
        if (startIdx >= src.length()) {
            return "";
        }
        if (forIdx >= 0) {
            Integer count = parseSqlIntToken(tokens, forIdx + 1, argEnd);
            if (count == null || count < 0) {
                return null;
            }
            return src.substring(startIdx, Math.min(src.length(), startIdx + count));
        }
        return src.substring(startIdx);
    }

    private static String evaluateSqlOverlay(List<Token> tokens, int argStart, int argEnd, Map<String, String> stringVars, int depth) {
        int placingIdx = findTopLevelWord(tokens, argStart, argEnd, "placing");
        int fromIdx = placingIdx < 0 ? -1 : findTopLevelWord(tokens, placingIdx + 1, argEnd, "from");
        if (placingIdx < 0 || fromIdx < 0) {
            return null;
        }
        int forIdx = findTopLevelWord(tokens, fromIdx + 1, argEnd, "for");
        String src = evaluateSqlStringExpr(tokens, argStart, placingIdx, stringVars, depth);
        String replacement = evaluateSqlStringExpr(tokens, placingIdx + 1, fromIdx, stringVars, depth);
        int fromEnd = forIdx < 0 ? argEnd : forIdx;
        Integer from = parseSqlIntToken(tokens, fromIdx + 1, fromEnd);
        if (src == null || replacement == null || from == null) {
            return null;
        }
        int startIdx = Math.max(0, Math.min(src.length(), from - 1));
        int count = forIdx >= 0 ? Objects.requireNonNullElse(parseSqlIntToken(tokens, forIdx + 1, argEnd), replacement.length()) : replacement.length();
        int endIdx = Math.min(src.length(), Math.max(startIdx, startIdx + Math.max(0, count)));
        return src.substring(0, startIdx) + replacement + src.substring(endIdx);
    }

    private static String evaluateArrayToString(List<Token> tokens, int argStart, int argEnd, Map<String, String> stringVars, int depth) {
        List<int[]> ranges = splitTopLevelSqlArgRanges(tokens, argStart, argEnd);
        if (ranges.size() < 2) {
            return null;
        }
        List<String> elements = parseSqlArrayLiteral(tokens, ranges.get(0)[0], ranges.get(0)[1], stringVars, depth);
        String sep = evaluateSqlStringExpr(tokens, ranges.get(1)[0], ranges.get(1)[1], stringVars, depth);
        if (elements == null || sep == null) {
            return null;
        }
        return String.join(sep, elements);
    }

    private static List<String> parseSqlArrayLiteral(List<Token> tokens, int start, int end, Map<String, String> stringVars, int depth) {
        if (start + 2 >= end || !tokens.get(start).isWord("array")
            || tokens.get(start + 1).kind != TokenKind.OTHER || !"[".equals(tokens.get(start + 1).text)) {
            return null;
        }
        int closeBracket = -1;
        for (int i = start + 2; i < end; i++) {
            if (tokens.get(i).kind == TokenKind.OTHER && "]".equals(tokens.get(i).text)) {
                closeBracket = i;
                break;
            }
        }
        if (closeBracket < 0) {
            return null;
        }
        List<String> items = new ArrayList<>();
        int partStart = start + 2;
        int parenDepth = 0;
        int bracketDepth = 0;
        for (int i = start + 2; i < closeBracket; i++) {
            Token tok = tokens.get(i);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (tok.kind == TokenKind.OTHER && "[".equals(tok.text)) {
                bracketDepth++;
            } else if (tok.kind == TokenKind.OTHER && "]".equals(tok.text) && bracketDepth > 0) {
                bracketDepth--;
            } else if (parenDepth == 0 && bracketDepth == 0 && tok.kind == TokenKind.COMMA) {
                items.add(evaluateSqlStringExpr(tokens, partStart, i, stringVars, depth));
                partStart = i + 1;
            }
        }
        if (partStart < closeBracket) {
            items.add(evaluateSqlStringExpr(tokens, partStart, closeBracket, stringVars, depth));
        }
        return items;
    }

    private static int findTopLevelWord(List<Token> tokens, int start, int end, String word) {
        int parenDepth = 0;
        int bracketDepth = 0;
        for (int i = start; i < end; i++) {
            Token tok = tokens.get(i);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (tok.kind == TokenKind.OTHER && "[".equals(tok.text)) {
                bracketDepth++;
            } else if (tok.kind == TokenKind.OTHER && "]".equals(tok.text) && bracketDepth > 0) {
                bracketDepth--;
            } else if (parenDepth == 0 && bracketDepth == 0 && tok.isWord(word)) {
                return i;
            }
        }
        return -1;
    }

    private static List<int[]> splitTopLevelSqlArgRanges(List<Token> tokens, int argStart, int argEnd) {
        List<int[]> ranges = new ArrayList<>();
        int partStart = argStart;
        int parenDepth = 0;
        int bracketDepth = 0;
        for (int i = argStart; i < argEnd; i++) {
            Token tok = tokens.get(i);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (tok.kind == TokenKind.OTHER && "[".equals(tok.text)) {
                bracketDepth++;
            } else if (tok.kind == TokenKind.OTHER && "]".equals(tok.text) && bracketDepth > 0) {
                bracketDepth--;
            } else if (parenDepth == 0 && bracketDepth == 0 && tok.kind == TokenKind.COMMA) {
                ranges.add(new int[]{partStart, i});
                partStart = i + 1;
            }
        }
        ranges.add(new int[]{partStart, argEnd});
        return ranges;
    }

    private static List<String> splitTopLevelSqlArgs(
        List<Token> tokens,
        int argStart,
        int argEnd,
        Map<String, String> stringVars,
        int depth
    ) {
        List<String> args = new ArrayList<>();
        for (int[] range : splitTopLevelSqlArgRanges(tokens, argStart, argEnd)) {
            int pStart = range[0];
            int pEnd = range[1];
            if (pStart < pEnd && tokens.get(pStart).isWord("variadic")) {
                List<String> variadic = parseSqlArrayLiteral(tokens, pStart + 1, pEnd, stringVars, depth);
                if (variadic != null) {
                    args.addAll(variadic);
                    continue;
                }
            }
            args.add(evaluateSqlStringExpr(tokens, pStart, pEnd, stringVars, depth));
        }
        return args;
    }

    private static String evaluateConcat(List<String> args) {
        StringBuilder out = new StringBuilder();
        for (String arg : args) {
            if (arg != null) {
                out.append(arg);
            }
        }
        return out.toString();
    }

    private static String evaluateConcatWs(List<String> args) {
        String sep = args.getFirst();
        if (sep == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        boolean first = true;
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg != null) {
                if (!first) {
                    out.append(sep);
                }
                out.append(arg);
                first = false;
            }
        }
        return out.toString();
    }

    private static String pgQuoteIdent(String value) {
        if (value.isEmpty()) {
            return "\"\"";
        }
        char first = value.charAt(0);
        boolean simple = (first >= 'a' && first <= 'z') || first == '_';
        for (int i = 1; simple && i < value.length(); i++) {
            char c = value.charAt(i);
            simple = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
        }
        return simple ? value : "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static String evaluateFormatCall(List<String> args) {
        String template = args.getFirst();
        if (template == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(template.length() + 16);
        int len = template.length();
        int sequentialArg = 1;
        for (int i = 0; i < len; ) {
            char c = template.charAt(i);
            if (c != '%' || i + 1 >= len) {
                out.append(c);
                i++;
                continue;
            }
            if (template.charAt(i + 1) == '%') {
                out.append('%');
                i += 2;
                continue;
            }
            int p = i + 1;
            int explicitIndex = -1;
            int afterPos = parseFormatPosition(template, p);
            if (afterPos > p) {
                explicitIndex = parseBoundedPosition(template, p, afterPos - 1);
                if (explicitIndex < 0) {
                    out.append(c);
                    i++;
                    continue;
                }
                p = afterPos;
            }
            while (p < len && template.charAt(p) == '-') {
                p++;
            }
            if (p < len && template.charAt(p) == '*') {
                p++;
                int afterWidthPos = parseFormatPosition(template, p);
                if (afterWidthPos > p) {
                    p = afterWidthPos;
                } else if (explicitIndex < 0) {
                    sequentialArg++;
                }
            } else {
                while (p < len && template.charAt(p) >= '0' && template.charAt(p) <= '9') {
                    p++;
                }
            }
            if (p < len) {
                char type = template.charAt(p);
                if (type == 'I' || type == 's' || type == 'L') {
                    int targetIdx = explicitIndex > 0 ? explicitIndex : sequentialArg++;
                    String replacement = targetIdx >= 1 && targetIdx < args.size() ? args.get(targetIdx) : null;
                    if (replacement != null) {
                        if (type == 'L') {
                            out.append('\'').append(replacement.replace("'", "''")).append('\'');
                        } else {
                            out.append(replacement);
                        }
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

    private static int parseBoundedPosition(String template, int start, int end) {
        if (end <= start || end - start > 9) {
            return -1;
        }
        try {
            return Integer.parseInt(template.substring(start, end));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static int parseFormatPosition(String template, int start) {
        int len = template.length();
        if (start >= len || template.charAt(start) < '1' || template.charAt(start) > '9') {
            return start;
        }
        int p = skipAsciiDigits(template, start + 1);
        return p < len && template.charAt(p) == '$' ? p + 1 : start;
    }

    private static int skipAsciiDigits(String text, int start) {
        int len = text.length();
        int p = start;
        while (p < len && text.charAt(p) >= '0' && text.charAt(p) <= '9') {
            p++;
        }
        return p;
    }

    private static boolean isDropMutationOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int size = tokens.size();
        if (pos >= size) {
            return false;
        }
        if (tokens.get(pos).isWord("owned")) {
            return true;
        }
        if (tokens.get(pos).isWord("default") && pos + 1 < size && tokens.get(pos + 1).isWord("privileges")) {
            return isDefaultPrivilegesOnTables(tokens, pos + 2, nextSemicolon[pos + 2]);
        }
        if (tokens.get(pos).isWord("schema")) {
            int stmtEnd = nextSemicolon[pos + 1];
            for (int k = pos + 1; k < stmtEnd; k++) {
                if (tokens.get(k).isWord("cascade")) {
                    return true;
                }
            }
            return false;
        }
        if (tokens.get(pos).isWord("table")) {
            int next = skipIfExists(tokens, pos + 1);
            return tableListMentionsAuditRecord(tokens, next, false, false);
        }
        if (tokens.get(pos).isWord("trigger") || tokens.get(pos).isWord("rule") || tokens.get(pos).isWord("policy")) {
            return triggerOrRuleOnAuditRecord(tokens, pos + 1);
        }
        return false;
    }

    private static boolean isAlterMutationOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int size = tokens.size();
        if (pos >= size) {
            return false;
        }
        if (tokens.get(pos).isWord("default") && pos + 1 < size && tokens.get(pos + 1).isWord("privileges")) {
            return isDefaultPrivilegesOnTables(tokens, pos + 2, nextSemicolon[pos + 2]);
        }
        if (tokens.get(pos).isWord("schema")) {
            int stmtEnd = nextSemicolon[pos + 1];
            for (int k = pos + 1; k < stmtEnd; k++) {
                if (tokens.get(k).isWord("rename")) {
                    return true;
                }
            }
            return false;
        }
        if (tokens.get(pos).isWord("trigger") || tokens.get(pos).isWord("rule") || tokens.get(pos).isWord("policy")) {
            return triggerOrRuleOnAuditRecord(tokens, pos + 1);
        }
        if (!tokens.get(pos).isWord("table")) {
            return false;
        }
        int next = skipIfExists(tokens, pos + 1);
        QualifiedTable target = parseQualifiedTable(tokens, next, true);
        if (target == null) {
            return false;
        }
        if (target.isAuditRecord) {
            return target.sawOnly || isDisallowedAuditRecordAlter(tokens, target.nextPos);
        }
        int stmtEnd = nextSemicolon[target.nextPos];
        int parenDepth = 0;
        for (int k = target.nextPos; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0) {
                if (tok.isWord("rename")
                    && k + 1 < stmtEnd
                    && tokens.get(k + 1).isWord("to")) {
                    QualifiedTable renamed = parseQualifiedTable(tokens, k + 2, false);
                    if (renamed != null && renamed.isAuditRecord) {
                        return true;
                    }
                } else if ((tok.isWord("attach") || tok.isWord("detach"))
                    && k + 1 < stmtEnd && tokens.get(k + 1).isWord("partition")) {
                    QualifiedTable partition = parseQualifiedTable(tokens, k + 2, false);
                    if (partition != null && partition.isAuditRecord) {
                        return true;
                    }
                } else if (tok.isWord("inherit")) {
                    QualifiedTable parentTable = parseQualifiedTable(tokens, k + 1, false);
                    if (parentTable != null && parentTable.isAuditRecord) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isDefaultPrivilegesOnTables(List<Token> tokens, int pos, int stmtEnd) {
        int parenDepth = 0;
        boolean sawGrantOrRevoke = false;
        for (int k = pos; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0) {
                if (tok.isWord("grant") || tok.isWord("revoke")) {
                    sawGrantOrRevoke = true;
                } else if (sawGrantOrRevoke && tok.isWord("on") && k + 1 < stmtEnd) {
                    if (tokens.get(k + 1).isWord("tables")) {
                        return true;
                    }
                    if (tokens.get(k + 1).isWord("all") && k + 2 < stmtEnd && tokens.get(k + 2).isWord("tables")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isCreateMutationOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int size = tokens.size();
        if (pos + 1 < size && tokens.get(pos).isWord("or") && tokens.get(pos + 1).isWord("replace")) {
            pos += 2;
        }
        if (pos < size && tokens.get(pos).isWord("constraint")) {
            pos++;
        }
        if (pos >= size) {
            return false;
        }
        if (tokens.get(pos).isWord("policy")) {
            return triggerOrRuleOnAuditRecord(tokens, pos + 1);
        }
        if (tokens.get(pos).isWord("rule")) {
            pos++;
            if (pos >= size || !tokens.get(pos).isIdent()) {
                return false;
            }
            pos++;
            if (pos < size && tokens.get(pos).isWord("as")) {
                pos++;
            }
            if (pos + 3 >= size || !tokens.get(pos).isWord("on") || !tokens.get(pos + 2).isWord("to")) {
                return false;
            }
            QualifiedTable target = parseQualifiedTable(tokens, pos + 3, false);
            return target != null && target.isAuditRecord;
        }
        if (tokens.get(pos).isWord("trigger")) {
            pos++;
            if (pos >= size || !tokens.get(pos).isIdent()) {
                return false;
            }
            int stmtEnd = nextSemicolon[pos + 1];
            for (int k = pos + 1; k < stmtEnd; k++) {
                if (tokens.get(k).isWord("on")) {
                    QualifiedTable target = parseQualifiedTable(tokens, k + 1, false);
                    if (target != null && target.isAuditRecord) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isInsertOnConflictDoUpdateOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int size = tokens.size();
        if (pos >= size || !tokens.get(pos).isWord("into")) {
            return false;
        }
        QualifiedTable target = parseQualifiedTable(tokens, pos + 1, true);
        if (target == null || !target.isAuditRecord) {
            return false;
        }
        int stmtEnd = nextSemicolon[target.nextPos];
        int parenDepth = 0;
        boolean sawOnConflict = false;
        for (int k = target.nextPos; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0) {
                if (tok.isWord("on") && k + 1 < stmtEnd && tokens.get(k + 1).isWord("conflict")) {
                    sawOnConflict = true;
                } else if (sawOnConflict && tok.isWord("do") && k + 1 < stmtEnd && tokens.get(k + 1).isWord("update")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isCopyFromAuditRecord(List<Token> tokens, int pos) {
        QualifiedTable target = parseQualifiedTable(tokens, pos, false);
        if (target == null || !target.isAuditRecord) {
            return false;
        }
        int afterCols = target.nextPos;
        if (afterCols < tokens.size() && tokens.get(afterCols).kind == TokenKind.LPAREN) {
            int close = findMatchingCloseParen(tokens, afterCols + 1);
            if (close < 0) {
                return true;
            }
            afterCols = close;
        }
        return afterCols < tokens.size() && tokens.get(afterCols).isWord("from");
    }

    private static boolean isGrantOrRevokeOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int stmtEnd = nextSemicolon[pos];
        int parenDepth = 0;
        for (int k = pos; k < stmtEnd; k++) {
            Token tok = tokens.get(k);
            if (tok.kind == TokenKind.LPAREN) {
                parenDepth++;
            } else if (tok.kind == TokenKind.RPAREN && parenDepth > 0) {
                parenDepth--;
            } else if (parenDepth == 0) {
                if (tok.isWord("grant") || tok.isWord("revoke")) {
                    return false;
                }
                if (tok.isWord("on")) {
                    int tablePos = k + 1;
                    if (tablePos + 1 < stmtEnd && tokens.get(tablePos).isWord("all") && tokens.get(tablePos + 1).isWord("tables")) {
                        return true;
                    }
                    if (tablePos < stmtEnd && tokens.get(tablePos).isWord("table")) {
                        tablePos++;
                    }
                    return tableListMentionsAuditRecord(tokens, tablePos, false, false);
                }
            }
        }
        return false;
    }

    private static boolean triggerOrRuleOnAuditRecord(List<Token> tokens, int pos) {
        pos = skipIfExists(tokens, pos);
        if (pos + 2 >= tokens.size() || !tokens.get(pos).isIdent() || !tokens.get(pos + 1).isWord("on")) {
            return false;
        }
        QualifiedTable target = parseQualifiedTable(tokens, pos + 2, false);
        return target != null && target.isAuditRecord;
    }

    private static int skipIfExists(List<Token> tokens, int pos) {
        if (pos + 1 < tokens.size() && tokens.get(pos).isWord("if") && tokens.get(pos + 1).isWord("exists")) {
            return pos + 2;
        }
        return pos;
    }

    private static boolean tableListMentionsAuditRecord(List<Token> tokens, int pos, boolean allowOnly, boolean allowStar) {
        int cursor = pos;
        while (cursor < tokens.size()) {
            QualifiedTable table = parseQualifiedTable(tokens, cursor, allowOnly);
            if (table == null) {
                return false;
            }
            if (table.isAuditRecord) {
                return true;
            }
            cursor = table.nextPos;
            if (allowStar && cursor < tokens.size() && tokens.get(cursor).kind == TokenKind.STAR) {
                cursor++;
            }
            if (cursor < tokens.size() && tokens.get(cursor).kind == TokenKind.COMMA) {
                cursor++;
                continue;
            }
            return false;
        }
        return false;
    }

    private static QualifiedTable parseQualifiedTable(List<Token> tokens, int pos, boolean allowOnly) {
        int size = tokens.size();
        boolean sawOnly = false;
        int cursor = pos;
        if (allowOnly && cursor < size && tokens.get(cursor).isWord("only")) {
            sawOnly = true;
            cursor++;
        }
        if (cursor >= size || !tokens.get(cursor).isIdent()) {
            return null;
        }
        String lastIdent = tokens.get(cursor).text;
        cursor++;
        int parts = 1;
        while (parts < 3 && cursor + 1 < size && tokens.get(cursor).kind == TokenKind.DOT && tokens.get(cursor + 1).isIdent()) {
            lastIdent = tokens.get(cursor + 1).text;
            cursor += 2;
            parts++;
        }
        return new QualifiedTable(cursor, sawOnly, AUDIT_RECORD.equalsIgnoreCase(lastIdent));
    }

    private static boolean isDisallowedAuditRecordAlter(List<Token> tokens, int pos) {
        int size = tokens.size();
        if (pos + 2 < size && tokens.get(pos).isWord("drop") && tokens.get(pos + 1).isWord("constraint")) {
            int namePos = skipIfExists(tokens, pos + 2);
            if (namePos >= size || !isConstraintNameWithPrefix(tokens.get(namePos), ALLOWED_DROP_CONSTRAINT_PREFIX)) {
                return true;
            }
            int endPos = namePos + 1;
            return endPos != size && tokens.get(endPos).kind != TokenKind.SEMI;
        }
        if (pos + 4 < size
            && tokens.get(pos).isWord("add")
            && tokens.get(pos + 1).isWord("constraint")
            && isConstraintNameWithPrefix(tokens.get(pos + 2), ALLOWED_ADD_CONSTRAINT_PREFIX)
            && tokens.get(pos + 3).isWord("check")
            && tokens.get(pos + 4).kind == TokenKind.LPAREN) {
            int afterClose = findMatchingCloseParen(tokens, pos + 5);
            if (afterClose < 0) {
                return true;
            }
            return afterClose != size && tokens.get(afterClose).kind != TokenKind.SEMI;
        }
        return true;
    }

    private static boolean isConstraintNameWithPrefix(Token token, String prefix) {
        if (!token.isIdent()) {
            return false;
        }
        String lower = token.text.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(prefix)) {
            return false;
        }
        for (int i = prefix.length(); i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            if (!valid) {
                return false;
            }
        }
        return true;
    }

    private static int findMatchingCloseParen(List<Token> tokens, int startAfterOpen) {
        int depth = 1;
        for (int i = startAfterOpen; i < tokens.size(); i++) {
            TokenKind kind = tokens.get(i).kind;
            if (kind == TokenKind.LPAREN) {
                depth++;
            } else if (kind == TokenKind.RPAREN) {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    private static int advanceBlockComment(String text, int start) {
        int depth = 1;
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            char next = i + 1 < len ? text.charAt(i + 1) : 0;
            if (c == '/' && next == '*') {
                depth++;
                i++;
            } else if (c == '*' && next == '/') {
                depth--;
                i++;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return len;
    }

    private static int readSingleQuoted(String sql, int start, StringBuilder out) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    out.append('\'');
                    i++;
                } else {
                    return i + 1;
                }
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int readDoubleQuoted(String sql, int start, StringBuilder out) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '"') {
                if (i + 1 < len && sql.charAt(i + 1) == '"') {
                    out.append('"');
                    i++;
                } else {
                    return i + 1;
                }
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int readEscapeString(String sql, int start, StringBuilder out) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendPgEscape(sql, i + 1, out);
            } else if (c == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    out.append('\'');
                    i++;
                } else {
                    return i + 1;
                }
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendPgEscape(String sql, int escapeIndex, StringBuilder out) {
        char escaped = sql.charAt(escapeIndex);
        int len = sql.length();
        if (escaped == 'x' && escapeIndex + 1 < len) {
            int digits = 0;
            int value = 0;
            while (digits < 2 && escapeIndex + 1 + digits < len) {
                int d = asciiHexDigit(sql.charAt(escapeIndex + 1 + digits));
                if (d < 0) {
                    break;
                }
                value = (value << 4) | d;
                digits++;
            }
            if (digits > 0) {
                out.append((char) value);
                return escapeIndex + digits;
            }
        }
        if (escaped == 'u' && escapeIndex + 4 < len) {
            int cp = parseHex(sql, escapeIndex + 1, 4);
            if (cp >= 0) {
                out.append((char) cp);
                return escapeIndex + 4;
            }
        }
        if (escaped == 'U' && escapeIndex + 8 < len) {
            int cp = parseHex(sql, escapeIndex + 1, 8);
            if (cp >= 0 && Character.isValidCodePoint(cp)) {
                out.appendCodePoint(cp);
                return escapeIndex + 8;
            }
        }
        if (escaped >= '0' && escaped <= '7') {
            int digits = 1;
            int value = escaped - '0';
            while (digits < 3 && escapeIndex + digits < len) {
                char ch = sql.charAt(escapeIndex + digits);
                if (ch < '0' || ch > '7') {
                    break;
                }
                value = (value << 3) | (ch - '0');
                digits++;
            }
            out.append((char) value);
            return escapeIndex + digits - 1;
        }
        switch (escaped) {
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            default -> out.append(escaped);
        }
        return escapeIndex;
    }

    private static String decodeUnicodeEscapes(String raw, char esc) {
        StringBuilder decoded = new StringBuilder(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == esc && i + 1 < len) {
                char next = raw.charAt(i + 1);
                if (next == esc) {
                    decoded.append(esc);
                    i++;
                    continue;
                }
                if (next == '+' && i + 7 < len) {
                    int cp = parseHex(raw, i + 2, 6);
                    if (cp >= 0 && Character.isValidCodePoint(cp)) {
                        decoded.appendCodePoint(cp);
                        i += 7;
                        continue;
                    }
                } else if (i + 4 < len) {
                    int cp = parseHex(raw, i + 1, 4);
                    if (cp >= 0) {
                        decoded.append((char) cp);
                        i += 4;
                        continue;
                    }
                }
            }
            decoded.append(c);
        }
        return decoded.toString();
    }

    private static int parseHex(String text, int start, int length) {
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

    private static int asciiHexDigit(char c) {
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

    private static int matchDollarTagEnd(String sql, int dollarIndex) {
        int len = sql.length();
        if (dollarIndex + 1 >= len) {
            return -1;
        }
        int first = sql.codePointAt(dollarIndex + 1);
        if (first == '$') {
            return dollarIndex + 1;
        }
        if (!isDollarTagStart(first)) {
            return -1;
        }
        for (int j = dollarIndex + 1 + Character.charCount(first); j < len; ) {
            int cp = sql.codePointAt(j);
            if (cp == '$') {
                return j;
            }
            if (!isDollarTagPart(cp)) {
                return -1;
            }
            j += Character.charCount(cp);
        }
        return -1;
    }

    /** Matches PostgreSQL lexical rules: ASCII letters, underscore, or any non-ASCII code point ({@code >= 0x80}). */
    private static boolean isDollarTagStart(int cp) {
        return (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || cp == '_' || cp >= 0x80;
    }

    private static boolean isDollarTagPart(int cp) {
        return isDollarTagStart(cp) || (cp >= '0' && cp <= '9');
    }

    private static boolean isSqlIdentStart(int cp) {
        return isDollarTagStart(cp);
    }

    private static boolean isSqlIdentPart(int cp) {
        return isDollarTagPart(cp) || cp == '$';
    }
}
