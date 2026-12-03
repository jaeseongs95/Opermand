package io.github.jaeseongs95.opermand.app.target;

/** Disposition of a write-only SSH secret when updating a managed target profile. */
public enum SecretUpdateAction {
    KEEP,
    REPLACE,
    CLEAR
}
