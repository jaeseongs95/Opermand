package io.github.jaeseongs95.opermand.web.security;

import java.util.Optional;

/**
 * Closed set of capability ticket scopes signed and verified by {@link UiTicketSigner} for MCP Apps cards.
 */
public enum CardTicketScope {
    APPROVAL_DECIDE("approval:decide", "decisionTicket"),
    APPROVAL_DOWNLOAD("approval:download", "downloadTicket"),
    APPROVAL_OUTPUT("approval:output", "outputTicket"),
    TRANSFER("transfer", "bootstrapTicket"),
    UPLOAD("upload", "uploadTicket");

    private final String wire;
    private final String cardMetaField;

    CardTicketScope(String wire, String cardMetaField) {
        this.wire = wire;
        this.cardMetaField = cardMetaField;
    }

    public String wireValue() {
        return wire;
    }

    public String cardMetaField() {
        return cardMetaField;
    }

    public static Optional<CardTicketScope> fromWireValue(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        for (CardTicketScope scope : values()) {
            if (scope.wire.equals(raw)) {
                return Optional.of(scope);
            }
        }
        return Optional.empty();
    }
}
