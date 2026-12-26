package io.github.jaeseongs95.opermand.app.secret;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CompositeSecretResolverTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4107")
    @Test
    @DisplayName("Routes secret:// references to the matching SecretProvider by provider scheme")
    void routesToMatchingProvider() {
        SecretProvider fileProvider = stubProvider("file", "from-file");
        SecretProvider vaultProvider = stubProvider("vault", "from-vault");
        CompositeSecretResolver resolver = new CompositeSecretResolver(List.of(fileProvider, vaultProvider));

        assertThat(resolver.resolve(SecretReference.parse("secret://file/db-pass"))).isEqualTo(SecretValue.of("from-file"));
        assertThat(resolver.resolve(SecretReference.parse("secret://vault/ssh-key"))).isEqualTo(SecretValue.of("from-vault"));
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4108")
    @Test
    @DisplayName("Throws SecretResolutionException with reference context when provider scheme is unknown")
    void throwsOnUnknownProvider() {
        CompositeSecretResolver resolver = new CompositeSecretResolver(List.of(stubProvider("file", "v")));
        SecretReference ref = SecretReference.parse("secret://keychain/item1");

        assertThatThrownBy(() -> resolver.resolve(ref))
            .isInstanceOfSatisfying(SecretResolutionException.class, ex -> {
                assertThat(ex.reference()).isEqualTo(ref);
                assertThat(ex.getMessage()).contains("secret://keychain/item1").contains("keychain");
            });
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-4109")
    @Test
    @DisplayName("Rejects duplicate provider registrations and preserves cause in SecretResolutionException")
    void rejectsDuplicateProvidersAndPreservesCause() {
        assertThatThrownBy(() -> new CompositeSecretResolver(List.of(stubProvider("file", "a"), stubProvider("file", "b"))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Duplicate SecretProvider");

        SecretReference ref = SecretReference.parse("secret://file/missing");
        IllegalStateException cause = new IllegalStateException("io failure");
        SecretResolutionException wrapped = new SecretResolutionException(ref, "cannot read", cause);
        assertThat(wrapped.reference()).isEqualTo(ref);
        assertThat(wrapped.getCause()).isSameAs(cause);
        assertThat(wrapped.getMessage()).contains("secret://file/missing").contains("cannot read");
    }

    private static SecretProvider stubProvider(String name, String value) {
        return new SecretProvider() {
            @Override
            public String provider() {
                return name;
            }

            @Override
            public SecretValue resolve(SecretReference reference) {
                return SecretValue.of(value);
            }
        };
    }
}
