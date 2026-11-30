package io.github.jaeseongs95.opermand.server.health;

import java.util.Objects;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;

/**
 * Actuator {@link HealthIndicator} reporting {@code DOWN} while a maintenance reservation window is active
 * (stage 4 design A.2, B-5, S4-HE-01, S4-HE-02).
 */
@Component
public class AdmissionHealthIndicator implements HealthIndicator {

    private final MaintenanceStore maintenanceStore;

    public AdmissionHealthIndicator(MaintenanceStore maintenanceStore) {
        this.maintenanceStore = Objects.requireNonNull(maintenanceStore, "maintenanceStore");
    }

    @Override
    public Health health() {
        return maintenanceStore.occupied() ? Health.down().build() : Health.up().build();
    }
}
