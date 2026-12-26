package io.github.jaeseongs95.opermand.desktop.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureClassifier;
import io.github.jaeseongs95.opermand.desktop.model.DesktopFailureException;
import io.github.jaeseongs95.opermand.desktop.session.CloseResult;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionCoordinator;
import io.github.jaeseongs95.opermand.desktop.session.DesktopSessionSnapshot;
import io.github.jaeseongs95.opermand.desktop.session.InputReceipt;
import io.github.jaeseongs95.opermand.desktop.session.ObserveResult;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopActions;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopAdminAction;
import io.github.jaeseongs95.opermand.domain.desktop.DesktopInputAction;
import io.github.jaeseongs95.opermand.domain.error.DesktopErrorCode;
import io.github.jaeseongs95.opermand.domain.error.ExecutionAttempt;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.TargetRevision;

/**
 * Runtime handler behind {@code POST /api/desktop/(open|status|observe|input|authenticate|close)}
 * ({@code DesktopAdminPort} contract). Converts {@link DesktopFailureException} into
 * {@link RequestRefusedException} at the portal boundary while keeping structured details safe for UI consumers.
 */
public final class DesktopAdminHandler {

    private final DesktopSessionCoordinator coordinator;
    private final DesktopFailureClassifier classifier;
    private final JsonMapper jsonMapper;

    private record ObserveDetail(
        String frameId,
        int width,
        int height,
        long geometryRevision,
        long nextInputSequence,
        String mimeType,
        String data
    ) {
    }

    private record InputDetail(long sequence, String requestKey, String state) {
    }

    private record InputTarget(
        String sessionId,
        long epoch,
        String frameId,
        long geometryRevision,
        long sequence,
        String requestKey
    ) {
    }

    private record CloseDetail(
        String teardownStatus,
        boolean releaseSent,
        boolean logout,
        int closedForwards,
        int incompleteForwards,
        String cleanupErrorCode,
        String summary
    ) {
    }

    public DesktopAdminHandler(
        DesktopSessionCoordinator coordinator,
        DesktopFailureClassifier classifier,
        JsonMapper jsonMapper
    ) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
    }

    /**
     * Handles a desktop action and translates {@link DesktopFailureException} to {@link RequestRefusedException}
     * for {@code AdminExceptionHandler} RFC 9457 ProblemDetail rendering.
     */
    public DesktopActionOutcome handle(String action, JsonNode payload, String derivedOwnerId) {
        try {
            return handleRaw(action, payload, derivedOwnerId);
        } catch (DesktopFailureException ex) {
            throw ex.toRequestRefusedException();
        }
    }

    /**
     * Handles a desktop action while preserving {@link DesktopFailureException} with its full
     * {@code diagnosticCode} and actionable {@code diagnosticMessage}.
     */
    public DesktopActionOutcome handleRaw(String action, JsonNode payload, String derivedOwnerId) {
        if (action == null || payload == null || !payload.isObject() || derivedOwnerId == null || derivedOwnerId.isBlank()) {
            throw invalidInput();
        }
        if (payload.has("ownerId")) {
            throw invalidInput();
        }
        DesktopAdminAction parsedAction = DesktopAdminAction.fromWire(action).orElseThrow(this::invalidInput);
        return switch (parsedAction) {
            case OPEN -> handleOpen(payload, derivedOwnerId);
            case STATUS -> handleStatus(payload, derivedOwnerId);
            case OBSERVE -> handleObserve(payload, derivedOwnerId);
            case INPUT -> handleInput(payload, derivedOwnerId);
            case AUTHENTICATE -> handleAuthenticate(payload, derivedOwnerId);
            case CLOSE -> handleClose(payload, derivedOwnerId);
        };
    }

    private DesktopActionOutcome handleOpen(JsonNode payload, String ownerId) {
        TargetId targetId = parseTargetId(requireText(payload, "target"));
        TargetRevision revision = parseRevision(requireText(payload, "expectedTargetRevision"));
        String rawOpKey = optionalOperationKey(payload);
        RequestKey operationKey = rawOpKey != null
            ? parseRequestKey(rawOpKey)
            : new RequestKey("admin-open-" + UUID.randomUUID());
        DesktopSessionSnapshot snap = coordinator.open(ownerId, targetId, revision, operationKey);
        return toOutcome(DesktopAdminAction.OPEN, snap, snap.readiness().state().wire());
    }

    private DesktopActionOutcome handleStatus(JsonNode payload, String ownerId) {
        String sessionId = requireText(payload, "sessionId");
        long epoch = requirePositiveLong(payload, "epoch");
        DesktopSessionSnapshot snap = coordinator.status(ownerId, sessionId, epoch);
        return toOutcome(DesktopAdminAction.STATUS, snap, snap.readiness().state().wire());
    }

    private DesktopActionOutcome handleObserve(JsonNode payload, String ownerId) {
        String sessionId = requireText(payload, "sessionId");
        long epoch = requirePositiveLong(payload, "epoch");
        ObserveResult observed = coordinator.observe(ownerId, sessionId, epoch);
        DesktopSessionSnapshot snap = observed.session();
        String detail = jsonMapper.writeValueAsString(new ObserveDetail(
            observed.frameId(),
            observed.width(),
            observed.height(),
            observed.geometryRevision(),
            snap.nextInputSequence(),
            "image/png",
            java.util.Base64.getEncoder().encodeToString(observed.pngBytes())
        ));
        return toOutcome(DesktopAdminAction.OBSERVE, snap, detail);
    }

    private DesktopActionOutcome handleInput(JsonNode payload, String ownerId) {
        InputTarget target = parseInputTarget(payload);
        DesktopActions actions = parseActions(payload.get("actions"));
        DesktopSessionCoordinator.InputOutcome outcome = coordinator.inputWithSnapshot(
            ownerId,
            target.sessionId(),
            target.epoch(),
            target.frameId(),
            target.geometryRevision(),
            target.sequence(),
            target.requestKey(),
            actions
        );
        InputReceipt receipt = outcome.receipt();
        DesktopSessionSnapshot snap = outcome.session();
        String detail = jsonMapper.writeValueAsString(new InputDetail(receipt.sequence(), receipt.requestKey(), receipt.state()));
        return toOutcome(DesktopAdminAction.INPUT, snap, detail);
    }

    private DesktopActionOutcome handleAuthenticate(JsonNode payload, String ownerId) {
        InputTarget target = parseInputTarget(payload);
        String authAction = requireText(payload, "action");
        JsonNode confirmedNode = payload.get("confirmed");
        if (confirmedNode == null || !confirmedNode.isBoolean()) {
            throw invalidInput();
        }
        boolean confirmed = confirmedNode.booleanValue();
        char[] valueChars = null;
        if (payload.has("value") && !payload.get("value").isNull()) {
            if (!payload.get("value").isString()) {
                throw invalidInput();
            }
            valueChars = payload.get("value").asString().toCharArray();
        }
        DesktopSessionCoordinator.InputOutcome outcome;
        try {
            outcome = coordinator.authenticateWithSnapshot(
                ownerId,
                target.sessionId(),
                target.epoch(),
                target.frameId(),
                target.geometryRevision(),
                target.sequence(),
                target.requestKey(),
                authAction,
                confirmed,
                valueChars
            );
        } finally {
            if (valueChars != null) {
                java.util.Arrays.fill(valueChars, '\0');
            }
        }
        InputReceipt receipt = outcome.receipt();
        DesktopSessionSnapshot snap = outcome.session();
        String detail = jsonMapper.writeValueAsString(new InputDetail(receipt.sequence(), receipt.requestKey(), receipt.state()));
        return toOutcome(DesktopAdminAction.AUTHENTICATE, snap, detail);
    }

    private InputTarget parseInputTarget(JsonNode payload) {
        return new InputTarget(
            requireText(payload, "sessionId"),
            requirePositiveLong(payload, "epoch"),
            requireText(payload, "frameId"),
            requirePositiveLong(payload, "geometryRevision"),
            requirePositiveLong(payload, "sequence"),
            requireText(payload, "requestKey")
        );
    }

    private DesktopActionOutcome handleClose(JsonNode payload, String ownerId) {
        String sessionId = requireText(payload, "sessionId");
        long epoch = requirePositiveLong(payload, "epoch");
        CloseResult closed = coordinator.close(ownerId, sessionId, epoch);
        String detail = jsonMapper.writeValueAsString(new CloseDetail(
            closed.teardown().status().wire(),
            closed.teardown().releaseSent(),
            closed.teardown().logout(),
            closed.teardown().closedForwards(),
            closed.teardown().incompleteForwards(),
            closed.teardown().cleanupErrorCode(),
            closed.teardown().detail()
        ));
        return toOutcome(DesktopAdminAction.CLOSE, closed.session(), detail);
    }

    private DesktopActions parseActions(JsonNode actionsNode) {
        if (actionsNode == null || !actionsNode.isArray() || actionsNode.isEmpty()) {
            throw invalidInput();
        }
        List<DesktopAction> parsed = new ArrayList<>(actionsNode.size());
        for (JsonNode node : actionsNode) {
            if (!node.isObject()) {
                throw invalidInput();
            }
            DesktopInputAction actionType = DesktopInputAction.fromWire(requireText(node, "type"))
                .orElseThrow(this::invalidInput);
            try {
                switch (actionType) {
                    case KEY -> {
                        int keysym = requireInt(node, "keysym");
                        JsonNode downNode = node.get("down");
                        if (downNode == null || !downNode.isBoolean()) {
                            throw invalidInput();
                        }
                        parsed.add(new DesktopAction.KeyAction(keysym, downNode.booleanValue()));
                    }
                    case POINTER -> {
                        int x = requireInt(node, "x");
                        int y = requireInt(node, "y");
                        int buttons = requireInt(node, "buttons");
                        parsed.add(new DesktopAction.PointerAction(x, y, buttons));
                    }
                    case TEXT -> {
                        String text = requireText(node, "text");
                        parsed.add(new DesktopAction.TextAction(text));
                    }
                }
            } catch (IllegalArgumentException ex) {
                throw new DesktopFailureException(
                    classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                    ex
                );
            }
        }
        try {
            return new DesktopActions(parsed);
        } catch (IllegalArgumentException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
    }

    private DesktopActionOutcome toOutcome(DesktopAdminAction action, DesktopSessionSnapshot snap, String detail) {
        return new DesktopActionOutcome(
            action.wireName(),
            snap.sessionId(),
            snap.epoch(),
            snap.state(),
            snap.targetId(),
            snap.targetRevision(),
            snap.expiresAt(),
            detail
        );
    }

    private TargetId parseTargetId(String raw) {
        try {
            return new TargetId(raw);
        } catch (IllegalArgumentException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
    }

    private TargetRevision parseRevision(String raw) {
        try {
            return TargetRevision.of(raw);
        } catch (IllegalArgumentException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
    }

    private RequestKey parseRequestKey(String raw) {
        try {
            return new RequestKey(raw);
        } catch (IllegalArgumentException ex) {
            throw new DesktopFailureException(
                classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, ""),
                ex
            );
        }
    }

    private String requireText(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isString() || node.asString().isEmpty()) {
            throw invalidInput();
        }
        return node.asString();
    }

    private String optionalOperationKey(JsonNode obj) {
        JsonNode node = obj.get("operationKey");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString() || node.asString().isEmpty()) {
            throw invalidInput();
        }
        return node.asString();
    }

    private long requirePositiveLong(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalidInput();
        }
        long value = node.longValue();
        if (value < 1L) {
            throw invalidInput();
        }
        return value;
    }

    private int requireInt(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalidInput();
        }
        long val = node.longValue();
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
            throw invalidInput();
        }
        return (int) val;
    }

    private DesktopFailureException invalidInput() {
        return new DesktopFailureException(
            classifier.classify(DesktopErrorCode.DESKTOP_INVALID_INPUT, false, ExecutionAttempt.NOT_ATTEMPTED, "")
        );
    }
}
