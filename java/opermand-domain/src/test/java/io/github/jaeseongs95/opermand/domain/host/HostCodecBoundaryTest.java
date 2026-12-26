package io.github.jaeseongs95.opermand.domain.host;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class HostCodecBoundaryTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3748")
    @Test
    @DisplayName("AceLabel validates RFC 3492 decoding boundaries, overflow, surrogates, combining marks, and non-canonical forms")
    void aceLabelBoundaries() {
        // Valid canonical A-labels: German sharp s, combining marks, uppercase input digits decoded properly
        assertThat(new AceLabel("fuball-cta").isCanonical()).isTrue(); // fußball
        assertThat(new AceLabel("bcher-kva").isCanonical()).isTrue();  // bücher
        assertThat(new AceLabel("mnchen-3ya").isCanonical()).isTrue(); // münchen
        // Non-ASCII combining mark + non-ASCII digit + high code points (triggers adapt while-loop scaling)
        // Encode a valid combining mark / non-ASCII letter
        assertThat(new AceLabel("ek-jqa").decode()).isPresent();
        // Uppercase ASCII digit in punycode body decodes (digitValue 'A' to 'Z'), but is not canonical because re-encoded lowercase differs
        assertThat(new AceLabel("BCHER-KVA").decode()).isPresent();
        assertThat(new AceLabel("BCHER-KVA").isCanonical()).isFalse();

        // Non-ASCII character before delimiter -> empty decode
        assertThat(new AceLabel("é-kva").decode()).isEmpty();
        // Invalid character after delimiter (digit >= BASE) -> empty decode
        assertThat(new AceLabel("abc-!").decode()).isEmpty();
        // Overflow in weight or i -> empty decode
        assertThat(new AceLabel("9999999999999999999999").decode()).isEmpty();
        assertThat(new AceLabel("9999999a").decode()).isEmpty();
        // Truncated multi-digit variable-length integer
        assertThat(new AceLabel("abc-z").decode()).isEmpty();

        // Decodes to pure ASCII (no non-ASCII character) -> isIdnText false -> not canonical
        assertThat(new AceLabel("ascii-").isCanonical()).isFalse();
        // Decodes to uppercase non-ASCII or disallowed ASCII symbol (e.g. '_' before '-') -> not canonical
        assertThat(new AceLabel("a_b-kva").isCanonical()).isFalse();
        assertThat(new AceLabel("a0-b-kva").isCanonical()).isTrue();
        // Decodes to non-NFC decomposed string (e + combining acute U+0301 -> NFD, not NFC)
        assertThat(new AceLabel("e-xbb").decode()).contains("e\u0301");
        assertThat(new AceLabel("e-xbb").isCanonical()).isFalse();
        // Decodes to non-letter/non-digit/non-mark symbol (e.g. emoji or punctuation >= 128)
        assertThat(new AceLabel("g6h").isCanonical()).isFalse(); // U+2603 snowman
        // "d800" is a truncated multi-digit Punycode delta (not a hex code point) -> empty decode
        assertThat(new AceLabel("d800").decode()).isEmpty();
        // Exact surrogate code point U+D800 = 55296 = 128 + 55168; encode delta=55168 with bias=72:
        // k=36->t=1: q=55168 -> d=1+(55167%35)=1+12=13 ('n'), q=55167/35=1576
        // k=72->t=1: d=1+(1575%35)=1+0=1 ('b'), q=1575/35=45
        // k=108->t=26: d=26+(19%10)=35 ('9'), q=19/10=1
        // k=144->t=26: d=1 ('b')
        assertThat(new AceLabel("nb9b").decode()).isEmpty();

        // Valid combining spacing mark (Devanagari vowel sign aa U+093E, Mc) + Devanagari letter ka (U+0915)
        // Verify non-spacing mark and non-ASCII digit acceptance in isIdnText
        // Arabic-Indic digit zero U+0660 (1632): delta=1504 -> k=36 t=1: 1+(1503%35)=34('8'), q=42; k=72 t=1: 1+(41%35)=7('h'), q=1; k=108 t=26: 1('b') -> "8hb"
        assertThat(new AceLabel("8hb").isCanonical()).isTrue();
        // Devanagari letter ka (U+0915) + Devanagari vowel sign aa (U+093E, COMBINING_SPACING_MARK) -> NFC composed
        assertThat(new AceLabel("l1b6a").decode()).isPresent();
        // Combining non-spacing mark (U+0300 on 'x' -> x + U+0300 is NFC)
        assertThat(new AceLabel("x-1fa").decode()).isPresent();
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3749")
    @Test
    @DisplayName("Ipv6Literal and HostName reject malformed runs, wrong piece counts, and non-canonical forms")
    void ipv6LiteralAndHostNameBoundaries() {
        assertThat(new Ipv6Literal("::1").isCanonical()).isTrue();
        assertThat(new Ipv6Literal("2001:db8::1").isCanonical()).isTrue();
        assertThat(new Ipv6Literal("2001:db8:0:0:0:0:2:1").isCanonical()).isFalse();
        assertThat(new Ipv6Literal("1:2:3:4:5:6:7").isCanonical()).isFalse();          // < 8 pieces without ::
        assertThat(new Ipv6Literal("1:2:3:4:5:6:7:8:9").isCanonical()).isFalse();      // > 8 pieces without ::
        assertThat(new Ipv6Literal("1:2:3:4::5:6:7:8").isCanonical()).isFalse();       // >= 8 pieces with ::
        assertThat(new Ipv6Literal("1::2::3").isCanonical()).isFalse();                // two ::
        assertThat(new Ipv6Literal("gggg::1").isCanonical()).isFalse();                // bad head hex
        assertThat(new Ipv6Literal("::gggg").isCanonical()).isFalse();                 // bad tail hex
        assertThat(new Ipv6Literal("1:2:3:4:5:6:7:8").isCanonical()).isTrue();

        assertThat(new HostName("example.com").hasDnsLabels()).isTrue();
        assertThat(new HostName("").hasDnsLabels()).isFalse();
        assertThat(new HostName("a".repeat(254)).hasDnsLabels()).isFalse();
        assertThat(new HostName("").endsInNumber()).isFalse();
        assertThat(new HostName("xn--bcher-kva.example").isCanonicalUrlHost()).isTrue();
        assertThat(new HostName("xn--").isCanonicalUrlHost()).isFalse();
        assertThat(new HostName("-bad.example").hasDnsLabels()).isFalse();
    }
}
