package io.github.jaeseongs95.opermand.domain.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class StreamDigestTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3760")
    @Test
    @DisplayName("Streams byte slices and multi-buffer files into SHA-256 and SHA-512 digests and resets cleanly")
    void digestsBytesSlicesAndLargeFiles(@TempDir Path tempDir) throws Exception {
        byte[] part1 = "alpha-".getBytes(StandardCharsets.UTF_8);
        byte[] sliced = "xxbravo-yy".getBytes(StandardCharsets.UTF_8);

        StreamDigest sha256 = StreamDigest.sha256()
            .update(part1)
            .update(sliced, 2, 6);
        assertThat(sha256.count()).isEqualTo(12L);

        byte[] combined = "alpha-bravo-".getBytes(StandardCharsets.UTF_8);
        String expected256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(combined));
        assertThat(sha256.finishSha256().hex()).isEqualTo(expected256);
        assertThat(sha256.count()).isZero();

        // Reuse after reset hashes fresh bytes and counts independently
        byte[] small = "reset".getBytes(StandardCharsets.UTF_8);
        String expectedReset = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(small));
        assertThat(sha256.update(small).count()).isEqualTo(small.length);
        assertThat(sha256.finishHex()).isEqualTo(expectedReset);
        assertThat(sha256.count()).isZero();

        // Multi-chunk (> 64 KiB) file hashed with SHA-512
        byte[] large = new byte[150_000];
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) (i & 0xFF);
        }
        Path largeFile = tempDir.resolve("large.bin");
        Files.write(largeFile, large);

        StreamDigest sha512 = StreamDigest.sha512().updateFile(largeFile);
        assertThat(sha512.count()).isEqualTo(150_000L);
        String expected512 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(large));
        assertThat(sha512.finishHex()).isEqualTo(expected512);

        // Missing file throws IOException
        assertThatThrownBy(() -> StreamDigest.sha256().updateFile(tempDir.resolve("missing.bin")))
            .isInstanceOf(IOException.class);
    }
}
