package io.github.jaeseongs95.opermand.app.config;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.function.IntSupplier;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/**
 * Core infrastructure beans ({@link Clock}, {@link SecureRandom}, {@code availableCpus}) plus component scanning
 * of {@code opermand-domain} {@code @Component} services ({@code Sha256Digester}, ID generators, {@code VendorCommandClassifier},
 * {@code VendorOutputRedactor}, {@code OperationScheduler}, {@code RuleApprovalPolicy}).
 *
 * <p>A test replaces {@link Clock} by {@code Clock.fixed} or {@code Clock.offset} (no {@code @Primary} here, so a test
 * configuration can override the bean by name).
 */
@Configuration(proxyBeanMethods = false)
@ComponentScan("io.github.jaeseongs95.opermand.domain")
public class DomainBeans {

    /** The one clock; UTC, never the system default zone (rule A-TIME). */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /** One instance for the whole application; it is created once, not per call. */
    @Bean
    public SecureRandom secureRandom() {
        return new SecureRandom();
    }

    /** The JVM's processor count; an {@link IntSupplier} lets a test supply another count without a custom single-impl interface. */
    @Bean
    public IntSupplier availableCpus() {
        return () -> Runtime.getRuntime().availableProcessors();
    }
}
