package io.github.jaeseongs95.opermand.app.policy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.PolicyName;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.CanonicalForm;
import io.github.jaeseongs95.opermand.domain.id.Digester;

/**
 * Use cases over {@link CommandPolicyStore}: reading, reviewing, and replacing the installation command policy
 * with optimistic revision locking and maintenance enforcement (Principles 4.4).
 */
@Service
public class CommandPolicyService {

    private final CommandPolicyStore store;
    private final MaintenanceStore maintenance;
    private final Digester digester;
    private final TransactionOperations readTx;
    private final TransactionOperations writeTx;

    @Autowired
    public CommandPolicyService(CommandPolicyStore store, MaintenanceStore maintenance, Digester digester, PlatformTransactionManager transactionManager) {
        this(store, maintenance, digester, readOnly(transactionManager), new TransactionTemplate(transactionManager));
    }

    public CommandPolicyService(CommandPolicyStore store, MaintenanceStore maintenance, Digester digester) {
        this(store, maintenance, digester, TransactionOperations.withoutTransaction(), TransactionOperations.withoutTransaction());
    }

    private CommandPolicyService(CommandPolicyStore store, MaintenanceStore maintenance, Digester digester,
                                 TransactionOperations readTx, TransactionOperations writeTx) {
        this.store = Objects.requireNonNull(store, "store");
        this.maintenance = Objects.requireNonNull(maintenance, "maintenance");
        this.digester = Objects.requireNonNull(digester, "digester");
        this.readTx = readTx;
        this.writeTx = writeTx;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    /** Returns the stored command policy and its revision. */
    public PolicySnapshot get() {
        return Objects.requireNonNull(readTx.execute(status -> store.current()), "policySnapshot");
    }

    /** Computes a deterministic review token and target diff against {@code expectedRevision}. */
    public PolicyReview review(CommandPolicyDocument next, long expectedRevision) {
        Objects.requireNonNull(next, "next");
        PolicySnapshot current = get();
        if (current.revision() != expectedRevision) {
            throw new RequestRefusedException(RequestErrorCode.POLICY_REVISION_CONFLICT);
        }
        Map<String, TargetRule> before = byTarget(current.document());
        Map<String, TargetRule> after = byTarget(next);
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, TargetRule> entry : after.entrySet()) {
            TargetRule prior = before.get(entry.getKey());
            if (prior == null) {
                added.add(entry.getKey());
            } else if (!prior.equals(entry.getValue())) {
                changed.add(entry.getKey());
            }
        }
        for (String id : before.keySet()) {
            if (!after.containsKey(id)) {
                removed.add(id);
            }
        }
        String reviewToken = computeReviewToken(expectedRevision, next);
        return new PolicyReview(expectedRevision, reviewToken, next, added, removed, changed);
    }

    /** Replaces the stored policy when not in maintenance, revision matches, and the review token is acknowledged. */
    public PolicySnapshot set(CommandPolicyDocument next, long expectedRevision, String reviewToken, boolean acknowledged) {
        Objects.requireNonNull(next, "next");
        if (!acknowledged) {
            throw new RequestRefusedException(RequestErrorCode.INVALID_OPERATION_INPUT);
        }
        String expectedToken = computeReviewToken(expectedRevision, next);
        if (reviewToken == null || !expectedToken.equals(reviewToken)) {
            throw new RequestRefusedException(RequestErrorCode.POLICY_REVISION_CONFLICT);
        }
        return Objects.requireNonNull(writeTx.execute(status -> {
            if (maintenance.occupied()) {
                throw new RequestRefusedException(RequestErrorCode.MAINTENANCE_ACTIVE);
            }
            return store.replace(next, expectedRevision);
        }), "replacedPolicy");
    }

    private Map<String, TargetRule> byTarget(CommandPolicyDocument doc) {
        Map<String, TargetRule> map = new LinkedHashMap<>();
        for (TargetRule rule : doc.targets()) {
            map.put(rule.targetId().value(), rule);
        }
        return map;
    }

    private String computeReviewToken(long expectedRevision, CommandPolicyDocument doc) {
        CanonicalForm form = new CanonicalForm().field("expectedRevision", Long.toString(expectedRevision));
        List<TargetRule> sorted = doc.targets().stream()
            .sorted(Comparator.comparing(r -> r.targetId().value()))
            .toList();
        for (int i = 0; i < sorted.size(); i++) {
            TargetRule rule = sorted.get(i);
            String prefix = "r" + i + ".";
            form.field(prefix + "target", rule.targetId().value())
                .field(prefix + "conn", rule.targetConnection().hex())
                .field(prefix + "profile", rule.profile().value())
                .field(prefix + "os", rule.os().wire())
                .field(prefix + "commands", String.join(",", rule.commands().names().stream().map(PolicyName::text).toList()))
                .field(prefix + "denied", String.join(",", rule.deniedCommands().names().stream().map(PolicyName::text).toList()))
                .field(prefix + "uploads", Boolean.toString(rule.automaticUploads().isOn()))
                .field(prefix + "downloads", Boolean.toString(rule.automaticDownloads().isOn()))
                .field(prefix + "sudo", Boolean.toString(rule.automaticSudo().isOn()))
                .field(prefix + "testServer", Boolean.toString(rule.testServer().isOn()))
                .field(prefix + "source", rule.sourceExecutionContract().wire());
        }
        return digester.digestUtf8(form.digest(digester).hex()).hex();
    }
}
