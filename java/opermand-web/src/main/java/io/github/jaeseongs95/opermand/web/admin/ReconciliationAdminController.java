package io.github.jaeseongs95.opermand.web.admin;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliation;
import io.github.jaeseongs95.opermand.app.operation.ReconcileOutcome;
import io.github.jaeseongs95.opermand.app.operation.ReconciliationBacklog;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.operation.CompletionEvidence;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.ReconciliationEvidence;
import io.github.jaeseongs95.opermand.domain.operation.Settlement;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;
import io.github.jaeseongs95.opermand.web.presentation.ReconciliationOutcomeWire;

/**
 * {@code GET /api/operations/reconciliation} and {@code POST /api/operations/{id}/reconcile}
 *.
 */
@RestController
public class ReconciliationAdminController {

    private static final int MAX_RECONCILE_BODY_BYTES = 8192;
    private static final int MAX_LIST_LIMIT = 200;

    private final OwnerReconciliation reconciliation;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;
    private final Clock clock;

    public ReconciliationAdminController(OwnerReconciliation reconciliation, OperationViewPresenter presenter, AdminRequestHelper helper, Clock clock) {
        this.reconciliation = Objects.requireNonNull(reconciliation, "reconciliation");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @GetMapping("/api/operations/reconciliation")
    public ReconciliationListResponse listUnknown(HttpServletRequest request) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        ReconciliationBacklog backlog = reconciliation.backlog();
        List<Operation> awaiting = reconciliation.awaiting(new TargetFilter.AnyTarget(), MAX_LIST_LIMIT);
        List<UnknownOperationSummary> summaries = awaiting.stream()
            .map(op -> new UnknownOperationSummary(
                op.id().value(),
                op.kind().wire(),
                op.targetId().value(),
                op.settlement() instanceof Settlement.Settled s ? s.finishedAt().toEpochMilli() : null,
                "owner_reconciliation_required"
            ))
            .toList();
        return new ReconciliationListResponse(
            backlog.waiting(),
            backlog.limit(),
            backlog.refusesNewWork(),
            summaries
        );
    }

    @PostMapping("/api/operations/{id:[a-f0-9]{48}}/reconcile")
    public AdminOperationView reconcile(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode body = helper.readJsonObject(
            request,
            MAX_RECONCILE_BODY_BYTES,
            OperationErrorCode.OPERATION_TOO_LARGE.name(),
            AdminApiErrorCode.INVALID_JSON.wireCode()
        );
        helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
        helper.requireExactOrAllowedKeys(body, Set.of("outcome"), Set.of(), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        JsonNode outcomeNode = body.get("outcome");
        if (outcomeNode == null || !outcomeNode.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        ReconciliationOutcomeWire outcome = ReconciliationOutcomeWire.fromWire(outcomeNode.asString())
            .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name()));
        ReconciliationEvidence evidence = switch (outcome) {
            case COMPLETED -> new ReconciliationEvidence.Completed(new CompletionEvidence.OwnerConfirmed(clock.instant()));
            case FAILED -> new ReconciliationEvidence.Failed();
            case NEVER_RAN -> new ReconciliationEvidence.NeverRan();
        };
        ReconcileOutcome result = reconciliation.reconcile(new OperationId(id), evidence);
        return switch (result) {
            case ReconcileOutcome.Reconciled ok -> presenter.presentAdminOperationView(ok.operation(), false, null);
            case ReconcileOutcome.NotFound ignored -> throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
            case ReconcileOutcome.NotWaiting ignored -> throw new RequestRefusedException(OperationErrorCode.INVALID_OPERATION_TRANSITION);
            case ReconcileOutcome.Conflicted ignored -> throw new RequestRefusedException(OperationErrorCode.OPERATION_VERSION_CONFLICT);
        };
    }

    public record UnknownOperationSummary(
        String id,
        String kind,
        String target,
        Long finishedAt,
        String recovery
    ) {
    }

    public record ReconciliationListResponse(
        int unknownCount,
        int budget,
        boolean saturated,
        List<UnknownOperationSummary> operations
    ) {
    }
}
