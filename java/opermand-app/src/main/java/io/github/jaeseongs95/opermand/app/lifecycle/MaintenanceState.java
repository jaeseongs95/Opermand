package io.github.jaeseongs95.opermand.app.lifecycle;

/** Reported reservation status values exposed over the admin maintenance API. */
public enum MaintenanceState {
    IDLE("idle"),
    RESERVED("reserved"),
    RESERVED_BY_OWNER("reserved-by-owner");

    private final String wireValue;

    MaintenanceState(String wireValue) {
        this.wireValue = wireValue;
    }

    public String wireValue() {
        return wireValue;
    }
}
