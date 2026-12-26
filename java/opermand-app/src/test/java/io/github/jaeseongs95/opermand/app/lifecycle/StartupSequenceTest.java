package io.github.jaeseongs95.opermand.app.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.annotation.Order;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The start-up steps run in the order they declare, not in the order their beans were registered.
 */
@VeridgerKind("INT")
class StartupSequenceTest {

    private final List<String> ran = new ArrayList<>();

    @VeridgerCase("SSH_PORTAL-TC-INT-0523")
    @Test
    @DisplayName("the steps run by their @Order whatever the order of their registration, and a step that fails stops the ones after it")
    void stepsRunByTheirDeclaredOrder() {
        ran.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean("ran", List.class, () -> ran);
            context.registerBean("last", Last.class);
            context.registerBean("first", First.class);
            context.registerBean("middle", Middle.class);
            context.registerBean(StartupSequence.class);
            context.refresh();
        }
        assertThat(ran).containsExactly("first", "middle", "last");

        ran.clear();
        try (AnnotationConfigApplicationContext failing = new AnnotationConfigApplicationContext()) {
            failing.registerBean("ran", List.class, () -> ran);
            failing.registerBean("last", Last.class);
            failing.registerBean("broken", Broken.class);
            failing.registerBean(StartupSequence.class);
            assertThatThrownBy(failing::refresh).hasMessageContaining("the step failed");
        }
        assertThat(ran).as("the step after the broken one did not run").containsExactly("broken");
    }

    @Order(100)
    static final class First implements StartupStep {
        private final List<String> ran;

        First(List<String> ran) {
            this.ran = ran;
        }

        @Override
        public void run() {
            ran.add("first");
        }
    }

    @Order(200)
    static final class Middle implements StartupStep {
        private final List<String> ran;

        Middle(List<String> ran) {
            this.ran = ran;
        }

        @Override
        public void run() {
            ran.add("middle");
        }
    }

    @Order(300)
    static final class Last implements StartupStep {
        private final List<String> ran;

        Last(List<String> ran) {
            this.ran = ran;
        }

        @Override
        public void run() {
            ran.add("last");
        }
    }

    @Order(50)
    static final class Broken implements StartupStep {
        private final List<String> ran;

        Broken(List<String> ran) {
            this.ran = ran;
        }

        @Override
        public void run() {
            ran.add("broken");
            throw new IllegalStateException("the step failed");
        }
    }
}
