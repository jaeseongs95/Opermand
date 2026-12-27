package io.github.jaeseongs95.opermand.app.oauth;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;


/** Shared OAuth 2.1 runtime settings, policy/key-ring holders, URI policy, clock, and randomness. */
public record OAuthServerRuntime(
    OAuthServerSettings settings,
    OAuthServerSettings.RuntimePolicyHolder policyHolder,
    OAuthServerSettings.KeyRingHolder keyRingHolder,
    OAuthUriPolicy uriPolicy,
    Clock clock,
    SecureRandom random
) {
    public OAuthServerRuntime {
        Objects.requireNonNull(settings, "settings");
        Objects.requireNonNull(policyHolder, "policyHolder");
        Objects.requireNonNull(keyRingHolder, "keyRingHolder");
        Objects.requireNonNull(uriPolicy, "uriPolicy");
        Objects.requireNonNull(clock, "clock");
        Objects.requireNonNull(random, "random");
    }
}
