package io.github.jaeseongs95.opermand.app.oauth;

/**
 * Optional persistence hook implemented by the server layer ({@code EnvironmentFileEditor}) so
 * runtime policy updates atomically update both the live {@code AtomicReference<OAuthRuntimePolicy>}
 * and the managed {@code .env} file when an editable env file is configured.
 */
public interface OAuthPolicyPersistencePort {

    /**
     * Persists the 7 editable OAuth policy keys to the managed {@code .env} file if available.
     * Returns {@code true} if persisted to {@code .env}, or {@code false} if applied in-memory only.
     */
    boolean persistPolicy(OAuthRuntimePolicy policy);
}
