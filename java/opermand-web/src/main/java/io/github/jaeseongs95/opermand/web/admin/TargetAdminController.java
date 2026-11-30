package io.github.jaeseongs95.opermand.web.admin;

import java.util.Objects;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.domain.contract.TargetsData;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * {@code GET /api/targets} ({@code auth30: owner-or-device}, strictly read-only).
 */
@RestController
public class TargetAdminController {

    private final OperationViewPresenter presenter;

    public TargetAdminController(OperationViewPresenter presenter) {
        this.presenter = Objects.requireNonNull(presenter, "presenter");
    }

    @GetMapping("/api/targets")
    public TargetsData listTargets() {
        return presenter.presentTargets();
    }
}
