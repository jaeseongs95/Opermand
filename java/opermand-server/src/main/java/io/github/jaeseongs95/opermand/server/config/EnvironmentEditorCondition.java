package io.github.jaeseongs95.opermand.server.config;

import org.jspecify.annotations.NonNull;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Activates {@link EnvironmentEditorConfiguration} unless {@code opermand.env.enabled=false},
 * whenever either an explicit {@code opermand.env.file} or a writable {@code BRIDGE_DATA_DIR}
 * ({@code bridge.data.dir}) is configured.
 */
final class EnvironmentEditorCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, @NonNull AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        if (!RuntimeEnvOverrideLoader.isEnabled(env)) {
            return false;
        }
        return RuntimeEnvOverrideLoader.hasExplicitEnvFile(env)
            || RuntimeEnvOverrideLoader.resolveDataDir(env) != null;
    }
}
