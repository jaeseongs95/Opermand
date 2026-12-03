package io.github.jaeseongs95.opermand.web.admin;

import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.operation.Observation;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassifier;
import io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier;
import io.github.jaeseongs95.opermand.domain.contract.Envelope;
import io.github.jaeseongs95.opermand.domain.contract.OperationData;
import io.github.jaeseongs95.opermand.domain.error.OperationErrorCode;
import io.github.jaeseongs95.opermand.domain.error.PortalException;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Admin HTTP operation queue, lookup, observation, source inspection, approval, and denial endpoints
 * ({@code GET /api/pending}, {@code GET /api/requests}, {@code GET /api/operations/by-key},
 * {@code GET /api/{id}}, {@code GET /api/{id}?observe=1}, {@code GET /api/{id}/source},
 * {@code POST /api/{id}/approve}, {@code POST /api/{id}/deny}).
 */
@RestController
public class OperationAdminController {

    private static final int LIST_LIMIT = 200;
    private static final String PREFER_HEADER = "Prefer";
    private static final String PREFERENCE_APPLIED_HEADER = "Preference-Applied";
    private static final String RESPOND_ASYNC = "respond-async";

    private final OperationQueueView queueView;
    private final OperationJournal journal;
    private final OperationsService operationsService;
    private final OperationIntake intake;
    private final SourcePlanRegistry sourcePlans;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;
    private final CommandClassifier commandClassifier;

    public OperationAdminController(
        OperationQueueView queueView,
        OperationJournal journal,
        OperationsService operationsService,
        OperationIntake intake,
        SourcePlanRegistry sourcePlans,
        OperationViewPresenter presenter,
        AdminRequestHelper helper
    ) {
        this(queueView, journal, operationsService, intake, sourcePlans, presenter, helper, new VendorCommandClassifier());
    }

    @Autowired
    public OperationAdminController(
        OperationQueueView queueView,
        OperationJournal journal,
        OperationsService operationsService,
        OperationIntake intake,
        SourcePlanRegistry sourcePlans,
        OperationViewPresenter presenter,
        AdminRequestHelper helper,
        CommandClassifier commandClassifier
    ) {
        this.queueView = Objects.requireNonNull(queueView, "queueView");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.operationsService = Objects.requireNonNull(operationsService, "operationsService");
        this.intake = Objects.requireNonNull(intake, "intake");
        this.sourcePlans = Objects.requireNonNull(sourcePlans, "sourcePlans");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
        this.commandClassifier = Objects.requireNonNull(commandClassifier, "commandClassifier");
    }

    @GetMapping("/api/pending")
    public List<AdminOperationView> listPending(HttpServletRequest request) {
        TargetFilter filter = parseTargetFilter(request);
        return queueView.inStates(Set.of(OperationState.PENDING), filter, LIST_LIMIT).stream()
            .map(op -> presenter.presentAdminOperationView(op, false, null))
            .toList();
    }

    @GetMapping("/api/requests")
    public List<AdminOperationView> listRequests(HttpServletRequest request) {
        TargetFilter filter = parseTargetFilter(request);
        return queueView.inStates(EnumSet.allOf(OperationState.class), filter, LIST_LIMIT).stream()
            .map(op -> presenter.presentAdminOperationView(op, false, null))
            .toList();
    }

    @GetMapping("/api/operations/by-key")
    public Envelope<OperationData> observeByKey(HttpServletRequest request, Authentication authentication) {
        helper.validateAllowedSingleParams(request, Set.of("operationKey", "waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        String key = request.getParameter("operationKey");
        if (key == null || !AdminRequestHelper.OPERATION_KEY_PATTERN.matcher(key).matches()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        long waitMs = helper.parseWaitMs(request.getParameter("waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        Operation found = journal.findByRequestKey(new RequestKey(key))
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        requireDeviceObservable(found, authentication);
        return observeAndReverify(found.id(), waitMs, request, authentication);
    }

    @GetMapping(path = "/api/{id:[a-f0-9]{48}}", params = "observe")
    public Envelope<OperationData> observeById(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.validateAllowedSingleParams(request, Set.of("observe", "waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        if (!"1".equals(request.getParameter("observe"))) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        long waitMs = helper.parseWaitMs(request.getParameter("waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        OperationId opId = new OperationId(id);
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        if (deviceOwner != null) {
            Operation found = journal.find(opId)
                .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
            requireDeviceObservable(found, authentication);
        }
        return observeAndReverify(opId, waitMs, request, authentication);
    }

    @GetMapping(path = "/api/{id:[a-f0-9]{48}}", params = "!observe")
    public AdminOperationView getOperation(@PathVariable("id") String id, HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        Operation found = journal.find(new OperationId(id))
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        requireDeviceOwnership(found, authentication);
        return presenter.presentAdminOperationView(found, false, null);
    }

    @GetMapping("/api/{id:[a-f0-9]{48}}/source")
    public SourceInspectionResponse inspectSource(@PathVariable("id") String id) {
        Operation found = journal.find(new OperationId(id))
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        if (!(found.input() instanceof SourceInput src)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        String text = sourcePlans.peek(found.id()).map(SourceText::value).orElse(null);
        return new SourceInspectionResponse(
            found.id().value(),
            src.launcher().value(),
            src.argvJson().value(),
            src.cwd().value(),
            src.sourceSha256().hex(),
            src.sourceBytes(),
            src.elevation().name().toLowerCase(Locale.ROOT),
            text != null,
            text
        );
    }

    public ResponseEntity<AdminOperationView> approve(String id, HttpServletRequest request) {
        return approve(id, request, SecurityContextHolder.getContext().getAuthentication());
    }

    @PostMapping("/api/{id:[a-f0-9]{48}}/approve")
    public ResponseEntity<AdminOperationView> approve(
        @PathVariable("id") String id,
        HttpServletRequest request,
        Authentication authentication
    ) {
        OperationId opId = new OperationId(id);
        journal.find(opId).ifPresent(op -> helper.requireStepUpIfHighRisk(request, authentication, op, commandClassifier));
        Operation queued = intake.approve(opId);
        if (wantsRespondAsync(request)) {
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header(PREFERENCE_APPLIED_HEADER, RESPOND_ASYNC)
                .body(presenter.presentAdminOperationView(queued, false, null));
        }
        Operation current = journal.find(opId).orElse(queued);
        return ResponseEntity.ok(presenter.presentAdminOperationView(current, false, null));
    }

    @PostMapping("/api/{id:[a-f0-9]{48}}/deny")
    public AdminOperationView deny(@PathVariable("id") String id) {
        Operation denied = intake.deny(new OperationId(id));
        return presenter.presentAdminOperationView(denied, false, null);
    }

    private void requireDeviceOwnership(Operation operation, Authentication authentication) {
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        if (deviceOwner != null && !deviceOwner.equals(operation.owner())) {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
        }
    }

    /**
     * Metadata-only completion observation ({@code observe=1}, {@code /api/operations/by-key}) permits an active
     * owner-issued device token to watch its own operations as well as owner/MCP-submitted operations by 192-bit ID
     * or exact {@code operationKey}, while keeping other devices' operations strictly isolated.
     */
    private void requireDeviceObservable(Operation operation, Authentication authentication) {
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        if (deviceOwner == null || deviceOwner.equals(operation.owner())) {
            return;
        }
        String opOwner = operation.owner().value();
        if ("owner".equals(opOwner) || opOwner.startsWith("mcp:")) {
            return;
        }
        throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
    }

    private Envelope<OperationData> observeAndReverify(OperationId id, long waitMs, HttpServletRequest request, Authentication authentication) {
        Observation obs;
        try {
            obs = operationsService.observe(id, Duration.ofMillis(waitMs), new CancelSource())
                .toCompletableFuture()
                .join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof PortalException portalEx) {
                throw portalEx;
            }
            throw new AdminApiException(HttpStatus.CONFLICT, "OPERATION_OBSERVATION_FAILED");
        }
        if (waitMs > 0) {
            helper.reverifyPrincipal(request, authentication, "OWNER_REAUTH_REQUIRED");
        }
        return Envelope.success(presenter.presentOperation(obs.operation(), obs.waitTimedOut(), null));
    }

    private TargetFilter parseTargetFilter(HttpServletRequest request) {
        helper.validateAllowedSingleParams(request, Set.of("target"), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        String rawTarget = request.getParameter("target");
        if (rawTarget == null || rawTarget.isEmpty()) {
            return new TargetFilter.AnyTarget();
        }
        return new TargetFilter.OnlyTarget(helper.requireRegisteredTargetId(rawTarget));
    }

    private static boolean wantsRespondAsync(HttpServletRequest request) {
        String prefer = request.getHeader(PREFER_HEADER);
        if (prefer == null || prefer.isBlank()) {
            return false;
        }
        for (String token : prefer.split(",")) {
            if (RESPOND_ASYNC.equalsIgnoreCase(token.trim())) {
                return true;
            }
        }
        return false;
    }

    public record SourceInspectionResponse(
        String id,
        String launcher,
        String argv,
        String cwd,
        String sourceSha256,
        int sourceBytes,
        String elevation,
        boolean sourceAvailable,
        String source
    ) {
    }
}
