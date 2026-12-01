package io.github.jaeseongs95.opermand.server.health;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import io.github.jaeseongs95.opermand.server.assembly.StorageSettings;

/**
 * Actuator {@link HealthIndicator} verifying database connectivity and data-directory writability
 * (stage 4 design A.2, B-5, S4-HE-01, S4-HE-02). Details are never exposed on {@code /health}.
 */
@Component
public class StorageHealthIndicator implements HealthIndicator {

    private static final Logger LOG = LoggerFactory.getLogger(StorageHealthIndicator.class);

    private final DataSource dataSource;
    private final StorageSettings storageSettings;

    public StorageHealthIndicator(DataSource dataSource, StorageSettings storageSettings) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.storageSettings = Objects.requireNonNull(storageSettings, "storageSettings");
    }

    @Override
    public Health health() {
        if (!isDataDirectoryWritable()) {
            return Health.down().build();
        }
        if (!isDatabaseReachable()) {
            return Health.down().build();
        }
        return Health.up().build();
    }

    private boolean isDataDirectoryWritable() {
        Path artifacts = storageSettings.artifactsFolder();
        Path dataDir = artifacts.getParent() != null ? artifacts.getParent() : artifacts;
        return Files.isDirectory(dataDir) && Files.isWritable(dataDir);
    }

    private boolean isDatabaseReachable() {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT 1");
             ResultSet rs = statement.executeQuery()) {
            return rs.next();
        } catch (Exception ex) {
            LOG.debug("Storage health database connectivity check failed ({})", ex.getClass().getSimpleName());
            return false;
        }
    }
}
