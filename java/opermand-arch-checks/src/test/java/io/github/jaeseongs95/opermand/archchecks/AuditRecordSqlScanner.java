package io.github.jaeseongs95.opermand.archchecks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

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

    static boolean hasAuditRecordMutation(String sql) {
        Deque<String> worklist = new ArrayDeque<>();
        worklist.push(sql);
        while (!worklist.isEmpty()) {
            String current = worklist.pop();
            List<Token> tokens = tokenizeSql(current, worklist);
            if (hasMutationStatement(tokens, worklist)) {
                return true;
            }
        }
        return false;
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
                int joinEnd = tryExtractStringJoin(source, i, expressions);
                if (joinEnd > i) {
                    flushExpression(expressions, current);
                    pendingChar.setLength(0);
                    prevWasLiteral = false;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = joinEnd;
                    continue;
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
                continue;
            }
            if (c == '+' && (prevWasLiteral || !pendingChar.isEmpty())) {
                sawPlus = true;
            } else if (c == '(' && (sawPlus || (!prevWasLiteral && pendingChar.isEmpty()))) {
                concatParenDepth++;
            } else if (c == ')' && concatParenDepth > 0 && prevWasLiteral) {
                concatParenDepth--;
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
        List<String> args = new ArrayList<>();
        i = skipJavaTrivia(source, i + 1);
        while (i < source.length() && source.charAt(i) != ')') {
            if (source.startsWith("List", i)) {
                int listEnd = trySkipListOfPrefix(source, i);
                if (listEnd > i) {
                    i = skipJavaTrivia(source, listEnd);
                    continue;
                }
            }
            if (source.charAt(i) != '"') {
                return -1;
            }
            StringBuilder arg = new StringBuilder();
            if (i + 2 < source.length() && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                i = appendJavaTextBlock(source, i + 3, arg);
            } else {
                i = appendJavaString(source, i + 1, arg);
            }
            args.add(arg.toString());
            i = skipJavaTrivia(source, i);
            if (i < source.length() && source.charAt(i) == ',') {
                i = skipJavaTrivia(source, i + 1);
            } else if (i < source.length() && source.charAt(i) == ')') {
                break;
            } else {
                return -1;
            }
        }
        if (i >= source.length() || source.charAt(i) != ')' || args.size() < 2) {
            return -1;
        }
        expressions.add(String.join(args.getFirst(), args.subList(1, args.size())));
        return i + 1;
    }

    private static int trySkipListOfPrefix(String source, int start) {
        int i = skipJavaTrivia(source, start + "List".length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = skipJavaTrivia(source, i + 1);
        if (!source.startsWith("of", i)) {
            return -1;
        }
        i = skipJavaTrivia(source, i + 2);
        return i < source.length() && source.charAt(i) == '(' ? i + 1 : -1;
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

    private static List<Token> tokenizeSql(String sql, Deque<String> worklist) {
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
                    worklist.push(body);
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

    private static boolean hasMutationStatement(List<Token> tokens, Deque<String> worklist) {
        int size = tokens.size();
        int[] nextSemicolon = buildNextSemicolonIndex(tokens);
        for (int i = 0; i < size; i++) {
            Token tok = tokens.get(i);
            if (tok.isWord("execute")) {
                collectExecuteSql(tokens, i + 1, nextSemicolon[i + 1], worklist);
                continue;
            }
            if (tok.isWord("update")) {
                QualifiedTable target = parseQualifiedTable(tokens, i + 1, true);
                if (target != null && target.isAuditRecord) {
                    return true;
                }
            } else if (tok.isWord("delete")) {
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
            }
        }
        return false;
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

    private static void collectExecuteSql(List<Token> tokens, int pos, int stmtEnd, Deque<String> worklist) {
        StringBuilder assembled = new StringBuilder();
        int cursor = pos;
        boolean sawValue = false;
        while (cursor < stmtEnd) {
            Token tok = tokens.get(cursor);
            if (tok.kind == TokenKind.LPAREN) {
                cursor++;
                continue;
            }
            if (tok.kind == TokenKind.RPAREN) {
                cursor++;
                continue;
            }
            if (tok.isWord("format") && cursor + 1 < stmtEnd && tokens.get(cursor + 1).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 2);
                int callEnd = close < 0 ? stmtEnd : Math.min(close - 1, stmtEnd);
                String formatted = evaluateFormatCall(tokens, cursor + 2, callEnd);
                if (formatted != null) {
                    assembled.append(formatted);
                    sawValue = true;
                }
                cursor = close < 0 ? stmtEnd : Math.min(close, stmtEnd);
                continue;
            }
            if (tok.kind == TokenKind.STRING) {
                assembled.append(tok.text);
                sawValue = true;
                cursor++;
                continue;
            }
            if (sawValue
                && tok.kind == TokenKind.OTHER && "|".equals(tok.text)
                && cursor + 1 < stmtEnd && tokens.get(cursor + 1).kind == TokenKind.OTHER && "|".equals(tokens.get(cursor + 1).text)) {
                cursor += 2;
                continue;
            }
            break;
        }
        if (sawValue && !assembled.isEmpty()) {
            worklist.push(assembled.toString());
        }
    }

    private static String evaluateFormatCall(List<Token> tokens, int argStart, int argEnd) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean hasPart = false;
        int depth = 0;
        for (int i = argStart; i < argEnd; i++) {
            Token tok = tokens.get(i);
            if (tok.kind == TokenKind.LPAREN) {
                depth++;
            } else if (tok.kind == TokenKind.RPAREN && depth > 0) {
                depth--;
            } else if (depth == 0 && tok.kind == TokenKind.COMMA) {
                args.add(hasPart ? current.toString() : null);
                current.setLength(0);
                hasPart = false;
            } else if (depth == 0 && tok.kind == TokenKind.STRING) {
                current.append(tok.text);
                hasPart = true;
            }
        }
        args.add(hasPart ? current.toString() : null);
        if (args.isEmpty() || args.getFirst() == null) {
            return null;
        }
        String template = args.getFirst();
        StringBuilder out = new StringBuilder(template.length() + 16);
        int argIndex = 1;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '%' && i + 1 < template.length()) {
                char next = template.charAt(i + 1);
                if (next == '%') {
                    out.append('%');
                    i++;
                    continue;
                }
                if (next == 'I' || next == 's' || next == 'L') {
                    String replacement = argIndex < args.size() ? args.get(argIndex) : null;
                    argIndex++;
                    if (replacement != null) {
                        out.append(replacement);
                    }
                    i++;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static boolean isDropMutationOnAuditRecord(List<Token> tokens, int pos, int[] nextSemicolon) {
        int size = tokens.size();
        if (pos >= size) {
            return false;
        }
        if (tokens.get(pos).isWord("owned")) {
            return true;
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
                if ((tok.isWord("attach") || tok.isWord("detach"))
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
