package io.github.jaeseongs95.opermand.web.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.capacity.CapacityService;
import io.github.jaeseongs95.opermand.app.capacity.CapacityState;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.lifecycle.MaintenanceService;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyService;
import io.github.jaeseongs95.opermand.app.policy.PolicyReview;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.command.CommandNames;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.PolicyName;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.SourceContract;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;

/**
 * System-level admin endpoints: version ({@code GET /api/version}), runtime capacity ({@code GET/POST /api/capacity}),
 * command policy ({@code GET/POST /api/command-policy}, {@code POST /api/command-policy/review}),
 * maintenance ({@code /api/maintenance/*}), and automation metrics ({@code GET /api/automation-metrics}).
 */
@RestController
public class AdminSystemController {

    private static final int MAX_POLICY_OR_CAPACITY_BYTES = 65_536;
    private static final String HEADER_MAINTENANCE_OWNER = "X-Maintenance-Owner";
    private static final String HEADER_COMPARE_REQUIRED = "X-Maintenance-Compare-Required";
    private static final String HEADER_PRESERVATION_CONTRACT = "X-Maintenance-Preservation-Contract";

    private final ReleaseCheckPort releaseCheck;
    private final ReleaseUpdatePort releaseUpdate;
    private final CapacityService capacityService;
    private final CommandPolicyService commandPolicyService;
    private final MaintenanceService maintenanceService;
    private final OperationQueueView queueView;
    private final AdminRequestHelper helper;

    public AdminSystemController(
        ReleaseCheckPort releaseCheck,
        CapacityService capacityService,
        CommandPolicyService commandPolicyService,
        MaintenanceService maintenanceService,
        OperationQueueView queueView,
        AdminRequestHelper helper
    ) {
        this(releaseCheck, null, capacityService, commandPolicyService, maintenanceService, queueView, helper);
    }

    @Autowired
    public AdminSystemController(
        ReleaseCheckPort releaseCheck,
        ObjectProvider<ReleaseUpdatePort> releaseUpdateProvider,
        CapacityService capacityService,
        CommandPolicyService commandPolicyService,
        MaintenanceService maintenanceService,
        OperationQueueView queueView,
        AdminRequestHelper helper
    ) {
        this.releaseCheck = Objects.requireNonNull(releaseCheck, "releaseCheck");
        this.releaseUpdate = releaseUpdateProvider != null ? releaseUpdateProvider.getIfAvailable() : null;
        this.capacityService = Objects.requireNonNull(capacityService, "capacityService");
        this.commandPolicyService = Objects.requireNonNull(commandPolicyService, "commandPolicyService");
        this.maintenanceService = Objects.requireNonNull(maintenanceService, "maintenanceService");
        this.queueView = Objects.requireNonNull(queueView, "queueView");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    // ---- Version ----

    @GetMapping("/api/version")
    public ReleaseCheckPort.ReleaseStatusView version(HttpServletRequest request) {
        helper.validateAllowedSingleParams(request, Set.of("refresh"), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        boolean refresh = "1".equals(request.getParameter("refresh"));
        ReleaseCheckPort.ReleaseStatusView status = releaseCheck.check(refresh);
        if (releaseUpdate != null) {
            ReleaseUpdatePort.SelfUpdateCapability cap = releaseUpdate.capability();
            return status.withSelfUpdate(cap.supported(), cap.reason());
        }
        return status;
    }

    @PostMapping("/api/version/update")
    public ReleaseUpdatePort.SelfUpdateResult triggerUpdate(HttpServletRequest request, Authentication authentication) {
        helper.requireNoQueryString(request, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        helper.requireStepUp(request, authentication);
        JsonNode body = helper.readJsonObject(request, MAX_POLICY_OR_CAPACITY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("acknowledged"),
            Set.of("expectedTag"),
            RequestErrorCode.INVALID_OPERATION_INPUT.name()
        );
        JsonNode ack = body.get("acknowledged");
        if (ack == null || !ack.isBoolean() || !ack.booleanValue()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        JsonNode expectedTagNode = body.get("expectedTag");
        String expectedTag = null;
        if (expectedTagNode != null && !expectedTagNode.isNull()) {
            if (!expectedTagNode.isString()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            String trimmed = expectedTagNode.asString().trim();
            if (trimmed.isEmpty() || trimmed.length() > 64) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            expectedTag = trimmed;
        }
        if (releaseUpdate == null) {
            throw new AdminApiException(HttpStatus.SERVICE_UNAVAILABLE, "SELF_UPDATE_UNAVAILABLE");
        }
        return releaseUpdate.triggerUpdate(expectedTag);
    }

    // ---- Capacity ----

    @GetMapping("/api/capacity")
    public CapacityResponse getCapacity() {
        return toCapacityResponse(capacityService.current());
    }

    @PostMapping("/api/capacity")
    public CapacityResponse setCapacity(HttpServletRequest request) {
        helper.requireContentTypeAndEncoding(request, "application/json", false, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_POLICY_OR_CAPACITY_BYTES, "CAPACITY_BODY_TOO_LARGE", "INVALID_CAPACITY_STATE");
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("queueCapacity", "maxConcurrency"),
            Set.of("version", "expectedVersion", "targets"),
            CapacityErrorCode.INVALID_CAPACITY_FIELDS.name()
        );
        long expectedVersion = extractExpectedVersion(body);
        Capacity queueCap = parseCapacity(body.get("queueCapacity"));
        Capacity maxConc = parseCapacity(body.get("maxConcurrency"));
        List<CapacityState.TargetCapacity> targets = parseTargetCapacities(body.get("targets"));
        CapacityState proposed = new CapacityState(expectedVersion, queueCap, maxConc, targets);
        return toCapacityResponse(capacityService.update(expectedVersion, proposed));
    }

    // ---- Command Policy ----

    @GetMapping("/api/command-policy")
    public PolicySnapshotResponse getCommandPolicy() {
        return toPolicyResponse(commandPolicyService.get());
    }

    @PostMapping("/api/command-policy/review")
    public PolicyReviewResponse reviewCommandPolicy(HttpServletRequest request) {
        JsonNode body = helper.readJsonObject(request, MAX_POLICY_OR_CAPACITY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(body, Set.of("policy", "expectedRevision"), Set.of(), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        long expectedRevision = requireNonNegativeLong(body, "expectedRevision");
        CommandPolicyDocument doc = parsePolicyDocument(body.get("policy"));
        PolicyReview review = commandPolicyService.review(doc, expectedRevision);
        return new PolicyReviewResponse(
            review.expectedRevision(),
            review.reviewToken(),
            toPolicyDocumentView(review.document()),
            review.addedTargets(),
            review.removedTargets(),
            review.changedTargets()
        );
    }

    @PostMapping("/api/command-policy")
    public PolicySnapshotResponse setCommandPolicy(HttpServletRequest request) {
        JsonNode body = helper.readJsonObject(request, MAX_POLICY_OR_CAPACITY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        helper.requireExactOrAllowedKeys(
            body,
            Set.of("policy", "expectedRevision", "reviewToken", "acknowledged"),
            Set.of(),
            RequestErrorCode.INVALID_OPERATION_INPUT.name()
        );
        long expectedRevision = requireNonNegativeLong(body, "expectedRevision");
        JsonNode tokenNode = body.get("reviewToken");
        JsonNode ackNode = body.get("acknowledged");
        if (tokenNode == null || !tokenNode.isString() || ackNode == null || !ackNode.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        CommandPolicyDocument doc = parsePolicyDocument(body.get("policy"));
        PolicySnapshot saved = commandPolicyService.set(doc, expectedRevision, tokenNode.asString(), ackNode.booleanValue());
        return toPolicyResponse(saved);
    }

    // ---- Maintenance (auth30: owner-token) ----

    @RequestMapping(path = "/api/maintenance/capabilities", method = {RequestMethod.GET, RequestMethod.POST})
    public MaintenanceService.Capabilities maintenanceCapabilities() {
        return maintenanceService.capabilities();
    }

    @RequestMapping(path = "/api/maintenance/status", method = {RequestMethod.GET, RequestMethod.POST})
    public MaintenanceService.Status maintenanceStatus(HttpServletRequest request) {
        return maintenanceService.status(request.getHeader(HEADER_MAINTENANCE_OWNER));
    }

    @PostMapping("/api/maintenance/reserve")
    public MaintenanceService.ReserveResult maintenanceReserve(HttpServletRequest request) {
        return maintenanceService.reserve(request.getHeader(HEADER_MAINTENANCE_OWNER));
    }

    @PostMapping("/api/maintenance/preservation/capture")
    public MaintenanceService.CaptureResult maintenanceCapture(HttpServletRequest request) {
        return maintenanceService.capturePreservation(request.getHeader(HEADER_MAINTENANCE_OWNER));
    }

    @RequestMapping(path = "/api/maintenance/preservation/compare", method = {RequestMethod.GET, RequestMethod.POST})
    public MaintenanceService.CompareResult maintenanceCompare(HttpServletRequest request) {
        return maintenanceService.comparePreservation(
            request.getHeader(HEADER_MAINTENANCE_OWNER),
            request.getHeader(HEADER_PRESERVATION_CONTRACT)
        );
    }

    @PostMapping("/api/maintenance/release")
    public MaintenanceService.ReleaseResult maintenanceRelease(HttpServletRequest request) {
        String compareRaw = request.getHeader(HEADER_COMPARE_REQUIRED);
        boolean compareRequired = false;
        if (compareRaw != null) {
            if (!"1".equals(compareRaw)) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            compareRequired = true;
        }
        String contract = request.getHeader(HEADER_PRESERVATION_CONTRACT);
        return maintenanceService.release(request.getHeader(HEADER_MAINTENANCE_OWNER), compareRequired, contract);
    }

    // ---- Automation Metrics ----

    @GetMapping("/api/automation-metrics")
    public AutomationMetricsResponse automationMetrics(HttpServletRequest request) {
        helper.validateAllowedSingleParams(request, Set.of("target"), RequestErrorCode.INVALID_OPERATION_INPUT.name());
        String rawTarget = request.getParameter("target");
        if (rawTarget != null && !rawTarget.isEmpty()) {
            TargetId targetId = helper.requireRegisteredTargetId(rawTarget);
            List<Operation> targetOps = queueView.inStates(java.util.EnumSet.allOf(OperationState.class), new TargetFilter.OnlyTarget(targetId), 500);
            int pending = 0;
            int queued = 0;
            int running = 0;
            int completed = 0;
            int failed = 0;
            int denied = 0;
            int unknown = 0;
            for (Operation op : targetOps) {
                switch (op.state()) {
                    case PENDING -> pending++;
                    case QUEUED -> queued++;
                    case STARTING, RUNNING, TERMINATING -> running++;
                    case COMPLETED -> completed++;
                    case FAILED -> failed++;
                    case DENIED -> denied++;
                    case UNKNOWN -> unknown++;
                    default -> {
                    }
                }
            }
            return new AutomationMetricsResponse(targetId.value(), pending, queued, running, completed, failed, denied, unknown);
        }
        StateCounts counts = queueView.counts();
        return new AutomationMetricsResponse(
            null,
            counts.of(OperationState.PENDING),
            counts.of(OperationState.QUEUED),
            counts.active(),
            counts.of(OperationState.COMPLETED),
            counts.of(OperationState.FAILED),
            counts.of(OperationState.DENIED),
            counts.of(OperationState.UNKNOWN)
        );
    }

    // ---- Helpers ----

    private long extractExpectedVersion(JsonNode body) {
        JsonNode node = body.has("expectedVersion") ? body.get("expectedVersion") : body.get("version");
        if (node == null || !node.isIntegralNumber() || node.longValue() < 1) {
            throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_STATE);
        }
        return node.longValue();
    }

    private Capacity parseCapacity(JsonNode node) {
        if (node == null || !node.isIntegralNumber()) {
            throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_STATE);
        }
        try {
            return new Capacity(node.intValue());
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_STATE, ex);
        }
    }

    private List<CapacityState.TargetCapacity> parseTargetCapacities(JsonNode targetsNode) {
        if (targetsNode == null || targetsNode.isNull()) {
            return List.of();
        }
        if (!targetsNode.isArray()) {
            throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_TARGETS);
        }
        List<CapacityState.TargetCapacity> list = new ArrayList<>();
        for (JsonNode item : targetsNode) {
            if (item == null || !item.isObject() || !item.has("targetId") || !item.get("targetId").isString()) {
                throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_TARGET);
            }
            TargetId targetId;
            try {
                targetId = new TargetId(item.get("targetId").asString());
            } catch (IllegalArgumentException ex) {
                throw new RequestRefusedException(CapacityErrorCode.INVALID_CAPACITY_TARGET, ex);
            }
            CapacityOverride q = parseOverride(item.get("queueCapacity"));
            CapacityOverride c = parseOverride(item.get("maxConcurrency"));
            list.add(new CapacityState.TargetCapacity(targetId, q, c));
        }
        return list;
    }

    private CapacityOverride parseOverride(JsonNode node) {
        if (node == null || node.isNull()) {
            return new CapacityOverride.Inherited();
        }
        return new CapacityOverride.Explicit(parseCapacity(node));
    }

    private CommandPolicyDocument parsePolicyDocument(JsonNode policyNode) {
        if (policyNode == null || !policyNode.isObject()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        JsonNode targetsNode = policyNode.get("targets");
        if (targetsNode == null || targetsNode.isNull()) {
            return CommandPolicyDocument.empty();
        }
        if (!targetsNode.isArray()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        List<TargetRule> rules = new ArrayList<>();
        for (JsonNode item : targetsNode) {
            rules.add(parseTargetRule(item));
        }
        try {
            return new CommandPolicyDocument(rules);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private TargetRule parseTargetRule(JsonNode item) {
        if (item == null || !item.isObject() || !item.has("targetId") || !item.get("targetId").isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        String rawTargetId = item.get("targetId").asString();
        TargetId targetId;
        try {
            targetId = new TargetId(rawTargetId);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        TargetConnection connection;
        ProfileAlias profile;
        TargetOs os;
        if (item.has("targetConnection") && item.get("targetConnection").isString()
            && item.has("profile") && item.get("profile").isString()
            && item.has("os") && item.get("os").isString()) {
            try {
                connection = TargetConnection.of(item.get("targetConnection").asString());
                profile = new ProfileAlias(item.get("profile").asString());
                os = parseOs(item.get("os").asString());
            } catch (IllegalArgumentException ex) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        } else {
            ResolvedTarget resolved = helper.resolveTarget(rawTargetId, null);
            connection = resolved.connection();
            profile = resolved.target().writeProfile();
            os = resolved.target().os();
        }
        CommandNames commands = parseCommandNames(item.get("commands"), os);
        CommandNames denied = parseCommandNames(item.get("deniedCommands"), os);
        Toggle uploads = toggleOf(item.get("automaticUploads"));
        Toggle downloads = toggleOf(item.get("automaticDownloads"));
        Toggle sudo = toggleOf(item.get("automaticSudo"));
        Toggle testServer = toggleOf(item.get("testServer"));
        SourceContract source = parseSourceContract(item.get("sourceExecutionContract"));
        try {
            return new TargetRule(targetId, connection, profile, os, commands, denied, uploads, downloads, sudo, testServer, source);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private static TargetOs parseOs(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "linux" -> TargetOs.LINUX;
            case "windows" -> TargetOs.WINDOWS;
            default -> throw new IllegalArgumentException("Unsupported target OS: " + raw);
        };
    }

    private static CommandNames parseCommandNames(JsonNode node, TargetOs os) {
        if (node == null || node.isNull()) {
            return CommandNames.none();
        }
        if (!node.isArray()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        List<PolicyName> names = new ArrayList<>();
        for (JsonNode elem : node) {
            if (elem == null || !elem.isString()) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
            try {
                names.add(os == TargetOs.WINDOWS ? new WindowsPolicyName(elem.asString()) : new LinuxPolicyName(elem.asString()));
            } catch (IllegalArgumentException ex) {
                throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
            }
        }
        try {
            return new CommandNames(names);
        } catch (IllegalArgumentException ex) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
    }

    private static Toggle toggleOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return Toggle.OFF;
        }
        if (!node.isBoolean()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.booleanValue() ? Toggle.ON : Toggle.OFF;
    }

    private static SourceContract parseSourceContract(JsonNode node) {
        if (node == null || node.isNull()) {
            return SourceContract.NONE;
        }
        if (!node.isString()) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return switch (node.asString()) {
            case "none" -> SourceContract.NONE;
            case "python-source-v1" -> SourceContract.PYTHON_SOURCE_V1;
            default -> throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        };
    }

    private static long requireNonNegativeLong(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || !node.isIntegralNumber() || node.longValue() < 0) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        return node.longValue();
    }

    private static CapacityResponse toCapacityResponse(CapacityState state) {
        List<TargetCapacityView> targets = state.targets().stream()
            .map(t -> new TargetCapacityView(
                t.targetId().value(),
                t.queueCapacity() instanceof CapacityOverride.Explicit e ? e.capacity().value() : null,
                t.maxConcurrency() instanceof CapacityOverride.Explicit e ? e.capacity().value() : null
            ))
            .toList();
        return new CapacityResponse(state.version(), state.queueCapacity().value(), state.maxConcurrency().value(), targets);
    }

    private static PolicySnapshotResponse toPolicyResponse(PolicySnapshot snapshot) {
        return new PolicySnapshotResponse(snapshot.revision(), toPolicyDocumentView(snapshot.document()));
    }

    private static PolicyDocumentView toPolicyDocumentView(CommandPolicyDocument doc) {
        List<TargetRuleView> rules = doc.targets().stream()
            .map(r -> new TargetRuleView(
                r.targetId().value(),
                r.targetConnection().hex(),
                r.profile().value(),
                r.os().wire(),
                r.commands().names().stream().map(PolicyName::text).toList(),
                r.deniedCommands().names().stream().map(PolicyName::text).toList(),
                r.automaticUploads().isOn(),
                r.automaticDownloads().isOn(),
                r.automaticSudo().isOn(),
                r.testServer().isOn(),
                r.sourceExecutionContract().wire()
            ))
            .toList();
        return new PolicyDocumentView(rules);
    }

    public record TargetCapacityView(String targetId, Integer queueCapacity, Integer maxConcurrency) {
    }

    public record CapacityResponse(long version, int queueCapacity, int maxConcurrency, List<TargetCapacityView> targets) {
    }

    public record TargetRuleView(
        String targetId,
        String targetConnection,
        String profile,
        String os,
        List<String> commands,
        List<String> deniedCommands,
        boolean automaticUploads,
        boolean automaticDownloads,
        boolean automaticSudo,
        boolean testServer,
        String sourceExecutionContract
    ) {
    }

    public record PolicyDocumentView(List<TargetRuleView> targets) {
    }

    public record PolicySnapshotResponse(long revision, PolicyDocumentView policy) {
    }

    public record PolicyReviewResponse(
        long expectedRevision,
        String reviewToken,
        PolicyDocumentView policy,
        List<String> addedTargets,
        List<String> removedTargets,
        List<String> changedTargets
    ) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AutomationMetricsResponse(
        String target,
        int pending,
        int queued,
        int running,
        int completed,
        int failed,
        int denied,
        int unknown
    ) {
    }
}
