package io.github.jaeseongs95.opermand.app.output;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.veridger.adapter.junit5.VeridgerCase;
import org.veridger.adapter.junit5.VeridgerKind;

@VeridgerKind("UNIT")
class OutputFormatTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4061")
    @Test
    @DisplayName("OutputFormat exposes canonical wire names and parses only exact lowercase values")
    void wireAndFromWireMatchContract() {
        assertThat(OutputFormat.TEXT.wire()).isEqualTo("text");
        assertThat(OutputFormat.JSON.wire()).isEqualTo("json");

        assertThat(OutputFormat.fromWire("text")).contains(OutputFormat.TEXT);
        assertThat(OutputFormat.fromWire("json")).contains(OutputFormat.JSON);
        assertThat(OutputFormat.fromWire(null)).isEmpty();
        assertThat(OutputFormat.fromWire("")).isEmpty();
        assertThat(OutputFormat.fromWire("   ")).isEmpty();
        assertThat(OutputFormat.fromWire(" text")).isEmpty();
        assertThat(OutputFormat.fromWire("text ")).isEmpty();
        assertThat(OutputFormat.fromWire(" text ")).isEmpty();
        assertThat(OutputFormat.fromWire(" json")).isEmpty();
        assertThat(OutputFormat.fromWire("json ")).isEmpty();
        assertThat(OutputFormat.fromWire("\ttext")).isEmpty();
        assertThat(OutputFormat.fromWire("json\n")).isEmpty();
        assertThat(OutputFormat.fromWire("\u3000text")).isEmpty();
        assertThat(OutputFormat.fromWire("TEXT")).isEmpty();
        assertThat(OutputFormat.fromWire("JSON")).isEmpty();
        assertThat(OutputFormat.fromWire("xml")).isEmpty();
    }
}
