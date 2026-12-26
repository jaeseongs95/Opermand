package io.github.jaeseongs95.opermand.domain.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CommandTextTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3835")
    @Test
    @DisplayName("a multiline command is accepted as written: LF, CR LF, here-documents, tabs")
    void multilineInputIsAccepted() {
        List<String> commands = List.of("cat <<'EOF'\nline\nEOF\n", "cat <<EOF\n$HOME\nEOF\n", "cat <<-EOF\n\tindented\n\tEOF\n", "cat <<EOF | sort\nb\na\nEOF\n",
            "@'\nline\n'@", "@\"\r\nline\r\n\"@\r\n", "\tcommand\r\n\tnext\r\n", "printf\tfixture", "printf first\r\nprintf second\r\n");
        for (String command : commands) {
            assertThat(new CommandText(command).value()).as("kept exactly as written").isEqualTo(command);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3836")
    @Test
    @DisplayName("line breaks, tabs and outer white space stay part of the text, so each variant is another command")
    void textIsNeverNormalized() {
        List<String> variants = List.of("printf first\nprintf second\n", "printf first\r\nprintf second\r\n", " printf first\nprintf second\n", "printf first\nprintf second",
            "printf\tfirst\nprintf second\n");
        assertThat(variants.stream().map(variant -> new CommandText(variant).value()).distinct()).hasSize(variants.size());
        assertThat(new CommandText("printf first\nprintf second\n").isMultiline()).isTrue();
        assertThat(new CommandText("printf first").isMultiline()).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3837")
    @Test
    @DisplayName("S2-VA-02 32768 UTF-8 bytes are accepted for one-, three- and four-byte characters, 32769 is refused")
    void thirtyTwoKibiBytesBoundary() {
        for (String atom : new String[] {"x", "ä", "가", "😀"}) {
            String exact = maxHeredocOfBytes(atom);
            assertThat(new CommandText(exact).byteLength()).as("atom of %d bytes", atom.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isEqualTo(32768);
            assertThatThrownBy(() -> new CommandText(exact + "x")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3838")
    @Test
    @DisplayName("the control characters and lone surrogates between two lines are refused, as are blank commands")
    void hiddenCharactersAreRefused() {
        int[] codes = {0, '\r', 1, 8, 0x0b, 0x0c, 0x1b, 0x1f, 0x7f, 0x85, 0x00ad, 0x034f, 0x200b, 0x200c, 0x200d, 0x202e, 0x2066, 0x3164, 0xfeff, 0xffa0, 0xd800, 0xdc00};
        for (int code : codes) {
            String command = "printf first\n" + (char) code + "printf second";
            assertThatThrownBy(() -> new CommandText(command)).as("code point %04x", code).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new CommandText("ls " + new String(Character.toChars(0xE0001))))
            .as("Unicode Tag character U+E0001")
            .isInstanceOf(IllegalArgumentException.class);
        for (String blank : new String[] {"", " \n\t\r\n", " ", "﻿"}) {
            assertThatThrownBy(() -> new CommandText(blank)).as("blank command").isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new CommandText(null)).isInstanceOf(NullPointerException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3839")
    @Test
    @DisplayName("S2-VA-02 a SourceText is 1 to 16384 UTF-8 bytes without NUL or hidden characters besides layout")
    void sourceTextBoundary() {
        assertThat(new SourceText("x".repeat(SourceText.MAX_BYTES)).byteLength()).isEqualTo(16384);
        assertThatThrownBy(() -> new SourceText("x".repeat(SourceText.MAX_BYTES + 1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceText("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SourceText("a\0b")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new SourceText("print('ä')\r\n\t# ok\n").value()).contains("\r\n\t");
        for (int code : new int[] {'\r', 0x1b, 0x7f, 0x85, 0x034f, 0x200b, 0x202e, 0x2066, 0x3164, 0xfeff, 0xffa0}) {
            String bad = "print('a')\n# " + (char) code + "hidden\n";
            assertThatThrownBy(() -> new SourceText(bad)).as("code point %04x", code).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new SourceText("print(1)\n# " + new String(Character.toChars(0xE0001))))
            .as("Unicode Tag character U+E0001")
            .isInstanceOf(IllegalArgumentException.class);
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3840")
    @Test
    @DisplayName("S2-VA-02 Utf8Text refuses a lone surrogate and trims the way JavaScript does, including the no-break space")
    void utf8TextRules() {
        assertThatThrownBy(() -> new Utf8Text("a" + (char) 0xd800)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new Utf8Text("가").byteLength()).isEqualTo(3);
        assertThat(new Utf8Text("  x ﻿").trimmed().value()).isEqualTo("x");
        assertThat(new Utf8Text(" x").hasOuterWhitespace()).isTrue();
        assertThat(new Utf8Text("x").hasOuterWhitespace()).isFalse();
        assertThat(new Utf8Text("").isBlank()).isTrue();
        assertThat(new Utf8Text("a​b").hasHiddenCharacters()).isTrue();
        assertThat(new Utf8Text("a\nb").hasHiddenCharactersBesidesLayout()).isFalse();
        assertThat(new Utf8Text("a\rb").hasHiddenCharactersBesidesLayout()).isTrue();
    }

    /** A here-document whose UTF-8 length is exactly the wanted number of bytes: a fixed frame, the atom repeated, and plain x to fill the rest. */
    private static String maxHeredocOfBytes(String atom) {
        String head = "cat <<'EOF'\n\t";
        String tail = "\nEOF\n";
        int atomBytes = atom.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int room = CommandText.MAX_BYTES - head.length() - tail.length();
        return head + atom.repeat(room / atomBytes) + "x".repeat(room % atomBytes) + tail;
    }
}
