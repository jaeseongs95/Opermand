package io.github.jaeseongs95.opermand.app.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.command.CommandNames;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.SourceContract;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("SEC")
class CommandPolicyServiceTest {

    private static final Sha256Digester DIGESTER = new Sha256Digester();

    private CommandPolicyStore store;
    private MaintenanceStore maintenance;
    private CommandPolicyService service;

    @BeforeEach
    void setUp() {
        store = mock(CommandPolicyStore.class);
        maintenance = mock(MaintenanceStore.class);
        when(maintenance.occupied()).thenReturn(false);
        service = new CommandPolicyService(store, maintenance, DIGESTER);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0467")
    @Test
    @DisplayName("review computes added, changed, unchanged, and removed targets and rejects stale revisions")
    void reviewComputesDiffsAndRejectsStaleRevision() {
        TargetRule kept = rule("t-kept", Toggle.OFF);
        TargetRule changedBefore = rule("t-changed", Toggle.OFF);
        TargetRule changedAfter = rule("t-changed", Toggle.ON);
        TargetRule removed = rule("t-removed", Toggle.OFF);
        TargetRule added = rule("t-added", Toggle.ON);

        CommandPolicyDocument currentDoc = new CommandPolicyDocument(List.of(kept, changedBefore, removed));
        CommandPolicyDocument nextDoc = new CommandPolicyDocument(List.of(kept, changedAfter, added));
        when(store.current()).thenReturn(new PolicySnapshot(3L, currentDoc));

        assertThatThrownBy(() -> service.review(nextDoc, 2L))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);

        PolicyReview review = service.review(nextDoc, 3L);
        assertThat(review.addedTargets()).containsExactly("t-added");
        assertThat(review.changedTargets()).containsExactly("t-changed");
        assertThat(review.removedTargets()).containsExactly("t-removed");
        assertThat(review.reviewToken()).isNotBlank();
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0468")
    @Test
    @DisplayName("set validates acknowledgement, review token presence, and maintenance lock before replacing policy")
    void setEnforcesAcknowledgementTokenAndMaintenance() {
        CommandPolicyDocument doc = new CommandPolicyDocument(List.of(rule("t-1", Toggle.OFF)));
        when(store.current()).thenReturn(new PolicySnapshot(1L, CommandPolicyDocument.empty()));
        PolicyReview review = service.review(doc, 1L);

        assertThatThrownBy(() -> service.set(doc, 1L, review.reviewToken(), false))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.INVALID_OPERATION_INPUT);

        assertThatThrownBy(() -> service.set(doc, 1L, null, true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);

        assertThatThrownBy(() -> service.set(doc, 1L, "wrong-token", true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);

        when(maintenance.occupied()).thenReturn(true);
        assertThatThrownBy(() -> service.set(doc, 1L, review.reviewToken(), true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.MAINTENANCE_ACTIVE);

        when(maintenance.occupied()).thenReturn(false);
        PolicySnapshot replaced = new PolicySnapshot(2L, doc);
        when(store.replace(doc, 1L)).thenReturn(replaced);
        assertThat(service.set(doc, 1L, review.reviewToken(), true)).isSameAs(replaced);
    }

    @VeridgerCase("SSH_PORTAL-TC-SEC-0469")
    @Test
    @DisplayName("review token encodes command list boundaries injectively for both allowed and denied Windows command names")
    void reviewTokenRejectsCommaBoundaryCollision() {
        TargetRule singleEntryWithComma = windowsRule(
            new CommandNames(List.of(new WindowsPolicyName("C:\\dir\\safe.exe,powershell.exe"))),
            CommandNames.none()
        );
        TargetRule splitEntries = windowsRule(
            new CommandNames(List.of(
                new WindowsPolicyName("C:\\dir\\safe.exe"),
                new WindowsPolicyName("powershell.exe")
            )),
            CommandNames.none()
        );
        CommandPolicyDocument docSingle = new CommandPolicyDocument(List.of(singleEntryWithComma));
        CommandPolicyDocument docSplit = new CommandPolicyDocument(List.of(splitEntries));
        when(store.current()).thenReturn(new PolicySnapshot(1L, CommandPolicyDocument.empty()));

        PolicyReview reviewSingle = service.review(docSingle, 1L);
        PolicyReview reviewSplit = service.review(docSplit, 1L);
        assertThat(reviewSingle.reviewToken()).isNotEqualTo(reviewSplit.reviewToken());

        assertThatThrownBy(() -> service.set(docSplit, 1L, reviewSingle.reviewToken(), true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);
        assertThatThrownBy(() -> service.set(docSingle, 1L, reviewSplit.reviewToken(), true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);

        TargetRule deniedSingle = windowsRule(
            CommandNames.none(),
            new CommandNames(List.of(new WindowsPolicyName("C:\\dir\\safe.exe,powershell.exe")))
        );
        TargetRule deniedSplit = windowsRule(
            CommandNames.none(),
            new CommandNames(List.of(
                new WindowsPolicyName("C:\\dir\\safe.exe"),
                new WindowsPolicyName("powershell.exe")
            ))
        );
        CommandPolicyDocument docDeniedSingle = new CommandPolicyDocument(List.of(deniedSingle));
        CommandPolicyDocument docDeniedSplit = new CommandPolicyDocument(List.of(deniedSplit));
        PolicyReview reviewDeniedSingle = service.review(docDeniedSingle, 1L);
        PolicyReview reviewDeniedSplit = service.review(docDeniedSplit, 1L);
        assertThat(reviewDeniedSingle.reviewToken()).isNotEqualTo(reviewDeniedSplit.reviewToken());
        assertThatThrownBy(() -> service.set(docDeniedSplit, 1L, reviewDeniedSingle.reviewToken(), true))
            .isInstanceOf(RequestRefusedException.class)
            .extracting(e -> ((RequestRefusedException) e).code())
            .isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT);
    }

    private static TargetRule windowsRule(CommandNames commands, CommandNames denied) {
        return new TargetRule(
            new TargetId("t-win"),
            new TargetConnection(DIGESTER.digestUtf8("conn-t-win")),
            new ProfileAlias("rw"),
            TargetOs.WINDOWS,
            commands,
            denied,
            Toggle.OFF,
            Toggle.OFF,
            Toggle.OFF,
            Toggle.OFF,
            SourceContract.NONE);
    }

    private static TargetRule rule(String id, Toggle uploads) {
        return new TargetRule(
            new TargetId(id),
            new TargetConnection(DIGESTER.digestUtf8("conn-" + id)),
            new ProfileAlias("rw"),
            TargetOs.LINUX,
            new CommandNames(List.of()),
            new CommandNames(List.of()),
            uploads,
            Toggle.OFF,
            Toggle.OFF,
            Toggle.OFF,
            SourceContract.NONE);
    }
}
