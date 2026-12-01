package io.github.jaeseongs95.opermand.app.secret;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.remote.SecretValue;
import io.github.jaeseongs95.opermand.domain.target.SecretReference;

/**
 * Composite {@link SecretResolver} routing each {@link SecretReference} to the {@link SecretProvider} matching {@link SecretReference#provider()}.
 */
@Component
public class CompositeSecretResolver implements SecretResolver {

    private final Map<String, SecretProvider> providers;

    public CompositeSecretResolver(List<SecretProvider> providers) {
        Objects.requireNonNull(providers, "providers");
        Map<String, SecretProvider> byName = new LinkedHashMap<>();
        for (SecretProvider provider : providers) {
            Objects.requireNonNull(provider, "provider");
            String name = Objects.requireNonNull(provider.provider(), "provider name");
            if (byName.putIfAbsent(name, provider) != null) {
                throw new IllegalStateException("Duplicate SecretProvider registered for scheme: " + name);
            }
        }
        this.providers = Map.copyOf(byName);
    }

    @Override
    public SecretValue resolve(SecretReference reference) {
        Objects.requireNonNull(reference, "reference");
        SecretProvider provider = providers.get(reference.provider());
        if (provider == null) {
            throw new SecretResolutionException(reference, "Unsupported secret provider: " + reference.provider());
        }
        return provider.resolve(reference);
    }
}
