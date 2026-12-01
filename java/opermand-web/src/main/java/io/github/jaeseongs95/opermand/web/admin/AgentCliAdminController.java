package io.github.jaeseongs95.opermand.web.admin;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import io.github.jaeseongs95.opermand.app.agentcli.AgentCliService;
import io.github.jaeseongs95.opermand.app.capacity.ConfiguredTargets;
import io.github.jaeseongs95.opermand.app.cli.AgentCliBinding;
import io.github.jaeseongs95.opermand.app.cli.AgentCliHistoryPage;
import io.github.jaeseongs95.opermand.app.cli.AgentCliInstallRecord;
import io.github.jaeseongs95.opermand.app.cli.AgentCliRequestStore;
import io.github.jaeseongs95.opermand.app.cli.RemoteStatus;
import io.github.jaeseongs95.opermand.app.journal.HistoryCursor;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliCatalog;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliProviderId;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationKind;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.web.presentation.AdminApiException;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * Optional agent CLI admin endpoints ({@code GET /api/agent-cli}, {@code GET /api/agent-cli/history},
 * {@code GET /api/agent-cli/lookup}, {@code GET /api/agent-cli/requests/{id}},
 * {@code POST /api/agent-cli/(preview|submit|start|reconcile|login-status)}).
 * Registered ONLY when {@link AgentCliService} is available ({@code S4-AD-05}).
 */
@RestController
@ConditionalOnBean(AgentCliService.class)
public class AgentCliAdminController {

    private static final int MAX_CLI_BODY_BYTES = 8192;
    private static final Pattern BEFORE_PATTERN = Pattern.compile("^[1-9][0-9]{0,15}$");
    private static final Pattern OP_ID_PATTERN = Pattern.compile("^[a-f0-9]{48}$");

    private final AgentCliCatalog catalog;
    private final AgentCliRequestStore requestStore;
    private final OperationJournal journal;
    private final ConfiguredTargets configuredTargets;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;

    public AgentCliAdminController(
        AgentCliCatalog catalog,
        AgentCliRequestStore requestStore,
        OperationJournal journal,
        ConfiguredTargets configuredTargets,
        OperationViewPresenter presenter,
        AdminRequestHelper helper
    ) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.requestStore = Objects.requireNonNull(requestStore, "requestStore");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.configuredTargets = Objects.requireNonNull(configuredTargets, "configuredTargets");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/agent-cli")
    public AgentCliOverviewResponse overview() {
        List<ProviderView> providers = catalog.providers().stream()
            .map(p -> new ProviderView(p.id().wire(), p.packageName(), p.command()))
            .toList();
        List<String> eligibleTargets = configuredTargets.entries().stream()
            .filter(t -> t.isEnabled() && t.capabilities().agentCli())
            .map(t -> t.id().value())
            .toList();
        return new AgentCliOverviewResponse(providers, eligibleTargets);
    }

    @GetMapping("/api/agent-cli/history")
    public AgentCliHistoryResponse history(HttpServletRequest request) {
        Set<String> keys = request.getParameterMap().keySet();
        boolean withoutBefore = keys.equals(Set.of("targetId", "provider"));
        boolean withBefore = keys.equals(Set.of("targetId", "provider", "before", "beforeId"));
        if (!withoutBefore && !withBefore) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        helper.validateAllowedSingleParams(request, keys, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        ResolvedTarget target = helper.resolveTarget(request.getParameter("targetId"), null);
        AgentCliProviderId providerId = parseKnownProvider(request.getParameter("provider"));
        HistoryCursor cursor;
        if (withBefore) {
            String rawBefore = request.getParameter("before");
            String rawBeforeId = request.getParameter("beforeId");
            if (!BEFORE_PATTERN.matcher(rawBefore).matches() || !OP_ID_PATTERN.matcher(rawBeforeId).matches()) {
                throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
            }
            cursor = new HistoryCursor.After(Instant.ofEpochMilli(Long.parseLong(rawBefore)), new OperationId(rawBeforeId));
        } else {
            cursor = new HistoryCursor.FirstPage();
        }
        AgentCliBinding binding = new AgentCliBinding(providerId, target.target().id(), target.revision(), target.target().writeProfile());
        AgentCliHistoryPage page = requestStore.history(binding, cursor);
        List<AgentCliHistoryEntryView> items = page.entries().stream()
            .map(e -> new AgentCliHistoryEntryView(
                toInstallView(e.install()),
                presenter.presentAdminOperationView(e.operation(), false, null)
            ))
            .toList();
        Long nextBefore = page.next() instanceof HistoryCursor.After a ? a.createdAt().toEpochMilli() : null;
        String nextBeforeId = page.next() instanceof HistoryCursor.After a ? a.id().value() : null;
        return new AgentCliHistoryResponse(items, nextBefore, nextBeforeId);
    }

    @GetMapping("/api/agent-cli/lookup")
    public AgentCliLookupResponse lookup(HttpServletRequest request) {
        Set<String> required = Set.of("key", "targetId", "provider");
        if (!request.getParameterMap().keySet().equals(required)) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        helper.validateAllowedSingleParams(request, required, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        ResolvedTarget target = helper.resolveTarget(request.getParameter("targetId"), null);
        AgentCliProviderId providerId = parseKnownProvider(request.getParameter("provider"));
        RequestKey key;
        try {
            key = new RequestKey(request.getParameter("key"));
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
        Optional<Operation> found = journal.findByRequestKey(key);
        if (found.isEmpty()) {
            return new AgentCliLookupResponse(false, null, null);
        }
        Operation op = found.orElseThrow();
        if (op.kind() != OperationKind.AGENT_CLI || !op.targetId().equals(target.target().id())) {
            return new AgentCliLookupResponse(false, null, null);
        }
        Optional<AgentCliInstallRecord> install = requestStore.findByOperation(op.id())
            .filter(r -> r.provider().equals(providerId));
        if (install.isEmpty()) {
            return new AgentCliLookupResponse(false, null, null);
        }
        return new AgentCliLookupResponse(true, toInstallView(install.orElseThrow()), presenter.presentAdminOperationView(op, false, null));
    }

    @GetMapping("/api/agent-cli/requests/{id:[a-f0-9]{48}}")
    public AgentCliRequestResponse getRequest(@PathVariable("id") String id) {
        OperationId opId = new OperationId(id);
        AgentCliInstallRecord install = requestStore.findByOperation(opId)
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        Operation op = journal.find(opId)
            .orElseThrow(() -> new RequestRefusedException(RequestErrorCode.OPERATION_NOT_FOUND));
        return new AgentCliRequestResponse(toInstallView(install), presenter.presentAdminOperationView(op, false, null));
    }

    @PostMapping("/api/agent-cli/{action:preview|submit|start|reconcile|login-status}")
    public AgentCliActionResponse handleAction(@PathVariable("action") String action, HttpServletRequest request) {
        helper.requireContentTypeAndEncoding(request, "application/json", true, "JSON_REQUIRED");
        JsonNode body = helper.readJsonObject(request, MAX_CLI_BODY_BYTES, "OPERATION_TOO_LARGE", "INVALID_JSON");
        String targetId = body.has("targetId") && body.get("targetId").isString() ? body.get("targetId").asString() : null;
        String provider = body.has("provider") && body.get("provider").isString() ? body.get("provider").asString() : null;
        if (targetId == null || provider == null) {
            throw new AdminApiException(HttpStatus.BAD_REQUEST, RequestErrorCode.INVALID_OPERATION_INPUT.name());
        }
        ResolvedTarget resolved = helper.resolveTarget(targetId, null);
        parseKnownProvider(provider);
        if (!resolved.target().capabilities().agentCli()) {
            throw new RequestRefusedException(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED);
        }
        throw new RequestRefusedException(RequestErrorCode.TARGET_CAPABILITY_UNSUPPORTED);
    }

    private AgentCliProviderId parseKnownProvider(String raw) {
        try {
            AgentCliProviderId id = AgentCliProviderId.parse(raw);
            catalog.provider(id);
            return id;
        } catch (IllegalArgumentException ex) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT, ex);
        }
    }

    private static InstallRecordView toInstallView(AgentCliInstallRecord r) {
        String remoteState = switch (r.remote()) {
            case RemoteStatus.NotReported ignored -> "not_reported";
            case RemoteStatus.NotFound ignored -> "not_found";
            case RemoteStatus.Known known -> known.state().name().toLowerCase(java.util.Locale.ROOT);
            case RemoteStatus.Failed ignored -> "failed";
        };
        return new InstallRecordView(
            r.operationId().value(),
            r.provider().wire(),
            r.action().name().toLowerCase(java.util.Locale.ROOT),
            r.release().version(),
            r.intentDigest(),
            r.planExpiresAt().toEpochMilli(),
            remoteState
        );
    }

    public record ProviderView(String id, String packageName, String command) {
    }

    public record AgentCliOverviewResponse(List<ProviderView> providers, List<String> targets) {
    }

    public record InstallRecordView(
        String operationId,
        String provider,
        String action,
        String version,
        String intentDigest,
        long planExpiresAt,
        String remoteState
    ) {
    }

    public record AgentCliHistoryEntryView(InstallRecordView install, AdminOperationView job) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AgentCliHistoryResponse(List<AgentCliHistoryEntryView> entries, Long nextBefore, String nextBeforeId) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AgentCliLookupResponse(boolean found, InstallRecordView install, AdminOperationView job) {
    }

    public record AgentCliRequestResponse(InstallRecordView install, AdminOperationView job) {
    }

    public record AgentCliActionResponse(String action, AdminOperationView job) {
    }
}
