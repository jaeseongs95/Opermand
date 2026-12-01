package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * What a connection profile proves itself with. The secret values are {@link SecretValue}s, so none of them is in the text of a credential, of a log line or of an
 * exception; the other parts (a public certificate) are not secret. Which variant a profile gets follows its {@code AuthMethod}.
 */
public sealed interface SshCredential permits SshCredential.Agent, SshCredential.Password, SshCredential.PrivateKey, SshCredential.KeyAndPassword {

    /** The SSH agent of the server's account answers; there is nothing to carry. */
    record Agent() implements SshCredential {
    }

    /** A password. */
    record Password(SecretValue password) implements SshCredential {

        public Password {
            Objects.requireNonNull(password, "password");
        }
    }

    /**
     * A private key in PEM text, with the passphrase and the certificate if there are any.
     *
     * @param pem the private key
     * @param passphrase the passphrase of the key, when it has one
     * @param certificate the OpenSSH certificate text that goes with the key, when there is one; public data
     */
    record PrivateKey(SecretValue pem, Setting<SecretValue> passphrase, Setting<String> certificate) implements SshCredential {

        public PrivateKey {
            Objects.requireNonNull(pem, "pem");
            Objects.requireNonNull(passphrase, "passphrase");
            Objects.requireNonNull(certificate, "certificate");
        }
    }

    /**
     * Both a private key and a fallback password resolved for an {@code agent}/default profile so MINA can offer the key first
     * and fall back to password authentication if the server rejects the key (SSH_PORTAL-D-0143).
     */
    record KeyAndPassword(PrivateKey privateKey, Password password) implements SshCredential {

        public KeyAndPassword {
            Objects.requireNonNull(privateKey, "privateKey");
            Objects.requireNonNull(password, "password");
        }
    }
}
