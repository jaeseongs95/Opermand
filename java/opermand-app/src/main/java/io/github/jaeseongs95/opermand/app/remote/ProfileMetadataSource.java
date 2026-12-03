package io.github.jaeseongs95.opermand.app.remote;

import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.Setting;

/**
 * Provides runtime profile metadata ({@code cert} and {@code keychainEntry}) for credential resolution across both
 * static TOML profiles and dynamically managed DB profiles.
 */
public interface ProfileMetadataSource {

    /** Looks up certificate/keychain metadata for {@code alias}. */
    ProfileMetadataLookup lookupMetadata(ProfileAlias alias);

    /** Result of a profile metadata lookup. */
    sealed interface ProfileMetadataLookup permits ProfileMetadataLookup.Found, ProfileMetadataLookup.Absent {

        /** Profile metadata is known. */
        record Found(boolean cert, Setting<String> keychainEntry) implements ProfileMetadataLookup {

            public Found {
                Objects.requireNonNull(keychainEntry, "keychainEntry");
            }
        }

        /** Profile metadata is not registered here; callers may fall back to static catalog metadata. */
        record Absent() implements ProfileMetadataLookup {
        }
    }
}
