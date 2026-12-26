package io.github.jaeseongs95.opermand.store.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.jaeseongs95.opermand.app.storage.PrivateStorages;
import io.github.jaeseongs95.opermand.store.TestStorage;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class AttachmentKeyringTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);

    @VeridgerCase("SSH_PORTAL-TC-SEC-0508")
    @Test
    @DisplayName("findKey returns empty before keyring exists, reloads external rotations from disk, and keeps retired keys")
    void rotatesAndReloadsKeysFromDisk(@TempDir Path dir) {
        PrivateStorages storages = TestStorage.rules();
        Path keyFile = dir.resolve("keys").resolve("attachment.keys");
        AttachmentKeyring reader = new AttachmentKeyring(keyFile, storages, new SecureRandom(), CLOCK);
        assertThat(reader.keyFile()).isEqualTo(keyFile.toAbsolutePath());
        assertThat(reader.findKey("k-missing")).isEmpty();

        AttachmentKeyring writer = new AttachmentKeyring(keyFile, storages, new SecureRandom(), CLOCK);
        AttachmentKeyring.KeyEntry first = writer.activeKey();
        assertThat(reader.findKey(first.keyId())).isPresent();

        AttachmentKeyring.KeyEntry second = writer.rotate();
        assertThat(second.keyId()).isNotEqualTo(first.keyId());
        assertThat(reader.findKey(second.keyId())).isPresent();
        assertThat(reader.findKey(first.keyId())).isPresent();
        assertThat(reader.findKey("k-still-missing")).isEmpty();

        // Second rotation keeps already-retired key untouched
        AttachmentKeyring.KeyEntry third = writer.rotate();
        assertThat(writer.findKey(first.keyId())).isPresent();
        assertThat(writer.findKey(second.keyId())).isPresent();
        assertThat(writer.findKey(third.keyId())).isPresent();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0509")
    @Test
    @DisplayName("Parses comments/blank lines and rejects malformed headers, part counts, key lengths, active counts, and duplicate ids")
    void validatesKeyringFileFormatStrictly(@TempDir Path dir) throws IOException {
        PrivateStorages storages = TestStorage.rules();
        String goodKeyB64 = Base64.getEncoder().encodeToString(new byte[32]);
        String shortKeyB64 = Base64.getEncoder().encodeToString(new byte[16]);

        Path withComments = dir.resolve("comments.keys");
        writePrivateString(storages, withComments, "\n# PAT1-KEYRING v1\n# comment line\n\nk-1 ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\n");
        AttachmentKeyring ok = new AttachmentKeyring(withComments, storages, new SecureRandom(), CLOCK);
        assertThat(ok.activeKey().keyId()).isEqualTo("k-1");

        String[] badContents = {
            "# PAT1-KEYRING v1\nbad-parts-only-two\n",
            "# PAT1-KEYRING v1\n" + "k".repeat(256) + " ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\n",
            "# PAT1-KEYRING v1\nk-short ACTIVE 2026-12-01T00:00:00Z " + shortKeyB64 + "\n",
            "k-no-header ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\n",
            "# PAT1-KEYRING v1\nk-ret RETIRED 2026-12-01T00:00:00Z " + goodKeyB64 + "\n",
            "# PAT1-KEYRING v1\nk-a ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\nk-b ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\n",
            "# PAT1-KEYRING v1\nk-dup ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\nk-dup RETIRED 2026-12-01T00:00:00Z " + goodKeyB64 + "\n",
            "# PAT1-KEYRING v1\nk|bad ACTIVE 2026-12-01T00:00:00Z " + goodKeyB64 + "\n"
        };
        for (int i = 0; i < badContents.length; i++) {
            Path bad = dir.resolve("bad-" + i + ".keys");
            writePrivateString(storages, bad, badContents[i]);
            AttachmentKeyring ring = new AttachmentKeyring(bad, storages, new SecureRandom(), CLOCK);
            assertThatThrownBy(ring::activeKey).as("case %d", i).isInstanceOf(IllegalStateException.class);
        }
    }

    private static void writePrivateString(PrivateStorages storages, Path path, String content) throws IOException {
        try (var ch = storages.open(path, java.util.Set.of(java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE))) {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                assertThat(ch.write(buf)).isPositive();
            }
        }
    }
}
