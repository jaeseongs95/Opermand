package io.github.jaeseongs95.opermand.store.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jdbc.core.JdbcAggregateOperations;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.github.jaeseongs95.opermand.domain.command.CommandNames;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.PolicyName;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.RuleLookup;
import io.github.jaeseongs95.opermand.domain.command.SourceContract;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.command.WindowsPolicyName;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.TargetConnection;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.store.StoreTest;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

@VeridgerKind("INT")
@StoreTest
@Import(JdbcCommandPolicyStoreTest.PolicyTestConfig.class)
@org.junit.jupiter.api.parallel.ResourceLock("store-db")
class JdbcCommandPolicyStoreTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class PolicyTestConfig {
        @Bean
        PolicyMapper policyMapper() {
            return new PolicyMapper();
        }

        @Bean
        JdbcCommandPolicyStore jdbcCommandPolicyStore(
            CommandPolicyRowRepository policies,
            PolicyRuleRowRepository rules,
            PolicyNameRowRepository names,
            JdbcAggregateOperations aggregates,
            PolicyMapper mapper,
            JdbcOperations jdbcOperations
        ) {
            return new JdbcCommandPolicyStore(policies, rules, names, aggregates, mapper, jdbcOperations);
        }
    }

    private static final long WAIT_SECONDS = 30;

    private final JdbcCommandPolicyStore store;
    private final JdbcTemplate jdbc;
    private final CommandPolicyRowRepository policies;
    private final PolicyRuleRowRepository rules;
    private final PolicyNameRowRepository names;
    private final JdbcAggregateOperations aggregates;
    private final PolicyMapper mapper;

    JdbcCommandPolicyStoreTest(
        JdbcCommandPolicyStore store,
        JdbcTemplate jdbc,
        CommandPolicyRowRepository policies,
        PolicyRuleRowRepository rules,
        PolicyNameRowRepository names,
        JdbcAggregateOperations aggregates,
        PolicyMapper mapper
    ) {
        this.store = store;
        this.jdbc = jdbc;
        this.policies = policies;
        this.rules = rules;
        this.names = names;
        this.aggregates = aggregates;
        this.mapper = mapper;
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0749")
    @Test
    @DisplayName("S2-DB-08: a fresh installation has the empty policy at revision 0")
    void aFreshInstallationHasTheEmptyPolicy() {
        PolicySnapshot snapshot = store.current();

        assertThat(snapshot.revision()).isZero();
        assertThat(snapshot.document()).isEqualTo(CommandPolicyDocument.empty());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0750")
    @Test
    @DisplayName("S2-DB-08: a replaced policy is read back equal (names with their order, Windows names) at the next revision")
    void aReplacedPolicyIsReadBackEqual() {
        CommandPolicyDocument document = new CommandPolicyDocument(List.of(linuxRule("alpha", 'a', List.of("ls", "cat", "df"), List.of("rm")),
            betaWindowsRule(List.of("powershell.exe", "Get-ChildItem.exe"))));

        PolicySnapshot returned = store.replace(document, 0);
        PolicySnapshot read = store.current();

        assertThat(returned).isEqualTo(new PolicySnapshot(1, document));
        assertThat(read).isEqualTo(new PolicySnapshot(1, document));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0751")
    @Test
    @DisplayName("S2-DB-08: a replace with a stale expected revision is refused and changes nothing")
    void aStaleReplaceIsRefused() {
        CommandPolicyDocument first = new CommandPolicyDocument(List.of(linuxRule("alpha", 'a', List.of("ls"), List.of())));
        store.replace(first, 0);

        // the caller that is told the revision moved reads the policy again and decides again; it must be able to tell that from any other refusal.
        assertThatThrownBy(() -> store.replace(CommandPolicyDocument.empty(), 0)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT));
        assertThatThrownBy(() -> store.replace(CommandPolicyDocument.empty(), 5)).isInstanceOfSatisfying(RequestRefusedException.class,
            e -> assertThat(e.code()).isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT));

        assertThat(store.current()).isEqualTo(new PolicySnapshot(1, first));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0752")
    @Test
    @DisplayName("S2-DB-08: a second replace removes the child rows of the rules that are gone")
    void aSecondReplaceRemovesTheOldChildRows() {
        store.replace(new CommandPolicyDocument(List.of(linuxRule("alpha", 'a', List.of("ls", "cat"), List.of("rm")),
            linuxRule("gamma", 'c', List.of("df"), List.of()))), 0);
        CommandPolicyDocument second = new CommandPolicyDocument(List.of(linuxRule("gamma", 'c', List.of("uptime"), List.of())));

        store.replace(second, 1);

        assertThat(store.current()).isEqualTo(new PolicySnapshot(2, second));
        assertThat(count("command_policy_rule")).isEqualTo(1);
        assertThat(count("command_policy_name")).isEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0753")
    @Test
    @DisplayName("targetPolicy reads a single target with monotonic rule_revision (preserved on unchanged, incremented on add/change/re-add)")
    void targetPolicyTracksMonotonicPerTargetRuleRevision() {
        TargetId alphaId = new TargetId("alpha");
        TargetId betaId = new TargetId("beta");
        assertThat(store.targetPolicy(alphaId)).isEqualTo(TargetPolicy.none());

        TargetRule alpha1 = linuxRule("alpha", 'a', List.of("ls"), List.of());
        TargetRule beta1 = betaWindowsRule(List.of("powershell.exe"));
        store.replace(new CommandPolicyDocument(List.of(alpha1, beta1)), 0);
        assertThat(store.targetPolicy(alphaId)).isEqualTo(new TargetPolicy(1L, new RuleLookup.Rule(alpha1)));
        assertThat(store.targetPolicy(betaId)).isEqualTo(new TargetPolicy(1L, new RuleLookup.Rule(beta1)));

        // Change only beta -> alpha stays at 1, beta advances to 2
        TargetRule beta2 = betaWindowsRule(List.of("powershell.exe", "whoami.exe"));
        store.replace(new CommandPolicyDocument(List.of(alpha1, beta2)), 1);
        assertThat(store.targetPolicy(alphaId)).isEqualTo(new TargetPolicy(1L, new RuleLookup.Rule(alpha1)));
        assertThat(store.targetPolicy(betaId)).isEqualTo(new TargetPolicy(2L, new RuleLookup.Rule(beta2)));

        // Change only alpha -> alpha advances to 3, beta stays at 2
        TargetRule alpha2 = linuxRule("alpha", 'a', List.of("ls", "cat"), List.of());
        store.replace(new CommandPolicyDocument(List.of(alpha2, beta2)), 2);
        assertThat(store.targetPolicy(alphaId)).isEqualTo(new TargetPolicy(3L, new RuleLookup.Rule(alpha2)));
        assertThat(store.targetPolicy(betaId)).isEqualTo(new TargetPolicy(2L, new RuleLookup.Rule(beta2)));

        // Delete alpha -> alpha returns TargetPolicy.none(), beta stays at 2
        store.replace(new CommandPolicyDocument(List.of(beta2)), 3);
        assertThat(store.targetPolicy(alphaId)).isEqualTo(TargetPolicy.none());
        assertThat(store.targetPolicy(betaId)).isEqualTo(new TargetPolicy(2L, new RuleLookup.Rule(beta2)));

        // Re-add alpha with identical content -> alpha advances to 5, beta stays at 2
        store.replace(new CommandPolicyDocument(List.of(alpha2, beta2)), 4);
        assertThat(store.targetPolicy(alphaId)).isEqualTo(new TargetPolicy(5L, new RuleLookup.Rule(alpha2)));
        assertThat(store.targetPolicy(betaId)).isEqualTo(new TargetPolicy(2L, new RuleLookup.Rule(beta2)));
        assertThat(store.current()).isEqualTo(new PolicySnapshot(5L, new CommandPolicyDocument(List.of(alpha2, beta2))));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0754")
    @Test
    @DisplayName("five-arg constructor without JdbcOperations persists and clears policy rows via JdbcAggregateOperations fallback")
    void fiveArgConstructorReplacesPolicyViaAggregateInsertFallback() {
        JdbcCommandPolicyStore fallbackStore = new JdbcCommandPolicyStore(policies, rules, names, aggregates, mapper);
        TargetRule alpha = linuxRule("alpha", 'a', List.of("ls", "cat"), List.of("rm"));
        TargetRule beta = betaWindowsRule(List.of("powershell.exe"));
        CommandPolicyDocument document = new CommandPolicyDocument(List.of(alpha, beta));

        PolicySnapshot saved = fallbackStore.replace(document, 0);
        assertThat(saved).isEqualTo(new PolicySnapshot(1L, document));
        assertThat(fallbackStore.current()).isEqualTo(new PolicySnapshot(1L, document));
        assertThat(fallbackStore.targetPolicy(new TargetId("alpha"))).isEqualTo(new TargetPolicy(1L, new RuleLookup.Rule(alpha)));
        assertThat(fallbackStore.targetPolicy(new TargetId("beta"))).isEqualTo(new TargetPolicy(1L, new RuleLookup.Rule(beta)));
        assertThat(count("command_policy_rule")).isEqualTo(2);
        assertThat(count("command_policy_name")).isEqualTo(4);

        PolicySnapshot cleared = fallbackStore.replace(CommandPolicyDocument.empty(), 1L);
        assertThat(cleared).isEqualTo(new PolicySnapshot(2L, CommandPolicyDocument.empty()));
        assertThat(fallbackStore.current()).isEqualTo(new PolicySnapshot(2L, CommandPolicyDocument.empty()));
        assertThat(count("command_policy_rule")).isZero();
        assertThat(count("command_policy_name")).isZero();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0755")
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("S2-DB-08: two replaces with the same expected revision succeed once; the loser is refused and the child tables hold the winner only")
    void theSameExpectedRevisionWinsOnce() throws Exception {
        CommandPolicyDocument documentA = new CommandPolicyDocument(List.of(linuxRule("alpha", 'a', List.of("ls", "cat"), List.of("rm"))));
        CommandPolicyDocument documentB = new CommandPolicyDocument(List.of(linuxRule("beta", 'b', List.of("df"), List.of())));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            try {
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Throwable> resultA = pool.submit(attempt(barrier, documentA));
                Future<Throwable> resultB = pool.submit(attempt(barrier, documentB));
                Throwable failureA = resultA.get(WAIT_SECONDS, TimeUnit.SECONDS);
                Throwable failureB = resultB.get(WAIT_SECONDS, TimeUnit.SECONDS);

                assertThat(List.of(failureA == null, failureB == null)).containsExactlyInAnyOrder(true, false);
                Throwable loser = failureA == null ? failureB : failureA;
                assertThat(loser).isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.POLICY_REVISION_CONFLICT));
                CommandPolicyDocument winner = failureA == null ? documentA : documentB;
                assertThat(store.current()).isEqualTo(new PolicySnapshot(1, winner));
                assertThat(count("command_policy_rule")).isEqualTo(1);
                assertThat(count("command_policy_name")).isEqualTo(winner.targets().getFirst().commands().names().size() + winner.targets().getFirst().deniedCommands().names().size());
            } finally {
                pool.shutdownNow();
            }
        } finally {
            jdbc.update("DELETE FROM command_policy_name");
            jdbc.update("DELETE FROM command_policy_rule");
            jdbc.update("UPDATE command_policy SET revision = 0 WHERE id = 1");
        }
    }

    private Callable<Throwable> attempt(CyclicBarrier barrier, CommandPolicyDocument document) {
        return () -> {
            barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
            return catchThrowable(() -> store.replace(document, 0));
        };
    }

    private Integer count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private TargetRule linuxRule(String id, char revision, List<String> allowed, List<String> denied) {
        return new TargetRule(new TargetId(id), TargetConnection.of(String.valueOf(revision).repeat(64)), new ProfileAlias(id + "-write"), TargetOs.LINUX,
            new CommandNames(linuxNames(allowed)), new CommandNames(linuxNames(denied)), Toggle.OFF, Toggle.OFF, Toggle.ON, Toggle.OFF, SourceContract.PYTHON_SOURCE_V1);
    }

    private TargetRule betaWindowsRule(List<String> allowed) {
        List<PolicyName> names = allowed.stream().<PolicyName>map(WindowsPolicyName::new).toList();
        return new TargetRule(new TargetId("beta"), TargetConnection.of("b".repeat(64)), new ProfileAlias("beta-write"), TargetOs.WINDOWS,
            new CommandNames(names), CommandNames.none(), Toggle.ON, Toggle.ON, Toggle.OFF, Toggle.ON, SourceContract.NONE);
    }

    private List<PolicyName> linuxNames(List<String> texts) {
        return texts.stream().<PolicyName>map(LinuxPolicyName::new).toList();
    }
}
