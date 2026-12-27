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
        String translated = JavaSourceText.translateJavaUnicodeEscapes(javaSource);
        for (String expr : extractJavaSqlExpressions(translated)) {
            if (hasAuditRecordMutation(expr)) {
                return true;
            }
        }
        return false;
    }

    private static final int MAX_EXPR_DEPTH = 16;

    private record WorkItem(String sql, boolean plpgsql) {
    }

    static boolean hasAuditRecordMutation(String sql) {
        Deque<WorkItem> worklist = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        pushWork(worklist, seen, sql, false);
        while (!worklist.isEmpty()) {
            WorkItem current = worklist.pop();
            List<Token> tokens = tokenizeSql(current.sql, worklist, seen);
            if (hasMutationStatement(tokens, worklist, seen, current.plpgsql)) {
                return true;
            }
        }
        return false;
    }

    private static void pushWork(Deque<WorkItem> worklist, Set<String> seen, String sql, boolean plpgsql) {
        if (sql != null && !sql.isEmpty() && seen.add((plpgsql ? "P:" : "S:") + sql)) {
            worklist.push(new WorkItem(sql, plpgsql));
        }
    }

    private static List<String> extractJavaSqlExpressions(String source) {
        Map<String, String> vars = collectJavaStringBindings(source);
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
                i = JavaSourceText.skipToLineBreak(source, i + 2);
                continue;
            }
            if (c == '/' && next == '*') {
                int close = source.indexOf("*/", i + 2);
                i = close >= 0 ? close + 2 : len;
                continue;
            }
            // Try full generalized expression parse at expression starts (String.*, java.lang.String.*,
            // MessageFormat.*, new StringBuilder/StringJoiner/String(char[]/byte[]), leading ternary, or bound vars)
            if (c == 'S' && source.startsWith("String", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i, vars, expressions);
                if (call != null) {
                    call = consumePostfixChain(source, call, vars, expressions);
                    appendOrReset(expressions, current, call.value, prevWasLiteral && sawPlus);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = call.nextPos;
                    continue;
                }
            }
            if (c == 'j' && source.startsWith("java.lang.String", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i + "java.lang.".length(), vars, expressions);
                if (call != null) {
                    call = consumePostfixChain(source, call, vars, expressions);
                    appendOrReset(expressions, current, call.value, prevWasLiteral && sawPlus);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = call.nextPos;
                    continue;
                }
            }
            if ((c == 'M' && source.startsWith("MessageFormat", i) && JavaSourceText.isWordBoundaryBefore(source, i))
                || (c == 'j' && source.startsWith("java.text.MessageFormat", i) && JavaSourceText.isWordBoundaryBefore(source, i))) {
                int mfOffset = c == 'M' ? i : i + "java.text.".length();
                ParsedJavaString mf = tryParseMessageFormat(source, mfOffset, vars, expressions);
                if (mf != null) {
                    mf = consumePostfixChain(source, mf, vars, expressions);
                    appendOrReset(expressions, current, mf.value, prevWasLiteral && sawPlus);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = mf.nextPos;
                    continue;
                }
            }
            if (c == 'n' && source.startsWith("new", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString ctor = tryParseNewStringLikeExpr(source, i, vars, expressions);
                if (ctor != null) {
                    ctor = consumePostfixChain(source, ctor, vars, expressions);
                    appendOrReset(expressions, current, ctor.value, prevWasLiteral && sawPlus);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = ctor.nextPos;
                    continue;
                }
            }
            if (Character.isJavaIdentifierStart(c) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                int idEnd = i + 1;
                while (idEnd < len && Character.isJavaIdentifierPart(source.charAt(idEnd))) {
                    idEnd++;
                }
                String ident = source.substring(i, idEnd);
                String bound = vars.get(ident);
                if (bound != null) {
                    ParsedJavaString idExpr = consumePostfixChain(source, new ParsedJavaString(bound, idEnd), vars, expressions);
                    appendOrReset(expressions, current, idExpr.value, prevWasLiteral && sawPlus);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = idExpr.nextPos;
                    continue;
                }
            }
            if (c == '.' && (prevWasLiteral || !pendingChar.isEmpty())) {
                String base = !prevWasLiteral && !pendingChar.isEmpty() ? pendingChar.toString() : current.toString();
                ParsedJavaString chained = tryConsumeSinglePostfix(source, i, base, vars, expressions);
                if (chained != null) {
                    current.setLength(0);
                    current.append(chained.value);
                    pendingChar.setLength(0);
                    prevWasLiteral = true;
                    sawPlus = false;
                    i = chained.nextPos;
                    continue;
                }
            }
            if (c == '?' && prevWasLiteral && !current.isEmpty()) {
                int tStart = JavaSourceText.skipJavaTrivia(source, i + 1);
                ParsedJavaString trueBranch = parseJavaStringExpr(source, tStart, vars, expressions);
                if (trueBranch != null) {
                    int colon = JavaSourceText.skipJavaTrivia(source, trueBranch.nextPos);
                    if (colon < len && source.charAt(colon) == ':') {
                        ParsedJavaString falseBranch = parseJavaStringExpr(source, colon + 1, vars, expressions);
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
                StringBuilder atom = new StringBuilder();
                if (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i = appendJavaTextBlock(source, i + 3, atom);
                } else {
                    i = appendJavaString(source, i + 1, atom);
                }
                ParsedJavaString post = consumePostfixChain(source, new ParsedJavaString(atom.toString(), i), vars, expressions);
                current.append(post.value);
                i = post.nextPos;
                prevWasLiteral = true;
                sawPlus = false;
                pendingChar.setLength(0);
                continue;
            }
            if (c == '+' && (prevWasLiteral || !pendingChar.isEmpty())) {
                sawPlus = true;
            } else if (c == '(' && prevWasLiteral && sawPlus && !current.isEmpty()) {
                int ternaryEnd = tryExtractParenthesizedTernary(source, i, current.toString(), vars, expressions);
                if (ternaryEnd > i) {
                    int probe = JavaSourceText.skipJavaTrivia(source, ternaryEnd);
                    if (probe < len && source.charAt(probe) == '+') {
                        ParsedJavaString tail = parseJavaStringExpr(source, probe + 1, vars, expressions);
                        if (tail != null) {
                            int sz = expressions.size();
                            if (sz >= 2) {
                                expressions.set(sz - 2, expressions.get(sz - 2) + tail.value);
                                expressions.set(sz - 1, expressions.get(sz - 1) + tail.value);
                            }
                            ternaryEnd = tail.nextPos;
                        }
                    }
                    current.setLength(0);
                    prevWasLiteral = false;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = ternaryEnd;
                    continue;
                }
                concatParenDepth++;
            } else if (c == '(' && (sawPlus || (!prevWasLiteral && pendingChar.isEmpty()))) {
                int ternaryEnd = tryExtractParenthesizedTernary(source, i, "", vars, expressions);
                if (ternaryEnd > i) {
                    int probe = JavaSourceText.skipJavaTrivia(source, ternaryEnd);
                    if (probe < len && source.charAt(probe) == '+') {
                        ParsedJavaString tail = parseJavaStringExpr(source, probe + 1, vars, expressions);
                        if (tail != null) {
                            int sz = expressions.size();
                            if (sz >= 2) {
                                expressions.set(sz - 2, expressions.get(sz - 2) + tail.value);
                                expressions.set(sz - 1, expressions.get(sz - 1) + tail.value);
                            }
                            ternaryEnd = tail.nextPos;
                        }
                    }
                    prevWasLiteral = false;
                    sawPlus = false;
                    concatParenDepth = 0;
                    i = ternaryEnd;
                    continue;
                }
                concatParenDepth++;
            } else if (c == ')' && concatParenDepth > 0 && prevWasLiteral) {
                concatParenDepth--;
                if (concatParenDepth == 0) {
                    ParsedJavaString post = consumePostfixChain(source, new ParsedJavaString(current.toString(), i + 1), vars, expressions);
                    if (post.nextPos > i + 1) {
                        current.setLength(0);
                        current.append(post.value);
                        i = post.nextPos;
                        prevWasLiteral = true;
                        sawPlus = false;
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
        for (String v : vars.values()) {
            if (!v.isEmpty()) {
                expressions.add(v);
            }
        }
        return expressions;
    }

    private static void appendOrReset(List<String> expressions, StringBuilder current, String value, boolean append) {
        if (!append) {
            flushExpression(expressions, current);
        }
        current.append(value);
    }

    private static final class JoinerState {
        final String delimiter;
        final String prefix;
        final String suffix;
        final List<String> parts = new ArrayList<>();

        JoinerState(String delimiter, String prefix, String suffix) {
            this.delimiter = delimiter;
            this.prefix = prefix;
            this.suffix = suffix;
        }

        String render() {
            java.util.StringJoiner joiner = new java.util.StringJoiner(delimiter, prefix, suffix);
            for (String p : parts) {
                joiner.add(p);
            }
            return joiner.toString();
        }
    }

    private static Map<String, String> collectJavaStringBindings(String source) {
        Map<String, String> vars = new HashMap<>();
        Map<String, JoinerState> joiners = new HashMap<>();
        List<String> scratch = new ArrayList<>();
        int len = source.length();
        // Fixed-point pass (bounded) for String/var constants/locals, StringBuilder, and StringJoiner declarations
        for (int pass = 0; pass < 3; pass++) {
            boolean changed = false;
            for (int i = 0; i < len; ) {
                char c = source.charAt(i);
                if (c == '/' && i + 1 < len && (source.charAt(i + 1) == '/' || source.charAt(i + 1) == '*')) {
                    i = JavaSourceText.skipComment(source, i);
                    continue;
                }
                if (c == '"' || c == '\'') {
                    i = JavaSourceText.skipJavaLiteral(source, i);
                    continue;
                }
                if (Character.isJavaIdentifierStart(c) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                    boolean isStringDecl = source.startsWith("String", i) && (i + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 6)));
                    boolean isVarDecl = source.startsWith("var", i) && (i + 3 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 3)));
                    boolean isSbDecl = (source.startsWith("StringBuilder", i) && (i + 13 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 13))))
                        || (source.startsWith("StringBuffer", i) && (i + 12 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 12))));
                    boolean isSjDecl = source.startsWith("StringJoiner", i) && (i + 12 >= len || !Character.isJavaIdentifierPart(source.charAt(i + 12)));
                    if (isStringDecl || isVarDecl) {
                        int typeLen = isStringDecl ? 6 : 3;
                        int nameStart = JavaSourceText.skipJavaTrivia(source, i + typeLen);
                        int nameEnd = nameStart;
                        while (nameEnd < len && Character.isJavaIdentifierPart(source.charAt(nameEnd))) {
                            nameEnd++;
                        }
                        if (nameEnd > nameStart) {
                            String name = source.substring(nameStart, nameEnd);
                            int eq = JavaSourceText.skipJavaTrivia(source, nameEnd);
                            if (eq < len && source.charAt(eq) == '=' && (eq + 1 >= len || source.charAt(eq + 1) != '=')) {
                                int rhsStart = JavaSourceText.skipJavaTrivia(source, eq + 1);
                                if (isVarDecl && pass == 0) {
                                    JoinerInit sjInit = tryParseStringJoinerInit(source, rhsStart, vars, scratch);
                                    if (sjInit != null) {
                                        joiners.put(name, sjInit.state);
                                        vars.put(name, sjInit.state.render());
                                        changed = true;
                                        i = sjInit.nextPos;
                                        continue;
                                    }
                                    ParsedJavaString sbInit = tryParseStringBuilderExpr(source, rhsStart, vars, scratch);
                                    if (sbInit != null) {
                                        vars.put(name, sbInit.value);
                                        changed = true;
                                        i = sbInit.nextPos;
                                        continue;
                                    }
                                }
                                ParsedJavaString val = parseJavaStringExpr(source, rhsStart, vars, scratch);
                                if (val != null && !val.value.isEmpty() && (!joiners.containsKey(name) || pass > 0)) {
                                    if (!(isVarDecl && pass > 0 && vars.containsKey(name) && vars.get(name).startsWith(val.value) && vars.get(name).length() > val.value.length())) {
                                        String prev = vars.put(name, val.value);
                                        if (!val.value.equals(prev)) {
                                            changed = true;
                                        }
                                    }
                                    i = val.nextPos;
                                    continue;
                                }
                            }
                        }
                    } else if (isSbDecl) {
                        int typeLen = source.startsWith("StringBuilder", i) ? 13 : 12;
                        int nameStart = JavaSourceText.skipJavaTrivia(source, i + typeLen);
                        int nameEnd = nameStart;
                        while (nameEnd < len && Character.isJavaIdentifierPart(source.charAt(nameEnd))) {
                            nameEnd++;
                        }
                        if (nameEnd > nameStart) {
                            String name = source.substring(nameStart, nameEnd);
                            int eq = JavaSourceText.skipJavaTrivia(source, nameEnd);
                            if (eq < len && source.charAt(eq) == '=') {
                                int newPos = JavaSourceText.skipJavaTrivia(source, eq + 1);
                                ParsedJavaString init = tryParseStringBuilderExpr(source, newPos, vars, scratch);
                                if (init != null && pass == 0) {
                                    vars.put(name, init.value);
                                    changed = true;
                                    i = init.nextPos;
                                    continue;
                                }
                            }
                        }
                    } else if (isSjDecl) {
                        int nameStart = JavaSourceText.skipJavaTrivia(source, i + 12);
                        int nameEnd = nameStart;
                        while (nameEnd < len && Character.isJavaIdentifierPart(source.charAt(nameEnd))) {
                            nameEnd++;
                        }
                        if (nameEnd > nameStart) {
                            String name = source.substring(nameStart, nameEnd);
                            int eq = JavaSourceText.skipJavaTrivia(source, nameEnd);
                            if (eq < len && source.charAt(eq) == '=') {
                                int newPos = JavaSourceText.skipJavaTrivia(source, eq + 1);
                                JoinerInit init = tryParseStringJoinerInit(source, newPos, vars, scratch);
                                if (init != null && pass == 0) {
                                    joiners.put(name, init.state);
                                    vars.put(name, init.state.render());
                                    changed = true;
                                    i = init.nextPos;
                                    continue;
                                }
                            }
                        }
                    } else if (pass == 0) {
                        int idEnd = i + 1;
                        while (idEnd < len && Character.isJavaIdentifierPart(source.charAt(idEnd))) {
                            idEnd++;
                        }
                        String name = source.substring(i, idEnd);
                        if (vars.containsKey(name)) {
                            int nextTok = JavaSourceText.skipJavaTrivia(source, idEnd);
                            if (nextTok + 1 < len && source.charAt(nextTok) == '+' && source.charAt(nextTok + 1) == '=') {
                                ParsedJavaString part = parseJavaStringExpr(source, nextTok + 2, vars, scratch);
                                if (part != null) {
                                    vars.put(name, vars.get(name) + part.value);
                                    changed = true;
                                    i = part.nextPos;
                                    continue;
                                }
                            } else if (nextTok < len && source.charAt(nextTok) == '.') {
                                int cursor = nextTok;
                                boolean updated = false;
                                while (cursor < len && source.charAt(cursor) == '.') {
                                    int m = JavaSourceText.skipJavaTrivia(source, cursor + 1);
                                    if (source.startsWith("append", m) && (m + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                                        int open = JavaSourceText.skipJavaTrivia(source, m + 6);
                                        if (open < len && source.charAt(open) == '(') {
                                            ParsedJavaString part = parseJavaStringExpr(source, open + 1, vars, scratch);
                                            if (part != null) {
                                                int close = JavaSourceText.skipJavaTrivia(source, part.nextPos);
                                                if (close < len && source.charAt(close) == ')') {
                                                    vars.put(name, vars.get(name) + part.value);
                                                    updated = true;
                                                    cursor = JavaSourceText.skipJavaTrivia(source, close + 1);
                                                    continue;
                                                }
                                            }
                                        }
                                    } else if (joiners.containsKey(name) && source.startsWith("add", m) && (m + 3 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 3)))) {
                                        int open = JavaSourceText.skipJavaTrivia(source, m + 3);
                                        if (open < len && source.charAt(open) == '(') {
                                            ParsedJavaString part = parseJavaStringExpr(source, open + 1, vars, scratch);
                                            if (part != null) {
                                                int close = JavaSourceText.skipJavaTrivia(source, part.nextPos);
                                                if (close < len && source.charAt(close) == ')') {
                                                    JoinerState st = joiners.get(name);
                                                    st.parts.add(part.value);
                                                    vars.put(name, st.render());
                                                    updated = true;
                                                    cursor = JavaSourceText.skipJavaTrivia(source, close + 1);
                                                    continue;
                                                }
                                            }
                                        }
                                    } else if (source.startsWith("reverse", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
                                        int open = JavaSourceText.skipJavaTrivia(source, m + 7);
                                        if (open < len && source.charAt(open) == '(') {
                                            int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                                            if (close < len && source.charAt(close) == ')') {
                                                vars.put(name, new StringBuilder(vars.get(name)).reverse().toString());
                                                updated = true;
                                                cursor = JavaSourceText.skipJavaTrivia(source, close + 1);
                                                continue;
                                            }
                                        }
                                    }
                                    break;
                                }
                                if (updated) {
                                    changed = true;
                                    i = cursor;
                                    continue;
                                }
                            }
                        }
                        i = idEnd;
                        continue;
                    }
                }
                i++;
            }
            if (!changed) {
                break;
            }
        }
        return vars;
    }

    private record JoinerInit(JoinerState state, int nextPos) {
    }

    private static JoinerInit tryParseStringJoinerInit(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        int len = source.length();
        if (!source.startsWith("new", start) || (start + 3 < len && Character.isJavaIdentifierPart(source.charAt(start + 3)))) {
            return null;
        }
        int i = JavaSourceText.skipJavaTrivia(source, start + 3);
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        if (!source.startsWith("StringJoiner", i) || (i + 12 < len && Character.isJavaIdentifierPart(source.charAt(i + 12)))) {
            return null;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 12);
        if (i >= len || source.charAt(i) != '(') {
            return null;
        }
        ParsedJavaString delim = parseJavaStringExpr(source, i + 1, vars, extraBranches);
        if (delim == null) {
            return null;
        }
        String prefix = "";
        String suffix = "";
        int cursor = JavaSourceText.skipJavaTrivia(source, delim.nextPos);
        if (cursor < len && source.charAt(cursor) == ',') {
            ParsedJavaString pfx = parseJavaStringExpr(source, cursor + 1, vars, extraBranches);
            if (pfx == null) {
                return null;
            }
            prefix = pfx.value;
            cursor = JavaSourceText.skipJavaTrivia(source, pfx.nextPos);
            if (cursor >= len || source.charAt(cursor) != ',') {
                return null;
            }
            ParsedJavaString sfx = parseJavaStringExpr(source, cursor + 1, vars, extraBranches);
            if (sfx == null) {
                return null;
            }
            suffix = sfx.value;
            cursor = JavaSourceText.skipJavaTrivia(source, sfx.nextPos);
        }
        if (cursor >= len || source.charAt(cursor) != ')') {
            return null;
        }
        cursor++;
        JoinerState state = new JoinerState(delim.value, prefix, suffix);
        while (cursor < len) {
            int dot = JavaSourceText.skipJavaTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = JavaSourceText.skipJavaTrivia(source, dot + 1);
            if (!source.startsWith("add", m) || (m + 3 < len && Character.isJavaIdentifierPart(source.charAt(m + 3)))) {
                break;
            }
            int open = JavaSourceText.skipJavaTrivia(source, m + 3);
            if (open >= len || source.charAt(open) != '(') {
                break;
            }
            ParsedJavaString part = parseJavaStringExpr(source, open + 1, vars, extraBranches);
            if (part == null) {
                break;
            }
            int close = JavaSourceText.skipJavaTrivia(source, part.nextPos);
            if (close >= len || source.charAt(close) != ')') {
                break;
            }
            state.parts.add(part.value);
            cursor = close + 1;
        }
        return new JoinerInit(state, cursor);
    }

    private record ParsedJavaString(String value, int nextPos) {
    }

    private static ParsedJavaString parseJavaStringExpr(String source, int start, Map<String, String> vars, List<String> extraBranches) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start);
        StringBuilder out = new StringBuilder();
        boolean sawValue = false;
        while (i < len) {
            StringBuilder atom = new StringBuilder();
            char c = source.charAt(i);
            if (c == '(') {
                ParsedJavaString inner = parseJavaStringExpr(source, i + 1, vars, extraBranches);
                if (inner == null) {
                    return null;
                }
                int close = JavaSourceText.skipJavaTrivia(source, inner.nextPos);
                if (close >= len || source.charAt(close) != ')') {
                    return null;
                }
                atom.append(inner.value);
                sawValue = true;
                i = close + 1;
            } else if (c == 'S' && source.startsWith("String", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i, vars, extraBranches);
                if (call == null) {
                    break;
                }
                atom.append(call.value);
                sawValue = true;
                i = call.nextPos;
            } else if (c == 'j' && source.startsWith("java.lang.String", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString call = tryParseStringCall(source, i + "java.lang.".length(), vars, extraBranches);
                if (call == null) {
                    break;
                }
                atom.append(call.value);
                sawValue = true;
                i = call.nextPos;
            } else if ((c == 'M' && source.startsWith("MessageFormat", i) && JavaSourceText.isWordBoundaryBefore(source, i))
                || (c == 'j' && source.startsWith("java.text.MessageFormat", i) && JavaSourceText.isWordBoundaryBefore(source, i))) {
                int mfOffset = c == 'M' ? i : i + "java.text.".length();
                ParsedJavaString mf = tryParseMessageFormat(source, mfOffset, vars, extraBranches);
                if (mf == null) {
                    break;
                }
                atom.append(mf.value);
                sawValue = true;
                i = mf.nextPos;
            } else if (c == 'n' && source.startsWith("new", i) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                ParsedJavaString ctor = tryParseNewStringLikeExpr(source, i, vars, extraBranches);
                if (ctor == null) {
                    break;
                }
                atom.append(ctor.value);
                sawValue = true;
                i = ctor.nextPos;
            } else if (c == '"') {
                if (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i = appendJavaTextBlock(source, i + 3, atom);
                } else {
                    i = appendJavaString(source, i + 1, atom);
                }
                sawValue = true;
            } else if (c == '\'') {
                i = appendJavaCharLiteral(source, i + 1, atom);
                sawValue = true;
            } else if (Character.isJavaIdentifierStart(c) && JavaSourceText.isWordBoundaryBefore(source, i)) {
                int idEnd = i + 1;
                while (idEnd < len && Character.isJavaIdentifierPart(source.charAt(idEnd))) {
                    idEnd++;
                }
                String ident = source.substring(i, idEnd);
                String bound = vars.get(ident);
                if (bound == null) {
                    break;
                }
                atom.append(bound);
                sawValue = true;
                i = idEnd;
            } else {
                break;
            }
            ParsedJavaString post = consumePostfixChain(source, new ParsedJavaString(atom.toString(), i), vars, extraBranches);
            out.append(post.value);
            i = post.nextPos;
            int probe = JavaSourceText.skipJavaTrivia(source, i);
            if (probe < len && source.charAt(probe) == '+') {
                i = JavaSourceText.skipJavaTrivia(source, probe + 1);
                continue;
            }
            return new ParsedJavaString(out.toString(), i);
        }
        return sawValue ? new ParsedJavaString(out.toString(), i) : null;
    }

    private static ParsedJavaString consumePostfixChain(
        String source,
        ParsedJavaString current,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        ParsedJavaString cur = current;
        while (true) {
            ParsedJavaString next = tryConsumeSinglePostfix(source, cur.nextPos, cur.value, vars, extraBranches);
            if (next == null) {
                return cur;
            }
            cur = next;
        }
    }

    private static ParsedJavaString tryConsumeSinglePostfix(
        String source,
        int start,
        String base,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        int len = source.length();
        int probe = JavaSourceText.skipJavaTrivia(source, start);
        if (probe >= len || source.charAt(probe) != '.') {
            return null;
        }
        int m = JavaSourceText.skipJavaTrivia(source, probe + 1);
        if (source.startsWith("concat", m) && (m + 6 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 6);
            if (open < len && source.charAt(open) == '(') {
                ParsedJavaString arg = parseJavaStringExpr(source, open + 1, vars, extraBranches);
                if (arg != null) {
                    int close = JavaSourceText.skipJavaTrivia(source, arg.nextPos);
                    if (close < len && source.charAt(close) == ')') {
                        return new ParsedJavaString(base + arg.value, close + 1);
                    }
                }
            }
        } else if (source.startsWith("formatted", m) && (m + 9 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 9)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 9);
            if (open < len && source.charAt(open) == '(') {
                List<String> single = new ArrayList<>(1);
                int endFmt = parseFormatArgsAndEmit(source, base, open + 1, vars, single);
                if (endFmt > open + 1 && !single.isEmpty()) {
                    return new ParsedJavaString(single.getFirst(), endFmt);
                }
            }
        } else if (source.startsWith("toString", m) && (m + 8 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 8)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 8);
            if (open < len && source.charAt(open) == '(') {
                int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                if (close < len && source.charAt(close) == ')') {
                    return new ParsedJavaString(base, close + 1);
                }
            }
        } else if ((source.startsWith("trim", m) && (m + 4 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 4))))
            || (source.startsWith("strip", m) && (m + 5 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 5))))) {
            int mLen = source.startsWith("strip", m) ? 5 : 4;
            int open = JavaSourceText.skipJavaTrivia(source, m + mLen);
            if (open < len && source.charAt(open) == '(') {
                int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                if (close < len && source.charAt(close) == ')') {
                    return new ParsedJavaString(mLen == 5 ? base.strip() : base.trim(), close + 1);
                }
            }
        } else if ((source.startsWith("toLowerCase", m) && (m + 11 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 11))))
            || (source.startsWith("toUpperCase", m) && (m + 11 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 11))))) {
            boolean upper = source.startsWith("toUpperCase", m);
            int open = JavaSourceText.skipJavaTrivia(source, m + 11);
            if (open < len && source.charAt(open) == '(') {
                int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                if (close > open) {
                    return new ParsedJavaString(upper ? base.toUpperCase(Locale.ROOT) : base.toLowerCase(Locale.ROOT), close);
                }
            }
        } else if (source.startsWith("reverse", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 7);
            if (open < len && source.charAt(open) == '(') {
                int close = JavaSourceText.skipJavaTrivia(source, open + 1);
                if (close < len && source.charAt(close) == ')') {
                    return new ParsedJavaString(new StringBuilder(base).reverse().toString(), close + 1);
                }
            }
        } else if (source.startsWith("substring", m) && (m + 9 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 9)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 9);
            if (open < len && source.charAt(open) == '(') {
                int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                if (close > open) {
                    String sliced = JavaSourceText.applyStaticSubstring(base, source.substring(open + 1, close - 1));
                    if (sliced != null) {
                        return new ParsedJavaString(sliced, close);
                    }
                }
            }
        } else if (source.startsWith("replace", m) && (m + 7 >= len || !Character.isJavaIdentifierPart(source.charAt(m + 7)))) {
            int open = JavaSourceText.skipJavaTrivia(source, m + 7);
            if (open < len && source.charAt(open) == '(') {
                ParsedJavaString target = parseJavaStringExpr(source, open + 1, vars, extraBranches);
                if (target != null) {
                    int comma = JavaSourceText.skipJavaTrivia(source, target.nextPos);
                    if (comma < len && source.charAt(comma) == ',') {
                        ParsedJavaString repl = parseJavaStringExpr(source, comma + 1, vars, extraBranches);
                        if (repl != null) {
                            int close = JavaSourceText.skipJavaTrivia(source, repl.nextPos);
                            if (close < len && source.charAt(close) == ')') {
                                return new ParsedJavaString(base.replace(target.value, repl.value), close + 1);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private static ParsedJavaString tryParseNewStringLikeExpr(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        StringBuilder chars = new StringBuilder();
        int charEnd = JavaSourceText.tryReadCharArrayString(source, start, chars);
        if (charEnd > start) {
            return new ParsedJavaString(chars.toString(), charEnd);
        }
        StringBuilder bytes = new StringBuilder();
        int byteEnd = JavaSourceText.tryReadByteArrayString(source, start, bytes);
        if (byteEnd > start) {
            return new ParsedJavaString(bytes.toString(), byteEnd);
        }
        ParsedJavaString sb = tryParseStringBuilderExpr(source, start, vars, extraBranches);
        if (sb != null) {
            return sb;
        }
        return tryParseStringJoinerExpr(source, start, vars, extraBranches);
    }

    private static ParsedJavaString tryParseStringJoinerExpr(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start + 3);
        if (source.startsWith("java.util.", i)) {
            i += "java.util.".length();
        }
        if (!source.startsWith("StringJoiner", i) || (i + 12 < len && Character.isJavaIdentifierPart(source.charAt(i + 12)))) {
            return null;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 12);
        if (i >= len || source.charAt(i) != '(') {
            return null;
        }
        ParsedJavaString delim = parseJavaStringExpr(source, i + 1, vars, extraBranches);
        if (delim == null) {
            return null;
        }
        String prefix = "";
        String suffix = "";
        int cursor = JavaSourceText.skipJavaTrivia(source, delim.nextPos);
        if (cursor < len && source.charAt(cursor) == ',') {
            ParsedJavaString pfx = parseJavaStringExpr(source, cursor + 1, vars, extraBranches);
            if (pfx == null) {
                return null;
            }
            prefix = pfx.value;
            cursor = JavaSourceText.skipJavaTrivia(source, pfx.nextPos);
            if (cursor >= len || source.charAt(cursor) != ',') {
                return null;
            }
            ParsedJavaString sfx = parseJavaStringExpr(source, cursor + 1, vars, extraBranches);
            if (sfx == null) {
                return null;
            }
            suffix = sfx.value;
            cursor = JavaSourceText.skipJavaTrivia(source, sfx.nextPos);
        }
        if (cursor >= len || source.charAt(cursor) != ')') {
            return null;
        }
        cursor++;
        java.util.StringJoiner joiner = new java.util.StringJoiner(delim.value, prefix, suffix);
        boolean sawAdd = false;
        while (cursor < len) {
            int dot = JavaSourceText.skipJavaTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = JavaSourceText.skipJavaTrivia(source, dot + 1);
            if (!source.startsWith("add", m) || (m + 3 < len && Character.isJavaIdentifierPart(source.charAt(m + 3)))) {
                break;
            }
            int open = JavaSourceText.skipJavaTrivia(source, m + 3);
            if (open >= len || source.charAt(open) != '(') {
                break;
            }
            ParsedJavaString part = parseJavaStringExpr(source, open + 1, vars, extraBranches);
            if (part == null) {
                break;
            }
            int close = JavaSourceText.skipJavaTrivia(source, part.nextPos);
            if (close >= len || source.charAt(close) != ')') {
                break;
            }
            joiner.add(part.value);
            sawAdd = true;
            cursor = close + 1;
        }
        return sawAdd ? new ParsedJavaString(joiner.toString(), cursor) : null;
    }

    private static ParsedJavaString tryParseStringCall(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        List<String> single = new ArrayList<>(1);
        int joinEnd = tryExtractStringJoin(source, start, vars, single);
        if (joinEnd > start && !single.isEmpty()) {
            return new ParsedJavaString(single.getFirst(), joinEnd);
        }
        single.clear();
        int formatEnd = tryExtractStringFormat(source, start, vars, single);
        if (formatEnd > start && !single.isEmpty()) {
            return new ParsedJavaString(single.getFirst(), formatEnd);
        }
        return null;
    }

    private static ParsedJavaString tryParseMessageFormat(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, start + "MessageFormat".length());
        if (i >= len || source.charAt(i) != '.') {
            return null;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (!source.startsWith("format", i) || (i + 6 < len && Character.isJavaIdentifierPart(source.charAt(i + 6)))) {
            return null;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 6);
        if (i >= len || source.charAt(i) != '(') {
            return null;
        }
        ParsedJavaString pattern = parseJavaStringExpr(source, i + 1, vars, extraBranches);
        if (pattern == null) {
            return null;
        }
        int cursor = JavaSourceText.skipJavaTrivia(source, pattern.nextPos);
        List<String> args = new ArrayList<>();
        if (cursor < len && source.charAt(cursor) == ',') {
            int argStart = JavaSourceText.skipJavaTrivia(source, cursor + 1);
            int objArrStart = trySkipObjectArrayPrefix(source, argStart);
            if (objArrStart > argStart) {
                cursor = JavaSourceText.skipJavaTrivia(source, objArrStart);
                while (cursor < len && source.charAt(cursor) != '}') {
                    ParsedJavaString arg = parseJavaStringExpr(source, cursor, vars, extraBranches);
                    if (arg == null) {
                        return null;
                    }
                    args.add(arg.value);
                    cursor = JavaSourceText.skipJavaTrivia(source, arg.nextPos);
                    if (cursor < len && source.charAt(cursor) == ',') {
                        cursor = JavaSourceText.skipJavaTrivia(source, cursor + 1);
                    } else {
                        break;
                    }
                }
                if (cursor >= len || source.charAt(cursor) != '}') {
                    return null;
                }
                cursor = JavaSourceText.skipJavaTrivia(source, cursor + 1);
            } else {
                while (cursor < len && source.charAt(cursor) == ',') {
                    ParsedJavaString arg = parseJavaStringExpr(source, cursor + 1, vars, extraBranches);
                    if (arg == null) {
                        return null;
                    }
                    args.add(arg.value);
                    cursor = JavaSourceText.skipJavaTrivia(source, arg.nextPos);
                }
            }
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

    private static int trySkipObjectArrayPrefix(String source, int start) {
        if (!source.startsWith("new", start) || (start + 3 < source.length() && Character.isJavaIdentifierPart(source.charAt(start + 3)))) {
            return -1;
        }
        int p = JavaSourceText.skipJavaTrivia(source, start + 3);
        if (source.startsWith("java.lang.", p)) {
            p += "java.lang.".length();
        }
        if (!source.startsWith("Object", p) && !source.startsWith("String", p)) {
            return -1;
        }
        p += source.startsWith("Object", p) ? 6 : 6;
        p = JavaSourceText.skipJavaTrivia(source, p);
        if (p >= source.length() || source.charAt(p) != '[') {
            return -1;
        }
        p = JavaSourceText.skipJavaTrivia(source, p + 1);
        if (p >= source.length() || source.charAt(p) != ']') {
            return -1;
        }
        p = JavaSourceText.skipJavaTrivia(source, p + 1);
        return p < source.length() && source.charAt(p) == '{' ? p + 1 : -1;
    }

    private static ParsedJavaString tryParseStringBuilderExpr(
        String source,
        int start,
        Map<String, String> vars,
        List<String> extraBranches
    ) {
        int len = source.length();
        int i = JavaSourceText.skipStringBuilderCtorPrefix(source, start);
        if (i < 0 || i >= len || source.charAt(i) != '(') {
            return null;
        }
        int openPos = i;
        StringBuilder out = new StringBuilder();
        int argPos = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (argPos < len && source.charAt(argPos) != ')') {
            int closeCtor = JavaSourceText.findMatchingCloseParen(source, openPos + 1);
            if (closeCtor > argPos && JavaSourceText.isDecimalIntegerLiteral(source, argPos, closeCtor - 1)) {
                argPos = closeCtor - 1;
            } else {
                ParsedJavaString init = parseJavaStringExpr(source, argPos, vars, extraBranches);
                if (init == null) {
                    return null;
                }
                out.append(init.value);
                argPos = JavaSourceText.skipJavaTrivia(source, init.nextPos);
            }
        }
        if (argPos >= len || source.charAt(argPos) != ')') {
            return null;
        }
        int cursor = argPos + 1;
        while (cursor < len) {
            int dot = JavaSourceText.skipJavaTrivia(source, cursor);
            if (dot >= len || source.charAt(dot) != '.') {
                break;
            }
            int m = JavaSourceText.skipJavaTrivia(source, dot + 1);
            if (!source.startsWith("append", m) || (m + 6 < len && Character.isJavaIdentifierPart(source.charAt(m + 6)))) {
                break;
            }
            int open = JavaSourceText.skipJavaTrivia(source, m + 6);
            if (open >= len || source.charAt(open) != '(') {
                break;
            }
            ParsedJavaString part = parseJavaStringExpr(source, open + 1, vars, extraBranches);
            if (part == null) {
                break;
            }
            int close = JavaSourceText.skipJavaTrivia(source, part.nextPos);
            if (close >= len || source.charAt(close) != ')') {
                break;
            }
            out.append(part.value);
            cursor = close + 1;
        }
        return new ParsedJavaString(out.toString(), cursor);
    }

    private static int tryExtractStringJoin(
        String source,
        int start,
        Map<String, String> vars,
        List<String> expressions
    ) {
        int i = JavaSourceText.skipJavaTrivia(source, start + "String".length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (!source.startsWith("join", i)) {
            return -1;
        }
        int afterJoin = i + "join".length();
        if (afterJoin < source.length() && Character.isJavaIdentifierPart(source.charAt(afterJoin))) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, afterJoin);
        if (i >= source.length() || source.charAt(i) != '(') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        ParsedJavaString delim = parseJavaStringExpr(source, i, vars, expressions);
        if (delim == null) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, delim.nextPos);
        if (i >= source.length() || source.charAt(i) != ',') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        int wrapperCloseChar = -1;
        int wrapperEnd = JavaSourceText.trySkipJoinWrapper(source, i);
        if (wrapperEnd > i) {
            wrapperCloseChar = source.charAt(wrapperEnd - 1) == '{' ? '}' : ')';
            i = JavaSourceText.skipJavaTrivia(source, wrapperEnd);
        }
        List<String> elements = new ArrayList<>();
        while (i < source.length() && source.charAt(i) != ')' && source.charAt(i) != '}') {
            ParsedJavaString part = parseJavaStringExpr(source, i, vars, expressions);
            if (part == null) {
                return -1;
            }
            elements.add(part.value);
            i = JavaSourceText.skipJavaTrivia(source, part.nextPos);
            if (i < source.length() && source.charAt(i) == ',') {
                i = JavaSourceText.skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (wrapperCloseChar >= 0) {
            if (i >= source.length() || source.charAt(i) != wrapperCloseChar) {
                return -1;
            }
            i = JavaSourceText.skipJavaTrivia(source, i + 1);
        }
        if (i >= source.length() || source.charAt(i) != ')' || elements.isEmpty()) {
            return -1;
        }
        expressions.add(String.join(delim.value, elements));
        return i + 1;
    }

    private static int tryExtractStringFormat(
        String source,
        int start,
        Map<String, String> vars,
        List<String> expressions
    ) {
        int i = JavaSourceText.skipJavaTrivia(source, start + "String".length());
        if (i >= source.length() || source.charAt(i) != '.') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        if (!source.startsWith("format", i)) {
            return -1;
        }
        int afterFormat = i + "format".length();
        if (afterFormat < source.length() && Character.isJavaIdentifierPart(source.charAt(afterFormat))) {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, afterFormat);
        if (i >= source.length() || source.charAt(i) != '(') {
            return -1;
        }
        i = JavaSourceText.skipJavaTrivia(source, i + 1);
        int localeEnd = trySkipLocaleArg(source, i);
        if (localeEnd > i) {
            i = JavaSourceText.skipJavaTrivia(source, localeEnd);
            if (i >= source.length() || source.charAt(i) != ',') {
                return -1;
            }
            i = JavaSourceText.skipJavaTrivia(source, i + 1);
        }
        ParsedJavaString template = parseJavaStringExpr(source, i, vars, expressions);
        if (template == null) {
            return -1;
        }
        return parseFormatArgsAndEmit(source, template.value, template.nextPos, vars, expressions);
    }

    private static int trySkipLocaleArg(String source, int start) {
        int i = start;
        if (source.startsWith("new", i) && (i + 3 >= source.length() || !Character.isJavaIdentifierPart(source.charAt(i + 3)))) {
            int p = JavaSourceText.skipJavaTrivia(source, i + 3);
            if (source.startsWith("java.util.", p)) {
                p += "java.util.".length();
            }
            if (source.startsWith("Locale", p) && (p + 6 >= source.length() || !Character.isJavaIdentifierPart(source.charAt(p + 6)))) {
                int open = JavaSourceText.skipJavaTrivia(source, p + 6);
                if (open < source.length() && source.charAt(open) == '(') {
                    int close = JavaSourceText.findMatchingCloseParen(source, open + 1);
                    return close > open ? close : -1;
                }
            }
            return -1;
        }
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
        int afterName = JavaSourceText.skipJavaTrivia(source, p);
        if (afterName < source.length() && source.charAt(afterName) == '(') {
            int close = JavaSourceText.findMatchingCloseParen(source, afterName + 1);
            return close > afterName ? close : -1;
        }
        return p;
    }

    private static int tryExtractParenthesizedTernary(
        String source,
        int openParen,
        String prefix,
        Map<String, String> vars,
        List<String> expressions
    ) {
        int endAfterClose = JavaSourceText.findMatchingCloseParen(source, openParen + 1);
        if (endAfterClose < 0) {
            return -1;
        }
        int closeParen = endAfterClose - 1;
        int nestedParen = 0;
        int qPos = -1;
        for (int k = openParen + 1; k < closeParen; ) {
            char ch = source.charAt(k);
            if (ch == '/' && k + 1 < closeParen && (source.charAt(k + 1) == '/' || source.charAt(k + 1) == '*')) {
                k = JavaSourceText.skipComment(source, k);
                continue;
            }
            if (ch == '"' || ch == '\'') {
                k = JavaSourceText.skipJavaLiteral(source, k);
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
        ParsedJavaString trueBranch = parseJavaStringExpr(source, qPos + 1, vars, expressions);
        if (trueBranch == null) {
            return -1;
        }
        int colonPos = JavaSourceText.skipJavaTrivia(source, trueBranch.nextPos);
        if (colonPos >= closeParen || source.charAt(colonPos) != ':') {
            return -1;
        }
        ParsedJavaString falseBranch = parseJavaStringExpr(source, colonPos + 1, vars, expressions);
        if (falseBranch == null || JavaSourceText.skipJavaTrivia(source, falseBranch.nextPos) != closeParen) {
            return -1;
        }
        expressions.add(prefix + trueBranch.value);
        expressions.add(prefix + falseBranch.value);
        return endAfterClose;
    }

    private static int parseFormatArgsAndEmit(
        String source,
        String template,
        int startAfterTemplateOrParen,
        Map<String, String> vars,
        List<String> expressions
    ) {
        int len = source.length();
        int i = JavaSourceText.skipJavaTrivia(source, startAfterTemplateOrParen);
        List<String> args = new ArrayList<>();
        if (i < len && source.charAt(i) == ',') {
            i = JavaSourceText.skipJavaTrivia(source, i + 1);
        }
        while (i < len && source.charAt(i) != ')') {
            ParsedJavaString arg = parseJavaStringExpr(source, i, vars, expressions);
            if (arg == null) {
                return -1;
            }
            args.add(arg.value);
            i = JavaSourceText.skipJavaTrivia(source, arg.nextPos);
            if (i < len && source.charAt(i) == ',') {
                i = JavaSourceText.skipJavaTrivia(source, i + 1);
            } else {
                break;
            }
        }
        if (i >= len || source.charAt(i) != ')') {
            return -1;
        }
        expressions.add(JavaSourceText.applyPrintfFormat(template, args));
        return i + 1;
    }

    private static void flushExpression(List<String> expressions, StringBuilder current) {
        if (!current.isEmpty()) {
            expressions.add(current.toString());
            current.setLength(0);
        }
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
        int i = JavaSourceText.skipToLineBreak(text, start);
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

    private static List<Token> tokenizeSql(String sql, Deque<WorkItem> worklist, Set<String> seen) {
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
                i = JavaSourceText.skipToLineBreak(sql, i + 2);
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
                    pushWork(worklist, seen, body, true);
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

    private static boolean hasMutationStatement(List<Token> tokens, Deque<WorkItem> worklist, Set<String> seen, boolean plpgsql) {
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
            if (tok.isWord("begin") || tok.isWord("then") || tok.isWord("else") || tok.isWord("loop")) {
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
            if (parenDepth == 0 && atPlpgsqlStmtStart
                && tok.kind == TokenKind.OTHER && "<".equals(tok.text)
                && i + 4 < size
                && tokens.get(i + 1).kind == TokenKind.OTHER && "<".equals(tokens.get(i + 1).text)
                && tokens.get(i + 2).isIdent()
                && tokens.get(i + 3).kind == TokenKind.OTHER && ">".equals(tokens.get(i + 3).text)
                && tokens.get(i + 4).kind == TokenKind.OTHER && ">".equals(tokens.get(i + 4).text)) {
                i += 4;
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
                if (collectExecuteSql(tokens, i + 1, nextSemicolon[i + 1], stringVars, worklist, seen, plpgsql)) {
                    return true;
                }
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
            case "if", "elsif", "elseif", "else", "case", "when", "then", "end", "for", "while", "loop",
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
        String targetVar = tokens.get(targetPos).text.toLowerCase(Locale.ROOT);
        if (value != null) {
            stringVars.put(targetVar, value);
        } else {
            stringVars.remove(targetVar);
        }
    }

    private static void collectDoStringBody(List<Token> tokens, int pos, int stmtEnd, Deque<WorkItem> worklist, Set<String> seen) {
        int cursor = pos;
        if (cursor + 1 < stmtEnd && tokens.get(cursor).isWord("language") && tokens.get(cursor + 1).isIdent()) {
            cursor += 2;
        }
        StringBuilder body = new StringBuilder();
        while (cursor < stmtEnd && tokens.get(cursor).kind == TokenKind.STRING) {
            body.append(tokens.get(cursor).text);
            cursor++;
        }
        if (!body.isEmpty()) {
            pushWork(worklist, seen, body.toString(), true);
        }
    }

    private static void collectCreateFunctionBodies(
        List<Token> tokens,
        int pos,
        int[] nextSemicolon,
        Deque<WorkItem> worklist,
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
                    StringBuilder body = new StringBuilder();
                    while (bodyPos < stmtEnd && tokens.get(bodyPos).kind == TokenKind.STRING) {
                        body.append(tokens.get(bodyPos).text);
                        bodyPos++;
                    }
                    pushWork(worklist, seen, body.toString(), true);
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
                if ((inDeclare || k == start + 1)
                    && tok.kind == TokenKind.OTHER && ":".equals(tok.text)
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
                if (!inDeclare) {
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
        // Invalidate any prior safe binding when a reassignment cannot be statically resolved (fail closed).
        stringVars.remove(varName);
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

    private static boolean collectExecuteSql(
        List<Token> tokens,
        int pos,
        int stmtEnd,
        Map<String, String> stringVars,
        Deque<WorkItem> worklist,
        Set<String> seen,
        boolean plpgsql
    ) {
        if (pos >= stmtEnd) {
            return false;
        }
        if (!plpgsql && (tokens.get(pos).isWord("function") || tokens.get(pos).isWord("procedure"))) {
            return false;
        }
        int exprEnd = stmtEnd;
        if (plpgsql) {
            int intoIdx = findTopLevelWord(tokens, pos, stmtEnd, "into");
            int usingIdx = findTopLevelWord(tokens, pos, stmtEnd, "using");
            if (intoIdx >= 0) {
                exprEnd = Math.min(exprEnd, intoIdx);
            }
            if (usingIdx >= 0) {
                exprEnd = Math.min(exprEnd, usingIdx);
            }
        }
        String evaluated = evaluateSqlStringExpr(tokens, pos, exprEnd, stringVars, 0);
        if (evaluated != null && !evaluated.isEmpty()) {
            pushWork(worklist, seen, evaluated, false);
            return false;
        }
        // Fail closed when a dynamic EXECUTE expression cannot be statically resolved to safe SQL.
        if (plpgsql) {
            return true;
        }
        for (int k = pos; k < stmtEnd; k++) {
            Token t = tokens.get(k);
            if (t.kind == TokenKind.STRING || t.kind == TokenKind.LPAREN
                || (t.kind == TokenKind.OTHER && "|".equals(t.text))
                || t.isWord("case")
                || (t.isIdent() && stringVars.containsKey(t.text.toLowerCase(Locale.ROOT)))) {
                return true;
            }
        }
        return false;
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
        boolean expectOperand = true;
        boolean sawValue = false;
        while (cursor < end) {
            Token tok = tokens.get(cursor);
            if (!expectOperand) {
                if (tok.kind == TokenKind.OTHER && "|".equals(tok.text)
                    && cursor + 1 < end && tokens.get(cursor + 1).kind == TokenKind.OTHER && "|".equals(tokens.get(cursor + 1).text)) {
                    cursor += 2;
                    expectOperand = true;
                    continue;
                }
                return null;
            }
            if (tok.kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 1);
                if (close < 0 || close > end) {
                    return null;
                }
                String inner = evaluateSqlStringExpr(tokens, cursor + 1, close - 1, stringVars, depth + 1);
                if (inner == null) {
                    return null;
                }
                assembled.append(inner);
                sawValue = true;
                expectOperand = false;
                cursor = skipTypeCast(tokens, close, end);
                continue;
            }
            if (tok.kind == TokenKind.STRING) {
                assembled.append(tok.text);
                sawValue = true;
                expectOperand = false;
                cursor = skipTypeCast(tokens, cursor + 1, end);
                continue;
            }
            if (tok.isIdent() && cursor + 1 < end && tokens.get(cursor + 1).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 2);
                if (close < 0 || close > end) {
                    return null;
                }
                String fnValue = evaluateSqlStringFunction(tok.text, tokens, cursor + 2, close - 1, stringVars, depth + 1);
                if (fnValue == null) {
                    return null;
                }
                assembled.append(fnValue);
                sawValue = true;
                expectOperand = false;
                cursor = skipTypeCast(tokens, close, end);
                continue;
            }
            if (tok.isIdent()
                && "pg_catalog".equalsIgnoreCase(tok.text)
                && cursor + 3 < end
                && tokens.get(cursor + 1).kind == TokenKind.DOT
                && tokens.get(cursor + 2).isIdent()
                && tokens.get(cursor + 3).kind == TokenKind.LPAREN) {
                int close = findMatchingCloseParen(tokens, cursor + 4);
                if (close < 0 || close > end) {
                    return null;
                }
                String fnValue = evaluateSqlStringFunction(tokens.get(cursor + 2).text, tokens, cursor + 4, close - 1, stringVars, depth + 1);
                if (fnValue == null) {
                    return null;
                }
                assembled.append(fnValue);
                sawValue = true;
                expectOperand = false;
                cursor = skipTypeCast(tokens, close, end);
                continue;
            }
            if (tok.isIdent() && stringVars.containsKey(tok.text.toLowerCase(Locale.ROOT))) {
                assembled.append(stringVars.get(tok.text.toLowerCase(Locale.ROOT)));
                sawValue = true;
                expectOperand = false;
                cursor = skipTypeCast(tokens, cursor + 1, end);
                continue;
            }
            return null;
        }
        return (sawValue && !expectOperand) ? assembled.toString() : null;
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
        int s = start;
        int e = end;
        while (s < e && tokens.get(s).kind == TokenKind.LPAREN && tokens.get(e - 1).kind == TokenKind.RPAREN) {
            s++;
            e--;
        }
        if (s >= e) {
            return null;
        }
        int numEnd = s + 1;
        if (numEnd < e) {
            int afterCast = skipTypeCast(tokens, numEnd, e);
            if (afterCast != e) {
                return null;
            }
        }
        try {
            return Integer.parseInt(tokens.get(s).text);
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
            if (arg == null) {
                return null;
            }
            out.append(arg);
        }
        return out.toString();
    }

    private static String evaluateConcatWs(List<String> args) {
        String sep = args.getFirst();
        if (sep == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        boolean first = true;
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg == null) {
                return null;
            }
            if (!first) {
                out.append(sep);
            }
            out.append(arg);
            first = false;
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
                explicitIndex = JavaSourceText.parseBoundedPosition(template.substring(p, afterPos - 1));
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
                    if (replacement == null) {
                        return null;
                    }
                    if (type == 'L') {
                        out.append('\'').append(replacement.replace("'", "''")).append('\'');
                    } else {
                        out.append(replacement);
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
                int d = JavaSourceText.asciiHexDigit(sql.charAt(escapeIndex + 1 + digits));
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
            int cp = JavaSourceText.parseHex(sql, escapeIndex + 1, 4);
            if (cp >= 0) {
                out.append((char) cp);
                return escapeIndex + 4;
            }
        }
        if (escaped == 'U' && escapeIndex + 8 < len) {
            int cp = JavaSourceText.parseHex(sql, escapeIndex + 1, 8);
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
                    int cp = JavaSourceText.parseHex(raw, i + 2, 6);
                    if (cp >= 0 && Character.isValidCodePoint(cp)) {
                        decoded.appendCodePoint(cp);
                        i += 7;
                        continue;
                    }
                } else if (i + 4 < len) {
                    int cp = JavaSourceText.parseHex(raw, i + 1, 4);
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
