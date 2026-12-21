package io.github.jaeseongs95.opermand.web.admin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.jaeseongs95.opermand.app.history.HistoryEntry;
import io.github.jaeseongs95.opermand.app.history.HistoryResult;
import io.github.jaeseongs95.opermand.app.history.HistoryService;
import io.github.jaeseongs95.opermand.app.journal.HistoryCursor;
import io.github.jaeseongs95.opermand.app.journal.HistoryFilter;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.domain.error.HistoryErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.DownloadInput;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.UploadInput;
import io.github.jaeseongs95.opermand.web.presentation.AdminOperationView;
import io.github.jaeseongs95.opermand.web.presentation.OperationViewPresenter;

/**
 * {@code GET /api/history} ({@code auth30: owner}, strictly read-only).
 * Enforces single-occurrence allow-listed query parameters ({@code from}, {@code to}, {@code target}, {@code state}, {@code q}, {@code cursor}).
 */
@RestController
public class HistoryAdminController {

    private static final Set<String> ALLOWED_PARAMS = Set.of("from", "to", "target", "state", "q", "cursor");
    private static final int MAX_QUERY_LENGTH = 256;
    private static final int MAX_FILTER_SCAN_PAGES = 50;
    private static final Pattern CURSOR_PATTERN = Pattern.compile("^([0-9]{1,16}):([a-f0-9]{48})$");

    private final HistoryService historyService;
    private final OperationViewPresenter presenter;
    private final AdminRequestHelper helper;

    public HistoryAdminController(HistoryService historyService, OperationViewPresenter presenter, AdminRequestHelper helper) {
        this.historyService = Objects.requireNonNull(historyService, "historyService");
        this.presenter = Objects.requireNonNull(presenter, "presenter");
        this.helper = Objects.requireNonNull(helper, "helper");
    }

    @GetMapping("/api/history")
    public HistoryPageResponse listHistory(HttpServletRequest request) {
        helper.validateAllowedSingleParams(request, ALLOWED_PARAMS, HistoryErrorCode.HISTORY_INVALID_FIELDS.name());
        Long fromMs = parseOptionalEpoch(request.getParameter("from"));
        Long toMs = parseOptionalEpoch(request.getParameter("to"));
        if (fromMs != null && toMs != null && fromMs > toMs) {
            throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_RANGE);
        }
        String rawTarget = request.getParameter("target");
        TargetFilter targetFilter;
        if (rawTarget != null && !rawTarget.isEmpty()) {
            if (!AdminRequestHelper.TARGET_ID_PATTERN.matcher(rawTarget).matches()) {
                throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_FILTER);
            }
            targetFilter = new TargetFilter.OnlyTarget(new TargetId(rawTarget));
        } else {
            targetFilter = new TargetFilter.AnyTarget();
        }
        Set<OperationState> states = parseOptionalState(request.getParameter("state"));
        String search = request.getParameter("q");
        if (search != null && search.length() > MAX_QUERY_LENGTH) {
            throw new RequestRefusedException(HistoryErrorCode.HISTORY_SEARCH_TOO_LARGE);
        }
        HistoryCursor cursor = parseCursor(request.getParameter("cursor"));

        String needle = (search != null && !search.isBlank()) ? search.toLowerCase(Locale.ROOT) : null;
        List<HistoryItemView> items = new ArrayList<>();
        HistoryCursor currentCursor = cursor;
        HistoryCursor next = new HistoryCursor.End();
        for (int scan = 0; scan < MAX_FILTER_SCAN_PAGES; scan++) {
            HistoryResult result = historyService.page(new HistoryFilter(states, targetFilter), currentCursor);
            boolean reachedFromBoundary = false;
            int consumed = 0;
            for (HistoryEntry entry : result.entries()) {
                consumed++;
                Operation op = entry.operation();
                long createdMs = op.createdAt().toEpochMilli();
                if (fromMs != null && createdMs < fromMs) {
                    reachedFromBoundary = true;
                    break;
                }
                if (toMs != null && createdMs > toMs) {
                    continue;
                }
                if (needle != null && !matchesSearch(op, needle)) {
                    continue;
                }
                items.add(new HistoryItemView(
                    entry.targetStatus().name().toLowerCase(Locale.ROOT),
                    presenter.presentAdminOperationView(op, false, null)
                ));
                if (items.size() >= HistoryService.PAGE_SIZE) {
                    HistoryCursor resume = (consumed < result.entries().size() || !(result.next() instanceof HistoryCursor.End))
                        ? new HistoryCursor.After(op.createdAt(), op.id())
                        : new HistoryCursor.End();
                    return new HistoryPageResponse(items, formatCursor(resume));
                }
            }
            if (reachedFromBoundary || result.next() instanceof HistoryCursor.End) {
                next = new HistoryCursor.End();
                break;
            }
            next = result.next();
            currentCursor = next;
        }
        return new HistoryPageResponse(items, formatCursor(next));
    }

    private static String formatCursor(HistoryCursor cursor) {
        return cursor instanceof HistoryCursor.After(Instant createdAt, OperationId id)
            ? createdAt.toEpochMilli() + ":" + id.value()
            : null;
    }

    private Long parseOptionalEpoch(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            long value = Long.parseLong(raw);
            if (value < 0) {
                throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_RANGE);
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_RANGE, ex);
        }
    }

    private Set<OperationState> parseOptionalState(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        for (OperationState state : OperationState.values()) {
            if (state.wire().equalsIgnoreCase(raw) || state.name().equalsIgnoreCase(raw)) {
                return Set.of(state);
            }
        }
        throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_FILTER);
    }

    private HistoryCursor parseCursor(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new HistoryCursor.FirstPage();
        }
        var matcher = CURSOR_PATTERN.matcher(raw);
        if (!matcher.matches()) {
            throw new RequestRefusedException(HistoryErrorCode.HISTORY_INVALID_CURSOR);
        }
        long epochMs = Long.parseLong(matcher.group(1));
        return new HistoryCursor.After(Instant.ofEpochMilli(epochMs), new OperationId(matcher.group(2)));
    }

    private boolean matchesSearch(Operation op, String needle) {
        if (op.id().value().toLowerCase(Locale.ROOT).contains(needle)
            || op.targetId().value().toLowerCase(Locale.ROOT).contains(needle)
            || op.requestKey().value().toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        return switch (op.input()) {
            case CommandInput cmd -> cmd.command().value().toLowerCase(Locale.ROOT).contains(needle);
            case UploadInput up -> up.remotePath().value().toLowerCase(Locale.ROOT).contains(needle)
                || up.fileName().value().toLowerCase(Locale.ROOT).contains(needle);
            case DownloadInput dl -> dl.remotePath().value().toLowerCase(Locale.ROOT).contains(needle);
            default -> false;
        };
    }

    public record HistoryItemView(String targetStatus, AdminOperationView operation) {
    }

    public record HistoryPageResponse(List<HistoryItemView> entries, String nextCursor) {
    }
}
