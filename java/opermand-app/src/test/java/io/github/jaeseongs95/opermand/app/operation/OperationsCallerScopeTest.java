package io.github.jaeseongs95.opermand.app.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.audit.AuditAction;
import io.github.jaeseongs95.opermand.app.audit.AuditEvent;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.journal.JournalInsert;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.TargetFilter;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.remote.AgentCliPlan;
import io.github.jaeseongs95.opermand.app.remote.CancelSource;
import io.github.jaeseongs95.opermand.app.remote.ElevationPlan;
import io.github.jaeseongs95.opermand.app.remote.ExecReply;
import io.github.jaeseongs95.opermand.app.remote.PathPolicyBinding;
import io.github.jaeseongs95.opermand.app.remote.PermissionSupport;
import io.github.jaeseongs95.opermand.app.remote.PreparedCommand;
import io.github.jaeseongs95.opermand.app.remote.SourceArguments;
import io.github.jaeseongs95.opermand.app.remote.WorkingDirectory;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentCliIntent;
import io.github.jaeseongs95.opermand.domain.agentcli.AgentRelease;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.approval.MaintenanceState;
import io.github.jaeseongs95.opermand.domain.capacity.Capacity;
import io.github.jaeseongs95.opermand.domain.classify.CommandClassification;
import io.github.jaeseongs95.opermand.domain.classify.VendorCommandClassifier;
import io.github.jaeseongs95.opermand.domain.command.CommandLineAnalysis;
import io.github.jaeseongs95.opermand.domain.command.CommandLineGrammar;
import io.github.jaeseongs95.opermand.domain.command.CommandPolicyDocument;
import io.github.jaeseongs95.opermand.domain.command.Completeness;
import io.github.jaeseongs95.opermand.domain.command.LinuxPolicyName;
import io.github.jaeseongs95.opermand.domain.command.NormalizedName;
import io.github.jaeseongs95.opermand.domain.command.PolicySnapshot;
import io.github.jaeseongs95.opermand.domain.command.RuleApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.command.SudoUse;
import io.github.jaeseongs95.opermand.domain.command.TargetPolicy;
import io.github.jaeseongs95.opermand.domain.command.TargetRule;
import io.github.jaeseongs95.opermand.domain.error.CapacityErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestErrorCode;
import io.github.jaeseongs95.opermand.domain.error.RequestRefusedException;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationId;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.id.OwnerId;
import io.github.jaeseongs95.opermand.domain.id.RequestKey;
import io.github.jaeseongs95.opermand.domain.id.Sha256Digester;
import io.github.jaeseongs95.opermand.domain.id.TargetId;
import io.github.jaeseongs95.opermand.domain.operation.Admission;
import io.github.jaeseongs95.opermand.domain.operation.CommandInput;
import io.github.jaeseongs95.opermand.domain.operation.ConflictKey;
import io.github.jaeseongs95.opermand.domain.operation.Deadline;
import io.github.jaeseongs95.opermand.domain.operation.Elevation;
import io.github.jaeseongs95.opermand.domain.operation.NewOperation;
import io.github.jaeseongs95.opermand.domain.operation.Operation;
import io.github.jaeseongs95.opermand.domain.operation.OperationEvent;
import io.github.jaeseongs95.opermand.domain.operation.OperationState;
import io.github.jaeseongs95.opermand.domain.operation.StateCounts;
import io.github.jaeseongs95.opermand.domain.path.PathSyntax;
import io.github.jaeseongs95.opermand.domain.schedule.ConcurrencyLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import io.github.jaeseongs95.opermand.domain.schedule.SchedulingView;
import io.github.jaeseongs95.opermand.domain.target.AccessMode;
import io.github.jaeseongs95.opermand.domain.target.AuthMethod;
import io.github.jaeseongs95.opermand.domain.target.CapacityOverride;
import io.github.jaeseongs95.opermand.domain.target.ConnectionProfile;
import io.github.jaeseongs95.opermand.domain.target.DesktopSettings;
import io.github.jaeseongs95.opermand.domain.target.ProfileAlias;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTarget;
import io.github.jaeseongs95.opermand.domain.target.ResolvedTargets;
import io.github.jaeseongs95.opermand.domain.target.Setting;
import io.github.jaeseongs95.opermand.domain.target.SourceRuntime;
import io.github.jaeseongs95.opermand.domain.target.Target;
import io.github.jaeseongs95.opermand.domain.target.TargetCapabilities;
import io.github.jaeseongs95.opermand.domain.target.TargetDisplayName;
import io.github.jaeseongs95.opermand.domain.target.TargetOs;
import io.github.jaeseongs95.opermand.domain.target.Toggle;
import io.github.jaeseongs95.opermand.domain.target.TtyMode;
import io.github.jaeseongs95.opermand.domain.target.WindowsRuntime;
import io.github.jaeseongs95.opermand.domain.text.CommandText;
import io.github.jaeseongs95.opermand.domain.text.SourceText;
import io.github.jaeseongs95.opermand.domain.text.Utf8Text;

class OperationsCallerScopeTest {

    private static final Digester DIGESTER = new Sha256Digester();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private static final TargetId TARGET_ID = new TargetId("alpha");
    private static final ProfileAlias READ = new ProfileAlias("ro");
    private static final ProfileAlias WRITE = new ProfileAlias("rw");

    private static final class InMemoryJournal implements OperationJournal {
        private final Map<OperationId, Operation> byId = new ConcurrentHashMap<>();
        private final Map<RequestKey, OperationId> byKey = new ConcurrentHashMap<>();
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission) {
            return accept(spec, admission, new OperationId(String.format("%048d", seq.incrementAndGet())), CLOCK.instant(), () -> { });
        }

        @Override
        public JournalInsert accept(NewOperation spec, Admission admission, OperationId id, Instant at, Runnable beforeInsert) {
            OperationId existingId = byKey.get(spec.requestKey());
            if (existingId != null) {
                return new JournalInsert.Existing(byId.get(existingId));
            }
            beforeInsert.run();
            Operation created = Operation.admit(spec, id, at, admission);
            byId.put(id, created);
            byKey.put(spec.requestKey(), id);
            return new JournalInsert.Inserted(created);
        }

        @Override
        public Optional<Operation> find(OperationId id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public Optional<Operation> findByRequestKey(RequestKey key) {
            OperationId id = byKey.get(key);
            return id == null ? Optional.empty() : Optional.ofNullable(byId.get(id));
        }

        @Override
        public Operation save(Operation next, long expectedVersion) {
            return save(next, expectedVersion, () -> { });
        }

        @Override
        public Operation save(Operation next, long expectedVersion, Runnable beforeWrite) {
            beforeWrite.run();
            byId.put(next.id(), next);
            return next;
        }

        @Override
        public List<OperationEvent> events(OperationId id) {
            return List.of();
        }
    }

    private static ResolvedTarget target() {
        ConnectionProfile ro = new ConnectionProfile("10.0.0.1", 22, "ops", Setting.given("SHA256:test-host-key"), Setting.unset(),
            AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_ONLY, TtyMode.NO_TTY);
        ConnectionProfile rw = new ConnectionProfile("10.0.0.1", 22, "ops", Setting.given("SHA256:test-host-key"), Setting.unset(),
            AuthMethod.KEY, Setting.unset(), Setting.unset(), AccessMode.READ_WRITE, TtyMode.NO_TTY);
        Target target = new Target(TARGET_ID, new TargetDisplayName("Alpha"), READ, WRITE, new ProfileAlias("r1"),
            Toggle.ON, TargetOs.LINUX, WindowsRuntime.none(),
            new CapacityOverride.Inherited(), new CapacityOverride.Inherited(), new DesktopSettings.NoDesktop());
        return ResolvedTarget.of(target, ro, rw, DIGESTER);
    }

    private static TargetPlatform platform(TargetOs os) {
        VendorCommandClassifier classifier = new VendorCommandClassifier();
        return new TargetPlatform() {
            @Override
            public TargetOs os() {
                return os;
            }

            @Override
            public PathSyntax pathSyntax() {
                return os == TargetOs.WINDOWS ? PathSyntax.WINDOWS : PathSyntax.POSIX;
            }

            @Override
            public TargetCapabilities capabilities(Target target) {
                return target.capabilities();
            }

            @Override
            public CommandClassification classify(CommandText command) {
                return classifier.classify(command);
            }

            @Override
            public CommandLineGrammar commandLineGrammar() {
                return new CommandLineGrammar() {
                    @Override
                    public CommandLineAnalysis analyze(CommandText command) {
                        return new CommandLineAnalysis(List.of(), Completeness.INCOMPLETE, SudoUse.NO_SUDO);
                    }

                    @Override
                    public NormalizedName normalize(String proposedName) {
                        return new NormalizedName.Accepted(new LinuxPolicyName(proposedName));
                    }

                    @Override
                    public TargetOs platform() {
                        return TargetOs.LINUX;
                    }
                };
            }

            @Override
            public boolean deniesName(TargetRule rule, CommandText command) {
                return false;
            }

            @Override
            public PreparedCommand prepareCommand(CommandText command, WorkingDirectory workdir) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PreparedCommand prepareSource(SourceText source, SourceArguments args, WorkingDirectory workdir, SourceRuntime runtime, Elevation elevation) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PathPolicyBinding pathPolicy(Target target) {
                throw new IllegalStateException("unused");
            }

            @Override
            public PermissionSupport permissionSupport() {
                throw new IllegalStateException("unused");
            }

            @Override
            public ElevationPlan elevationPlan() {
                throw new IllegalStateException("unused");
            }

            @Override
            public AgentCliPlan agentCliPlan(AgentCliIntent intent, AgentRelease release) {
                throw new IllegalStateException("unused");
            }

            @Override
            public ExecReply execReply() {
                return ExecReply.AWAITED;
            }
        };
    }

    @Test
    @DisplayName("SSH_PORTAL-D-0074, D-0081 & D-0075: intake tags createdBy and rate-limits bursts; OperationsService enforces caller scoping; ReadCommandService blocks sensitive files")
    void enforcesCallerScopeRateLimitAndSensitiveReadGuard() throws Exception {
        ResolvedTarget resolved = target();
        TargetSource targetSource = new ResolvedTargets(List.of(resolved))::lookup;
        CurrentTargets currentTargets = new CurrentTargets(targetSource);
        TargetPlatformRegistry platforms = new TargetPlatformRegistry(List.of(platform(TargetOs.LINUX), platform(TargetOs.WINDOWS)));
        CommandPolicyStore policyStore = new CommandPolicyStore() {
            @Override
            public PolicySnapshot current() {
                return new PolicySnapshot(0L, CommandPolicyDocument.empty());
            }

            @Override
            public TargetPolicy targetPolicy(TargetId targetId) {
                return TargetPolicy.none();
            }

            @Override
            public PolicySnapshot replace(CommandPolicyDocument next, long expectedRevision) {
                return new PolicySnapshot(expectedRevision + 1, next);
            }
        };
        ApprovalJudge judge = new ApprovalJudge(policyStore, platforms, new RuleApprovalPolicy());
        InMemoryJournal journal = new InMemoryJournal();
        OperationQueueView queueView = new OperationQueueView() {
            @Override
            public StateCounts counts() {
                return StateCounts.none();
            }

            @Override
            public SchedulingView schedulingView(ConcurrencyLimits limits, Instant now, int limit) {
                return new SchedulingView(List.of(), 0, Map.of(), 0, Map.of(), Set.of(), limits, now);
            }

            @Override
            public List<Operation> inStates(Set<OperationState> states, TargetFilter filter, int limit) {
                return List.of();
            }
        };
        List<AuditEvent> audits = new ArrayList<>();
        AuditLog auditLog = audits::add;
        AuditGate auditGate = new AuditGate(auditLog);
        OutcomeAudit outcomeAudit = new OutcomeAudit(auditGate, journal, CLOCK);
        SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
        OperationWrites writes = new OperationWrites(
            journal,
            new OperationEvents(ev -> { }),
            new TerminalNotifier(null) {
                @Override
                public void ended(Operation op) {
                }
            },
            new ExpiryTimers(scheduler, null));

        IntakeRateLimiter tightLimiter = new IntakeRateLimiter(CLOCK, 1, Duration.ofSeconds(1));
        OperationIntake intake = new OperationIntake(
            journal,
            queueView,
            new MaintenanceView(null) {
                @Override
                public MaintenanceState state() {
                    return new MaintenanceState.Open();
                }
            },
            currentTargets,
            new ApprovalPolicy(new Capacity(100)),
            judge,
            new OperationIdGenerator(new SecureRandom()),
            new OperationScheduler(),
            ConcurrencyLimits.defaults(),
            new AdmissionGate(),
            auditGate,
            outcomeAudit,
            writes,
            tightLimiter,
            CLOCK
        );

        OwnerId alice = new OwnerId("alice");
        OwnerId bob = new OwnerId("bob");
        NewOperation aliceSpec = NewOperation.of(
            DIGESTER, new RequestKey("req-key-0001-0001"), alice, TARGET_ID, resolved.revision(), WRITE,
            new CommandInput(new CommandText("echo hello"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        Operation submitted = intake.submit(aliceSpec);

        assertThat(audits).anySatisfy(ev -> {
            assertThat(ev.action()).isEqualTo(AuditAction.SUBMITTED);
            assertThat(ev.note()).contains("createdBy=alice");
        });

        NewOperation secondSpec = NewOperation.of(
            DIGESTER, new RequestKey("req-key-0002-0002"), bob, TARGET_ID, resolved.revision(), WRITE,
            new CommandInput(new CommandText("echo second"), new Utf8Text(""), new Utf8Text("")),
            new ConflictKey.None(), new Deadline.None());
        assertThatThrownBy(() -> intake.submit(secondSpec))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(CapacityErrorCode.REQUEST_CAPACITY_EXCEEDED));

        OperationsService service = new OperationsService(
            journal, currentTargets, new ChangeWaiters(scheduler, ConcurrencyLimits.defaults(), CLOCK),
            new RunningExecutions(), writes, outcomeAudit, CLOCK);

        Observation aliceObs = service.observe(submitted.id(), Duration.ZERO, new CancelSource(), alice).toCompletableFuture().get();
        assertThat(aliceObs.operation().id()).isEqualTo(submitted.id());

        assertThatThrownBy(() -> service.observe(submitted.id(), Duration.ZERO, new CancelSource(), bob))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_NOT_FOUND));

        assertThatThrownBy(() -> service.cancel(submitted.id(), bob))
            .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.OPERATION_NOT_FOUND));

        Operation cancelledByOwner = service.cancel(submitted.id(), alice);
        assertThat(cancelledByOwner.state()).isEqualTo(OperationState.CANCELLED);

        ReadCommandService reads = new ReadCommandService(currentTargets, platforms, intake, service, DIGESTER, CLOCK);
        for (String blocked : List.of("cat /etc/shadow", "cat /home/ops/.ssh/id_ed25519", "cat /app/.env", "cat /etc/secrets/api")) {
            ReadCommandRequest request = new ReadCommandRequest(
                new RequestKey("read-key-" + Math.abs(blocked.hashCode()) + "-0000"), alice, TARGET_ID,
                new CommandText(blocked), new Utf8Text(""), new Utf8Text(""), Duration.ofSeconds(1));
            assertThatThrownBy(() -> reads.run(request))
                .as(blocked)
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.code()).isEqualTo(RequestErrorCode.READ_COMMAND_REQUIRES_APPROVAL));
        }
    }
}
