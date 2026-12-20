package io.github.jaeseongs95.opermand.app.config;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.function.IntSupplier;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.jaeseongs95.opermand.domain.attachment.AttachmentIdGenerator;
import io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier;
import io.github.jaeseongs95.opermand.domain.command.RuleApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.id.ArtifactIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.ArtifactUuidGenerator;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.redact.VendorOutputRedactor;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;

/**
 * Core infrastructure beans ({@link Clock}, {@link SecureRandom}, {@code availableCpus}) and explicit registrations
 * for pure-Java {@code opermand-domain} services so the domain module remains completely free of Spring.
 *
 * <p>A test replaces {@link Clock} by {@code Clock.fixed} or {@code Clock.offset} (no {@code @Primary} here, so a test
 * configuration can override the bean by name).
 */
@Configuration(proxyBeanMethods = false)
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

    @Bean
    public Sha256Digester sha256Digester() {
        return new Sha256Digester();
    }

    @Bean
    public OperationIdGenerator operationIdGenerator(SecureRandom secureRandom) {
        return new OperationIdGenerator(secureRandom);
    }

    @Bean
    public ArtifactIdGenerator artifactIdGenerator(SecureRandom secureRandom) {
        return new ArtifactIdGenerator(secureRandom);
    }

    @Bean
    public ArtifactUuidGenerator artifactUuidGenerator(SecureRandom secureRandom) {
        return new ArtifactUuidGenerator(secureRandom);
    }

    @Bean
    public AttachmentIdGenerator attachmentIdGenerator(SecureRandom secureRandom) {
        return new AttachmentIdGenerator(secureRandom);
    }

    @Bean
    public VendorCommandClassifier vendorCommandClassifier() {
        return new VendorCommandClassifier();
    }

    @Bean
    public VendorOutputRedactor vendorOutputRedactor() {
        return new VendorOutputRedactor();
    }

    @Bean
    public RuleApprovalPolicy ruleApprovalPolicy() {
        return new RuleApprovalPolicy();
    }

    @Bean
    public OperationScheduler operationScheduler() {
        return new OperationScheduler();
    }
}
