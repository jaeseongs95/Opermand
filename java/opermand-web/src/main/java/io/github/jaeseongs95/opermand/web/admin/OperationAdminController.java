package io.github.jaeseongs95.opermand.web.admin;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.event.WaitResult;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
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
import io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.SourceInput;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.web.error.AdminApiErrorCode;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Admin HTTP operation queue, lookup, observation, batch watch, source inspection, approval, and denial endpoints
 * ({@code GET /api/pending}, {@code GET /api/requests}, {@code GET /api/operations/by-key},
 * {@code POST /api/operations/watch}, {@code GET /api/{id}}, {@code GET /api/{id}?observe=1},
 * {@code GET /api/{id}/source}, {@code POST /api/{id}/approve}, {@code POST /api/{id}/deny}).
 */
@RestController
public class OperationAdminController {

    public static final int MAX_WATCH_BATCH_ITEMS = 64;
    public static final int MAX_WATCH_BATCH_BYTES = 16_384;
    public static final long MAX_WATCH_WAIT_MS = 60_000L;
    public static final int MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL = 8;

    private static final int LIST_LIMIT = 200;
    private static final long ASYNC_TIMEOUT_BUFFER_MS = 5_000L;
    private static final Pattern HEX48 = Pattern.compile("^[a-f0-9]{48}$");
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
    private final ConcurrentHashMap<String, Integer> activeWatchBatches = new ConcurrentHashMap<>();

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
    public DeferredResult<Envelope<OperationData>> observeByKey(HttpServletRequest request, Authentication authentication) {
        helper.validateAllowedSingleParams(request, Set.of("operationKey", "waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        String key = request.getParameter("operationKey");
        if (key == null || !AdminRequestHelper.OPERATION_KEY_PATTERN.matcher(key).matches()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        long waitMs = helper.parseWaitMs(request.getParameter("waitMs"), OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        Operation found = journal.findByRequestKey(new RequestKey(key))
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        requireDeviceObservable(found, authentication);
        return observeAndReverifyAsync(found.id(), waitMs, request, authentication);
    }

    @PostMapping("/api/operations/watch")
    public DeferredResult<ResponseEntity<Envelope<WatchBatchResponse>>> watchBatch(
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        helper.requireContentTypeAndEncoding(request, "application/json", false, AdminApiErrorCode.JSON_REQUIRED.wireCode());
        JsonNode root = helper.readJsonObject(
            request,
            MAX_WATCH_BATCH_BYTES,
            OperationErrorCode.OPERATION_TOO_LARGE.name(),
            OperationErrorCode.INVALID_OPERATION_OBSERVER.name()
        );
        helper.requireExactOrAllowedKeys(
            root,
            Set.of("items"),
            Set.of("waitMs"),
            OperationErrorCode.INVALID_OPERATION_OBSERVER.name()
        );
        WatchBatchRequest body = parseWatchBatchRequest(root);
        List<NormalizedWatchItem> normalized = validateWatchBatch(body);
        long waitMs = body.waitMs() == null ? 0L : body.waitMs();
        if (waitMs < 0L || waitMs > MAX_WATCH_WAIT_MS) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }

        String principalKey = principalWatchKey(authentication);
        if (!tryAcquirePrincipalSlot(principalKey)) {
            throw new RequestRefusedException(OperationErrorCode.OPERATION_OBSERVER_CAPACITY);
        }
        AtomicBoolean released = new AtomicBoolean(false);
        Runnable releaseSlot = () -> {
            if (released.compareAndSet(false, true)) {
                releasePrincipalSlot(principalKey);
            }
        };

        boolean handedOff = false;
        try {
            BatchEvaluation initial = evaluateWatchBatch(normalized, authentication);
            if (waitMs == 0L || initial.anyChanged() || initial.waitMap().isEmpty()) {
                DeferredResult<ResponseEntity<Envelope<WatchBatchResponse>>> immediate = new DeferredResult<>();
                immediate.setResult(noStoreWatchResponse(initial.results(), false));
                return immediate;
            }

            DeferredResult<ResponseEntity<Envelope<WatchBatchResponse>>> deferred =
                registerWatchDeferred(request, authentication, normalized, waitMs, initial, releaseSlot);
            handedOff = true;
            return deferred;
        } finally {
            if (!handedOff) {
                releaseSlot.run();
            }
        }
    }

    private DeferredResult<ResponseEntity<Envelope<WatchBatchResponse>>> registerWatchDeferred(
        HttpServletRequest request,
        Authentication authentication,
        List<NormalizedWatchItem> normalized,
        long waitMs,
        BatchEvaluation initial,
        Runnable releaseSlot
    ) {
        CancelSource cancel = new CancelSource();
        DeferredResult<ResponseEntity<Envelope<WatchBatchResponse>>> deferred =
            new DeferredResult<>(waitMs + ASYNC_TIMEOUT_BUFFER_MS);
        deferred.onTimeout(() -> {
            cancel.cancel();
            releaseSlot.run();
        });
        deferred.onError(_ -> {
            cancel.cancel();
            releaseSlot.run();
        });
        deferred.onCompletion(() -> {
            cancel.cancel();
            releaseSlot.run();
        });

        var pending = operationsService.awaitAny(initial.waitMap(), Duration.ofMillis(waitMs), cancel);
        // Re-check once immediately after waiter registration so updates committed between initial read and awaitAny are never missed.
        BatchEvaluation recheck = evaluateWatchBatch(normalized, authentication);
        if (recheck.anyChanged()) {
            cancel.cancel();
            deferred.setResult(noStoreWatchResponse(recheck.results(), false));
            releaseSlot.run();
            return deferred;
        }

        pending.whenComplete((waitResult, failure) -> {
            try {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : failure;
                    if (cause instanceof RequestRefusedException refused
                        && refused.code() == OperationErrorCode.OPERATION_OBSERVER_ABORTED
                        && deferred.isSetOrExpired()) {
                        return;
                    }
                    if (cause instanceof PortalException portalEx) {
                        deferred.setErrorResult(portalEx);
                    } else {
                        deferred.setErrorResult(new AdminApiException(
                            HttpStatus.CONFLICT,
                            AdminApiErrorCode.OPERATION_OBSERVATION_FAILED.wireCode(),
                            cause
                        ));
                    }
                    return;
                }
                helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
                BatchEvaluation after = evaluateWatchBatch(normalized, authentication);
                boolean timedOut = waitResult instanceof WaitResult.TimedOut && !after.anyChanged();
                deferred.setResult(noStoreWatchResponse(after.results(), timedOut));
            } catch (RuntimeException ex) {
                deferred.setErrorResult(ex);
            } finally {
                releaseSlot.run();
            }
        });
        return deferred;
    }

    @GetMapping(path = "/api/{id:[a-f0-9]{48}}", params = "observe")
    public DeferredResult<Envelope<OperationData>> observeById(
        @PathVariable("id") String id,
        HttpServletRequest request,
        Authentication authentication
    ) {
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
        return observeAndReverifyAsync(opId, waitMs, request, authentication);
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

    @PostMapping("/api/{id:[a-f0-9]{48}}/approve")
    public ResponseEntity<AdminOperationView> approve(
        @PathVariable("id") String id,
        HttpServletRequest request,
        Authentication authentication
    ) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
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
    public AdminOperationView deny(@PathVariable("id") String id, HttpServletRequest request) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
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
     * Metadata-only completion observation ({@code observe=1}, {@code /api/operations/by-key},
     * {@code POST /api/operations/watch}) lets an active owner-issued device token watch its own
     * operations plus owner, static MCP ({@code mcp:*}), and OAuth 2.1 MCP ({@code oauth:*})
     * operations by 192-bit ID or exact {@code operationKey}. Full operation payloads
     * ({@code GET /api/{id}}) and other devices' operations stay strictly isolated.
     */
    private void requireDeviceObservable(Operation operation, Authentication authentication) {
        if (isDeviceUnobservable(operation, authentication)) {
            throw new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND);
        }
    }

    private boolean isDeviceUnobservable(Operation operation, Authentication authentication) {
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        if (deviceOwner == null || deviceOwner.equals(operation.owner())) {
            return false;
        }
        String opOwner = operation.owner().value();
        return !"owner".equals(opOwner)
            && !opOwner.startsWith("mcp:")
            && !opOwner.startsWith(OAuthOwnerIdFormat.PREFIX);
    }

    private DeferredResult<Envelope<OperationData>> observeAndReverifyAsync(
        OperationId id,
        long waitMs,
        HttpServletRequest request,
        Authentication authentication
    ) {
        CancelSource cancel = new CancelSource();
        DeferredResult<Envelope<OperationData>> deferred = new DeferredResult<>(waitMs + ASYNC_TIMEOUT_BUFFER_MS);
        deferred.onTimeout(cancel::cancel);
        deferred.onError(_ -> cancel.cancel());
        deferred.onCompletion(cancel::cancel);

        operationsService.observe(id, Duration.ofMillis(waitMs), cancel).whenComplete((obs, failure) -> {
            if (failure != null) {
                Throwable cause = failure instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : failure;
                if (cause instanceof PortalException portalEx) {
                    deferred.setErrorResult(portalEx);
                } else {
                    deferred.setErrorResult(new AdminApiException(
                        HttpStatus.CONFLICT,
                        AdminApiErrorCode.OPERATION_OBSERVATION_FAILED.wireCode(),
                        cause
                    ));
                }
                return;
            }
            try {
                if (waitMs > 0) {
                    helper.reverifyPrincipal(request, authentication, AdminApiErrorCode.OWNER_REAUTH_REQUIRED.wireCode());
                }
                deferred.setResult(Envelope.success(presenter.presentOperation(obs.operation(), obs.waitTimedOut(), null)));
            } catch (RuntimeException ex) {
                deferred.setErrorResult(ex);
            }
        });
        return deferred;
    }

    private WatchBatchRequest parseWatchBatchRequest(JsonNode root) {
        JsonNode itemsNode = root.get("items");
        if (itemsNode == null || !itemsNode.isArray()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        Long waitMs = null;
        JsonNode waitNode = root.get("waitMs");
        if (waitNode != null && !waitNode.isNull()) {
            waitMs = AdminRequestHelper.exactLong(waitNode)
                .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name()));
        }
        List<WatchBatchItem> items = new ArrayList<>(itemsNode.size());
        for (JsonNode entry : itemsNode) {
            if (entry == null || !entry.isObject()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
            }
            helper.requireExactOrAllowedKeys(
                entry,
                Set.of(),
                Set.of("id", "operationKey", "afterVersion"),
                OperationErrorCode.INVALID_OPERATION_OBSERVER.name()
            );
            String id = optionalWatchString(entry.get("id"));
            String opKey = optionalWatchString(entry.get("operationKey"));
            Long afterVersion = null;
            JsonNode versionNode = entry.get("afterVersion");
            if (versionNode != null && !versionNode.isNull()) {
                afterVersion = AdminRequestHelper.exactLong(versionNode)
                    .orElseThrow(() -> new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name()));
            }
            items.add(new WatchBatchItem(id, opKey, afterVersion));
        }
        return new WatchBatchRequest(items, waitMs);
    }

    private static String optionalWatchString(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        return node.asString();
    }

    private List<NormalizedWatchItem> validateWatchBatch(WatchBatchRequest body) {
        if (body == null || body.items() == null || body.items().isEmpty() || body.items().size() > MAX_WATCH_BATCH_ITEMS) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
        }
        List<NormalizedWatchItem> normalized = new ArrayList<>(body.items().size());
        for (WatchBatchItem item : body.items()) {
            if (item == null) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
            }
            boolean hasId = item.id() != null && !item.id().isBlank();
            boolean hasKey = item.operationKey() != null && !item.operationKey().isBlank();
            if (hasId == hasKey) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
            }
            OperationId opId = null;
            RequestKey opKey = null;
            if (hasId) {
                if (!HEX48.matcher(item.id()).matches()) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
                }
                opId = new OperationId(item.id());
            } else {
                if (!AdminRequestHelper.OPERATION_KEY_PATTERN.matcher(item.operationKey()).matches()) {
                    throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
                }
                opKey = new RequestKey(item.operationKey());
            }
            long afterVersion = item.afterVersion() == null ? 0L : item.afterVersion();
            if (afterVersion < 0L) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, OperationErrorCode.INVALID_OPERATION_OBSERVER.name());
            }
            normalized.add(new NormalizedWatchItem(opId, opKey, afterVersion));
        }
        return normalized;
    }

    private BatchEvaluation evaluateWatchBatch(List<NormalizedWatchItem> items, Authentication authentication) {
        List<WatchItemResult> results = new ArrayList<>(items.size());
        Map<OperationId, Long> waitMap = new LinkedHashMap<>();
        boolean anyChanged = false;

        for (NormalizedWatchItem item : items) {
            Optional<Operation> foundOpt = item.id() != null
                ? journal.find(item.id())
                : journal.findByRequestKey(item.operationKey());
            if (foundOpt.isEmpty() || isDeviceUnobservable(foundOpt.orElseThrow(), authentication)) {
                results.add(new WatchItemResult(
                    item.id() != null ? item.id().value() : null,
                    item.operationKey() != null ? item.operationKey().value() : null,
                    "NOT_FOUND",
                    null,
                    null
                ));
                continue;
            }
            Operation op = foundOpt.orElseThrow();
            boolean terminal = op.state().isTerminal();
            if (!terminal && !operationsService.isTargetRevisionCurrent(op)) {
                results.add(new WatchItemResult(
                    op.id().value(),
                    op.requestKey().value(),
                    RequestErrorCode.TARGET_REVISION_CONFLICT.name(),
                    op.version(),
                    null
                ));
                continue;
            }
            if (op.version() > item.afterVersion() || (terminal && item.afterVersion() == 0L)) {
                anyChanged = true;
                results.add(new WatchItemResult(
                    op.id().value(),
                    op.requestKey().value(),
                    "CHANGED",
                    op.version(),
                    presenter.presentOperation(op, false, null)
                ));
            } else {
                results.add(new WatchItemResult(
                    op.id().value(),
                    op.requestKey().value(),
                    "UNCHANGED",
                    op.version(),
                    null
                ));
                if (!terminal) {
                    waitMap.merge(op.id(), op.version(), Math::min);
                }
            }
        }
        return new BatchEvaluation(List.copyOf(results), Map.copyOf(waitMap), anyChanged);
    }

    private static ResponseEntity<Envelope<WatchBatchResponse>> noStoreWatchResponse(List<WatchItemResult> items, boolean timedOut) {
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(Envelope.success(new WatchBatchResponse(items, timedOut)));
    }

    private String principalWatchKey(Authentication authentication) {
        OwnerId deviceOwner = helper.deviceOwnerOrNull(authentication);
        if (deviceOwner != null) {
            return deviceOwner.value();
        }
        return authentication != null && authentication.getName() != null ? "owner:" + authentication.getName() : "owner:anonymous";
    }

    boolean tryAcquirePrincipalSlot(String principalKey) {
        boolean[] acquired = {false};
        activeWatchBatches.compute(principalKey, (ignored, current) -> {
            int count = current == null ? 0 : current;
            if (count >= MAX_CONCURRENT_WATCH_BATCHES_PER_PRINCIPAL) {
                return current;
            }
            acquired[0] = true;
            return count + 1;
        });
        return acquired[0];
    }

    void releasePrincipalSlot(String principalKey) {
        activeWatchBatches.computeIfPresent(principalKey, (ignored, current) -> current <= 1 ? null : current - 1);
    }

    int activePrincipalWatchCount(String principalKey) {
        return activeWatchBatches.getOrDefault(principalKey, 0);
    }

    int trackedWatchPrincipalCount() {
        return activeWatchBatches.size();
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

    private record NormalizedWatchItem(OperationId id, RequestKey operationKey, long afterVersion) {
    }

    private record BatchEvaluation(List<WatchItemResult> results, Map<OperationId, Long> waitMap, boolean anyChanged) {
    }

    public record WatchBatchRequest(List<WatchBatchItem> items, Long waitMs) {
    }

    public record WatchBatchItem(String id, String operationKey, Long afterVersion) {
    }

    public record WatchItemResult(String id, String operationKey, String status, Long version, OperationData operation) {
    }

    public record WatchBatchResponse(List<WatchItemResult> items, boolean timedOut) {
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
