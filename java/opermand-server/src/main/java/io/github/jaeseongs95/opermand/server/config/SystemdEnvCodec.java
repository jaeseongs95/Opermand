package io.github.jaeseongs95.opermand.server.config;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Shared {@code systemd}-compatible {@code EnvironmentFile=} parser and serializer used by
 * {@link EnvironmentFileEditor}, {@link SecretEnvFileLoader}, and {@link RuntimeEnvOverrideLoader}.
 */
final class SystemdEnvCodec {

    SystemdEnvCodec() {
    }

    Map<String, String> parse(String text, boolean strictSyntax) {
        Objects.requireNonNull(text, "text");
        Map<String, String> parsed = new LinkedHashMap<>();
        String[] lines = text.split("\\R", -1);
        for (int idx = 0; idx < lines.length; idx++) {
            int lineNumber = idx + 1;
            String trimmed = lines[idx].trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("export ") || trimmed.startsWith("export\t")) {
                trimmed = trimmed.substring("export".length()).trim();
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                if (strictSyntax) {
                    throw new IllegalArgumentException("Malformed entry in environment file at line " + lineNumber);
                }
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            if (!isSafeEnvKey(key)) {
                if (strictSyntax) {
                    throw new IllegalArgumentException("Invalid key in environment file at line " + lineNumber);
                }
                continue;
            }
            String rawValue = trimmed.substring(eq + 1).trim();
            parsed.put(key, unquote(rawValue, lineNumber, strictSyntax));
        }
        return parsed;
    }

    String format(Map<String, String> entries) {
        Objects.requireNonNull(entries, "entries");
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            sb.append(entry.getKey()).append('=').append(formatValue(entry.getValue())).append('\n');
        }
        return sb.toString();
    }

    String formatValue(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || c == '#' || c == '"' || c == '\'' || c == '\\' || c == ';' || c == '$') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        return quoteValue(value);
    }

    private static String quoteValue(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\t' -> out.append("\\t");
                case '\r' -> out.append("\\r");
                case '\n' -> out.append("\\n");
                default -> out.append(c);
            }
        }
        out.append('"');
        return out.toString();
    }

    String unquote(String value, int lineNumber) {
        return unquote(value, lineNumber, true);
    }

    String unquote(String value, int lineNumber, boolean strictSyntax) {
        if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
            if (strictSyntax && value.indexOf('\'', 1) != value.length() - 1) {
                throw new IllegalArgumentException("Unexpected quote in environment file at line " + lineNumber);
            }
            return value.substring(1, value.length() - 1);
        }
        if (value.startsWith("\"")) {
            StringBuilder out = new StringBuilder(value.length());
            boolean closed = false;
            int i = 1;
            while (i < value.length()) {
                char c = value.charAt(i);
                if (c == '\\' && i + 1 < value.length()) {
                    char next = value.charAt(++i);
                    switch (next) {
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case '"', '\\' -> out.append(next);
                        default -> {
                            out.append('\\');
                            out.append(next);
                        }
                    }
                    i++;
                } else if (c == '"') {
                    if (i == value.length() - 1) {
                        closed = true;
                        break;
                    }
                    if (strictSyntax) {
                        throw new IllegalArgumentException("Unexpected quote in environment file at line " + lineNumber);
                    }
                    out.append(c);
                    i++;
                } else {
                    out.append(c);
                    i++;
                }
            }
            if (closed) {
                return out.toString();
            }
            if (strictSyntax) {
                throw new IllegalArgumentException("Unterminated quote in environment file at line " + lineNumber);
            }
            return value;
        }
        if (strictSyntax && value.startsWith("'")) {
            throw new IllegalArgumentException("Unterminated quote in environment file at line " + lineNumber);
        }
        return value;
    }

    boolean isSafeEnvKey(String key) {
        if (key.isEmpty()) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '.'
                || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
