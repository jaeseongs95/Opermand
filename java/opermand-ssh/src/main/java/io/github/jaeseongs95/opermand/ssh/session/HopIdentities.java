package io.github.jaeseongs95.opermand.ssh.session;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.app.remote.SshCredential;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.apache.sshd.client.auth.password.PasswordIdentityProvider;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.OpenSshCertificate;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.session.SessionContext;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The identities MINA offers to a server, chosen by the credential of the profile of that server ({@link HopRouting}): the one place a {@link SecretValue} is revealed,
 * and only to hand its characters to MINA. The SSH agent is not supported by this adapter: an {@code Agent} credential offers nothing, so the login fails.
 * When a key credential carries a loaded OpenSSH certificate, it is parsed into an {@link OpenSshCertificate} and presented as {@code KeyPair(cert, privateKey)}.
 */
final class HopIdentities implements PasswordIdentityProvider, KeyIdentityProvider {

    private static final Logger LOG = LoggerFactory.getLogger(HopIdentities.class);

    private final HopRouting routing;
    private final ConnectAttempt attempt;

    HopIdentities(HopRouting routing, ConnectAttempt attempt) {
        this.routing = routing;
        this.attempt = attempt;
    }

    @Override
    public Iterable<String> loadPasswords(SessionContext session) {
        Optional<Hop> found = routing.find(session);
        if (found.isEmpty()) {
            LOG.warn("Withholding password credentials for an unidentified SSH session (fail-closed)");
            return List.of();
        }
        Hop hop = found.orElseThrow();
        attempt.credentialAsked(hop);
        SshCredential.Password password = passwordOf(hop.credential());
        if (password != null) {
            char[] characters = password.password().reveal();
            String text = String.valueOf(characters);
            Arrays.fill(characters, '\0');
            return List.of(text);
        }
        return List.of();
    }

    @Override
    public Iterable<KeyPair> loadKeys(SessionContext session) throws IOException, GeneralSecurityException {
        Optional<Hop> found = routing.find(session);
        if (found.isEmpty()) {
            LOG.warn("Withholding key credentials for an unidentified SSH session (fail-closed)");
            return List.of();
        }
        Hop hop = found.orElseThrow();
        attempt.credentialAsked(hop);
        SshCredential.PrivateKey key = privateKeyOf(hop.credential());
        if (key == null) {
            return List.of();
        }
        char[] pem = key.pem().reveal();
        byte[] bytes = null;
        char[] passphraseChars = null;
        try {
            bytes = encodePemAndClear(pem);
            FilePasswordProvider passphrase = FilePasswordProvider.EMPTY;
            if (key.passphrase() instanceof Setting.Given<SecretValue> given) {
                passphraseChars = given.value().reveal();
                passphrase = FilePasswordProvider.of(String.valueOf(passphraseChars));
            }
            Iterable<KeyPair> keys = SecurityUtils.loadKeyPairIdentities(
                session, NamedResource.ofName(hop.alias().value()), new ByteArrayInputStream(bytes), passphrase);
            if (keys == null) {
                return List.of();
            }
            if (key.certificate() instanceof Setting.Given<String> certSetting && !certSetting.value().isBlank()) {
                OpenSshCertificate certificate = parseCertificate(session, certSetting.value());
                List<KeyPair> pairs = new ArrayList<>();
                for (KeyPair pair : keys) {
                    pairs.add(new KeyPair(certificate, pair.getPrivate()));
                }
                return List.copyOf(pairs);
            }
            return keys;
        } finally {
            Arrays.fill(pem, '\0');
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
            if (passphraseChars != null) {
                Arrays.fill(passphraseChars, '\0');
            }
        }
    }

    static byte[] encodePemAndClear(char[] pem) throws IOException {
        byte[] bufferBacking = null;
        try {
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(pem));
            if (encoded.hasArray()) {
                bufferBacking = encoded.array();
            }
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } finally {
            Arrays.fill(pem, '\0');
            if (bufferBacking != null) {
                Arrays.fill(bufferBacking, (byte) 0);
            }
        }
    }

    private static OpenSshCertificate parseCertificate(SessionContext session, String certText) throws IOException, GeneralSecurityException {
        for (String line : certText.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            AuthorizedKeyEntry entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(trimmed);
            PublicKey key = entry.resolvePublicKey(session, PublicKeyEntryResolver.FAILING);
            if (!(key instanceof OpenSshCertificate certificate)) {
                throw new GeneralSecurityException("Expected an OpenSSH certificate entry");
            }
            return certificate;
        }
        throw new GeneralSecurityException("No OpenSSH certificate entry found");
    }

    private static SshCredential.Password passwordOf(SshCredential credential) {
        return switch (credential) {
            case SshCredential.Password pw -> pw;
            case SshCredential.KeyAndPassword both -> both.password();
            case SshCredential.PrivateKey key -> null;
            case SshCredential.Agent agent -> null;
        };
    }

    private static SshCredential.PrivateKey privateKeyOf(SshCredential credential) {
        return switch (credential) {
            case SshCredential.PrivateKey key -> key;
            case SshCredential.KeyAndPassword both -> both.privateKey();
            case SshCredential.Password pw -> null;
            case SshCredential.Agent agent -> null;
        };
    }
}
