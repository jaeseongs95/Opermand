package io.github.jaeseongs95.opermand.domain.command;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("UNIT")
class CommandNamesAndConcurrencyLimitsTest {

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3653")
    @Test
    @DisplayName("CommandNames enforces null-safe containsKey, containsAllKeys, equals, hashCode, and toString")
    void commandNamesKeyLookupAndValueSemantics() {
        CommandNames first = new CommandNames(List.of(new LinuxPolicyName("git"), new LinuxPolicyName("ls")));
        CommandNames same = new CommandNames(List.of(new LinuxPolicyName("git"), new LinuxPolicyName("ls")));
        CommandNames other = new CommandNames(List.of(new LinuxPolicyName("git")));

        assertThat(first.containsKey(null)).isFalse();
        assertThat(first.containsKey("git")).isTrue();
        assertThat(first.containsAllKeys(List.of("git", "ls"))).isTrue();
        assertThat(first.containsAllKeys(List.of("git", "rm"))).isFalse();
        assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(first).isNotEqualTo(other);
        Object notCommandNames = new Object();
        assertThat(first.equals(notCommandNames)).isFalse();
        assertThat(first.toString()).startsWith("CommandNames[names=").contains("git");
    }

    @VeridgerCase("SSH_PORTAL-TC-UNIT-3654")
    @Test
    @DisplayName("ConcurrencyLimits withoutTargetQueueCapacity removes existing override and returns self when absent")
    void concurrencyLimitsWithoutTargetQueueCapacity() {
        TargetId alpha = new TargetId("alpha");
        TargetId beta = new TargetId("beta");
        ConcurrencyLimits base = ConcurrencyLimits.defaults();

        assertThat(base.withoutTargetQueueCapacity(alpha)).isSameAs(base);

        ConcurrencyLimits overridden = base
            .withTargetQueueCapacity(alpha, new Capacity(12))
            .withTargetQueueCapacity(beta, new Capacity(24));
        assertThat(overridden.queueCapacityOf(alpha)).isEqualTo(new Capacity(12));

        ConcurrencyLimits cleared = overridden.withoutTargetQueueCapacity(alpha);
        assertThat(cleared.queueCapacityOf(alpha)).isEqualTo(base.targetQueueCapacity());
        assertThat(cleared.queueCapacityOf(beta)).isEqualTo(new Capacity(24));
    }
}
