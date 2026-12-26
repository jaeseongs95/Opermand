package io.github.jaeseongs95.opermand.server.assembly;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.Order;

import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
class AppAssemblyWiringTest {

    @VeridgerCase("SSH_PORTAL-TC-INT-1015")
    @Test
    @DisplayName("the protection of the stores comes before the stores are reconciled, and both before the journal is recovered and the dispatcher opened")
    void theRealStepsDeclareTheirPlaces() {
        assertThat(StartupStep.PROTECTION).isLessThan(StartupStep.STORAGE);
        assertThat(StartupStep.STORAGE).isLessThan(StartupStep.JOURNAL);
        assertThat(orderOfFactory(CoreAppAssembly.class, "startupProtection")).isEqualTo(StartupStep.PROTECTION);
        assertThat(orderOfFactory(CoreAppAssembly.class, "capacityService")).isEqualTo(StartupStep.CAPACITY);
        assertThat(orderOfFactory(ExecutionAppAssembly.class, "startupRecovery")).isEqualTo(StartupStep.JOURNAL);
        assertThat(orderOfFactory(OAuthAppAssembly.class, "oAuthKeyBootstrapService")).isEqualTo(StartupStep.OAUTH);
    }

    private static int orderOfFactory(Class<?> config, String methodName) {
        Method factory = Arrays.stream(config.getDeclaredMethods())
            .filter(m -> m.getName().equals(methodName))
            .findFirst()
            .orElseThrow();
        Order order = factory.getAnnotation(Order.class);
        assertThat(order).as("@Order on %s.%s", config.getSimpleName(), methodName).isNotNull();
        return order.value();
    }
}
