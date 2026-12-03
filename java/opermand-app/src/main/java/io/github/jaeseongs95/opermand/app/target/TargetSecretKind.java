package io.github.jaeseongs95.opermand.app.target;

/** Kind of write-only SSH secret stored encrypted on disk for a managed profile. */
public enum TargetSecretKind {
    PRIVATE_KEY,
    PASSWORD,
    PASSPHRASE
}
