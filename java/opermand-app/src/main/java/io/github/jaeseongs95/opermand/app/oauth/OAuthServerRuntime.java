package io.github.jaeseongs95.opermand.app.oauth;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;

import org.springframework.stereotype.Component;

/** Shared OAuth 2.1 runtime settings, policy/key-ring holders, URI policy, clock, and randomness. */
@Component
public final class OAuthServerRuntime {

    private final OAuthServerSettings settings;
    private final OAuthServerSettings.RuntimePolicyHolder policyHolder;
    private final OAuthServerSettings.KeyRingHolder keyRingHolder;
    private final OAuthUriPolicy uriPolicy;
    private final Clock clock;
    private final SecureRandom random;

    public OAuthServerRuntime(
        OAuthServerSettings settings,
        OAuthServerSettings.RuntimePolicyHolder policyHolder,
        OAuthServerSettings.KeyRingHolder keyRingHolder,
        OAuthUriPolicy uriPolicy,
        Clock clock,
        SecureRandom random
    ) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.policyHolder = Objects.requireNonNull(policyHolder, "policyHolder");
        this.keyRingHolder = Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        this.uriPolicy = Objects.requireNonNull(uriPolicy, "uriPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.random = Objects.requireNonNull(random, "random");
    }

    public OAuthServerSettings settings() {
        return settings;
    }

    public OAuthServerSettings.RuntimePolicyHolder policyHolder() {
        return policyHolder;
    }

    public OAuthServerSettings.KeyRingHolder keyRingHolder() {
        return keyRingHolder;
    }

    public OAuthUriPolicy uriPolicy() {
        return uriPolicy;
    }

    public Clock clock() {
        return clock;
    }

    public SecureRandom random() {
        return random;
    }
}
