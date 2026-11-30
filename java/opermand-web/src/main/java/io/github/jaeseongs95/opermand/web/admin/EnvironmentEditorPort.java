package io.github.jaeseongs95.opermand.web.admin;

import java.util.List;

/**
 * Optional extension port for {@code GET /api/environment}, {@code POST /api/environment}, and
 * {@code POST /api/environment/restart} (U9). When absent, {@link EnvironmentAdminController} is not registered
 * and requests to {@code /api/environment*} answer 404 ({@code S4-AD-05}).
 */
public interface EnvironmentEditorPort {

    EnvironmentStateView get();

    EnvironmentMutationView save(String rawJsonBody);

    EnvironmentMutationView restart(String rawJsonBody);

    record EnvironmentEntryView(String key, String value, boolean secret, boolean configured, boolean editable) {
    }

    record EnvironmentStateView(boolean editable, String revision, List<EnvironmentEntryView> entries) {
    }

    record EnvironmentMutationView(boolean saved, boolean restartRequested, String revision, String message) {
    }
}
