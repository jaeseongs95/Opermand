package io.github.jaeseongs95.opermand.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Principles 6: a log message of this module is a constant text with SLF4J placeholders, never a string that was put together with {@code +}. The
 * placeholder form keeps the message a constant for the log tools and lets the logger skip the work when the level is off; the throwable stays the last argument.
 * The test reads the sources of this module, because no rule on the compiled classes can see a concatenation that the compiler folded into an invokedynamic call.
 */
@VeridgerKind("UNIT")
class LogMessagesTest {

    private static final Pattern LOG_CALL_START = Pattern.compile("\\bLOG\\.(?:trace|debug|info|warn|error)\\(");
    private static final Pattern CONCATENATION = Pattern.compile("\"\\s*\\+|\\+\\s*\"");

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3927")
    @Test
    @DisplayName("no log call of opermand-app builds its message with +; every message is a constant text with {} placeholders")
    void noLogMessageIsConcatenated() throws IOException {
        Path sources = Path.of("src", "main", "java");
        assertThat(sources).as("the test runs in the folder of the module").isDirectory();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                var calls = LOG_CALL_START.matcher(text);
                while (calls.find()) {
                    String invocation = extractBalancedCall(text, calls.end() - 1);
                    if (CONCATENATION.matcher(stripQuotedBodies(invocation)).find()) {
                        violations.add(file + ": " + invocation.lines().findFirst().orElse(""));
                    }
                }
            }
        }
        assertThat(violations).isEmpty();
    }

    private static String extractBalancedCall(String text, int openParenIndex) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = openParenIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inString) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
            } else if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
            } else if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return text.substring(openParenIndex, i + 1);
                }
            }
        }
        return text.substring(openParenIndex);
    }

    private static String stripQuotedBodies(String call) {
        StringBuilder out = new StringBuilder(call.length());
        boolean inString = false;
        for (int i = 0; i < call.length(); i++) {
            char c = call.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < call.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                    out.append('"');
                }
                continue;
            }
            out.append(c);
            if (c == '"') {
                inString = true;
            }
        }
        return out.toString();
    }
}
