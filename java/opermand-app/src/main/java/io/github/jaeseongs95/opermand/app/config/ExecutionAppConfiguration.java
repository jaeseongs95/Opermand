package io.github.jaeseongs95.opermand.app.config;

import java.time.Clock;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;

import io.github.jaeseongs95.opermand.app.admission.AdmissionGate;
import io.github.jaeseongs95.opermand.app.admission.IntakeRateLimiter;
import io.github.jaeseongs95.opermand.app.admission.RequestAdmission;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactPayloadStore;
import io.github.jaeseongs95.opermand.app.artifact.ArtifactRegistry;
import io.github.jaeseongs95.opermand.app.artifact.StagingTimes;
import io.github.jaeseongs95.opermand.app.attachment.OperationAttachmentPreparer;
import io.github.jaeseongs95.opermand.app.audit.AuditLog;
import io.github.jaeseongs95.opermand.app.capacity.ConcurrencyLimitsSource;
import io.github.jaeseongs95.opermand.app.desktop.DesktopLeaseService;
import io.github.jaeseongs95.opermand.app.event.ChangeWaiters;
import io.github.jaeseongs95.opermand.app.event.OperationEvents;
import io.github.jaeseongs95.opermand.app.execution.CommandOperationRunner;
import io.github.jaeseongs95.opermand.app.execution.CommandOutputWriter;
import io.github.jaeseongs95.opermand.app.execution.DispatchChecks;
import io.github.jaeseongs95.opermand.app.execution.DispatchTrigger;
import io.github.jaeseongs95.opermand.app.execution.DownloadOperationRunner;
import io.github.jaeseongs95.opermand.app.execution.ExecutionDispatcher;
import io.github.jaeseongs95.opermand.app.execution.OperationRunner;
import io.github.jaeseongs95.opermand.app.execution.RunTargets;
import io.github.jaeseongs95.opermand.app.execution.SourceOperationRunner;
import io.github.jaeseongs95.opermand.app.execution.SourcePlanRegistry;
import io.github.jaeseongs95.opermand.app.execution.UploadOperationRunner;
import io.github.jaeseongs95.opermand.app.file.DirectTransferService;
import io.github.jaeseongs95.opermand.app.file.DownloadService;
import io.github.jaeseongs95.opermand.app.file.OperationUploadAdmission;
import io.github.jaeseongs95.opermand.app.file.StagedFileService;
import io.github.jaeseongs95.opermand.app.file.TransferOutcomes;
import io.github.jaeseongs95.opermand.app.file.UploadAdmission;
import io.github.jaeseongs95.opermand.app.file.UploadService;
import io.github.jaeseongs95.opermand.app.history.ExecutionTimelineStore;
import io.github.jaeseongs95.opermand.app.journal.ClaimStore;
import io.github.jaeseongs95.opermand.app.journal.OperationJournal;
import io.github.jaeseongs95.opermand.app.journal.OperationQueueView;
import io.github.jaeseongs95.opermand.app.journal.RestartRecovery;
import io.github.jaeseongs95.opermand.app.maintenance.MaintenanceStore;
import io.github.jaeseongs95.opermand.app.lifecycle.StartupStep;
import io.github.jaeseongs95.opermand.app.operation.ApprovalJudge;
import io.github.jaeseongs95.opermand.app.operation.AuditGate;
import io.github.jaeseongs95.opermand.app.operation.CurrentTargets;
import io.github.jaeseongs95.opermand.app.operation.ExpiryTimers;
import io.github.jaeseongs95.opermand.app.operation.MaintenanceView;
import io.github.jaeseongs95.opermand.app.operation.OperationExpiry;
import io.github.jaeseongs95.opermand.app.operation.OperationIntake;
import io.github.jaeseongs95.opermand.app.operation.OperationWrites;
import io.github.jaeseongs95.opermand.app.operation.OperationsService;
import io.github.jaeseongs95.opermand.app.operation.OutcomeAudit;
import io.github.jaeseongs95.opermand.app.operation.OwnerReconciliationService;
import io.github.jaeseongs95.opermand.app.operation.ReadCommandService;
import io.github.jaeseongs95.opermand.app.operation.RunningExecutions;
import io.github.jaeseongs95.opermand.app.operation.TerminalNotifier;
import io.github.jaeseongs95.opermand.app.operation.TerminalOperationListener;
import io.github.jaeseongs95.opermand.app.output.OutputManifestStore;
import io.github.jaeseongs95.opermand.app.output.OutputPayloadStore;
import io.github.jaeseongs95.opermand.app.policy.CommandPolicyStore;
import io.github.jaeseongs95.opermand.app.recovery.SettlementRecovery;
import io.github.jaeseongs95.opermand.app.recovery.StartupRecovery;
import io.github.jaeseongs95.opermand.app.remote.ExecutionLimits;
import io.github.jaeseongs95.opermand.app.remote.RemoteExecutor;
import io.github.jaeseongs95.opermand.app.storage.ReapGate;
import io.github.jaeseongs95.opermand.app.target.TargetPlatform;
import io.github.jaeseongs95.opermand.app.target.TargetPlatformRegistry;
import io.github.jaeseongs95.opermand.app.target.TargetSource;
import io.github.jaeseongs95.opermand.domain.approval.ApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.command.RuleApprovalPolicy;
import io.github.jaeseongs95.opermand.domain.id.Digester;
import io.github.jaeseongs95.opermand.domain.id.OperationIdGenerator;
import io.github.jaeseongs95.opermand.domain.redact.OutputRedactor;
import io.github.jaeseongs95.opermand.domain.schedule.AdmissionLimits;
import io.github.jaeseongs95.opermand.domain.schedule.OperationScheduler;
import tools.jackson.databind.json.JsonMapper;

/** Explicit bean registrations for execution, intake, recovery, events, and target-platform wiring. */
@Configuration(proxyBeanMethods = false)
public class ExecutionAppConfiguration {

    // --- target platform registry ---

    @Bean
    public TargetPlatformRegistry targetPlatformRegistry(List<TargetPlatform> platforms) {
        return new TargetPlatformRegistry(platforms);
    }

    // --- events & admission ---

    @Bean
    public OperationEvents operationEvents(ApplicationEventPublisher publisher) {
        return new OperationEvents(publisher);
    }

    @Bean
    public ChangeWaiters changeWaiters(TaskScheduler scheduler, ConcurrencyLimitsSource limitsSource, Clock clock) {
        return new ChangeWaiters(scheduler, limitsSource, clock);
    }

    @Bean
    public AdmissionGate admissionGate() {
        return new AdmissionGate();
    }

    @Bean
    public IntakeRateLimiter intakeRateLimiter(Clock clock) {
        return new IntakeRateLimiter(clock);
    }

    @Bean
    public RequestAdmission requestAdmission(AdmissionLimits limits, TaskScheduler scheduler, Clock clock) {
        return new RequestAdmission(limits, scheduler, clock);
    }

    // --- operations ---

    @Bean
    public ApprovalJudge approvalJudge(
        CommandPolicyStore policies,
        TargetPlatformRegistry platforms,
        RuleApprovalPolicy rules
    ) {
        return new ApprovalJudge(policies, platforms, rules);
    }

    @Bean
    public AuditGate auditGate(AuditLog audit) {
        return new AuditGate(audit);
    }

    @Bean
    public CurrentTargets currentTargets(TargetSource targets) {
        return new CurrentTargets(targets);
    }

    @Bean
    public MaintenanceView maintenanceView(MaintenanceStore store) {
        return new MaintenanceView(store);
    }

    @Bean
    public RunningExecutions runningExecutions() {
        return new RunningExecutions();
    }

    @Bean
    public TerminalNotifier terminalNotifier(ObjectProvider<TerminalOperationListener> listeners) {
        return new TerminalNotifier(listeners);
    }

    @Bean
    public OutcomeAudit outcomeAudit(AuditGate audit, OperationJournal journal, Clock clock, PlatformTransactionManager tx) {
        return new OutcomeAudit(audit, journal, clock, tx);
    }

    @Bean
    public OperationExpiry operationExpiry(
        OperationJournal journal,
        OperationEvents events,
        TerminalNotifier terminal,
        OutcomeAudit outcomes,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new OperationExpiry(journal, events, terminal, outcomes, clock, tx);
    }

    @Bean
    public ExpiryTimers expiryTimers(TaskScheduler scheduler, OperationExpiry expiry) {
        return new ExpiryTimers(scheduler, expiry);
    }

    @Bean
    public OperationWrites operationWrites(
        OperationJournal journal,
        OperationEvents events,
        TerminalNotifier terminal,
        ExpiryTimers timers,
        OperationAttachmentPreparer attachments,
        PlatformTransactionManager tx
    ) {
        return new OperationWrites(journal, events, terminal, timers, attachments, tx);
    }

    @Bean
    public OperationIntake operationIntake(
        OperationJournal journal,
        OperationQueueView queueView,
        MaintenanceView maintenance,
        CurrentTargets targets,
        ApprovalPolicy approvalPolicy,
        ApprovalJudge judge,
        OperationIdGenerator ids,
        OperationScheduler scheduler,
        ConcurrencyLimitsSource limitsSource,
        AdmissionGate gate,
        AuditGate audit,
        OutcomeAudit outcomes,
        OperationWrites writes,
        OperationAttachmentPreparer attachments,
        IntakeRateLimiter rateLimiter,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new OperationIntake(
            journal, queueView, maintenance, targets, approvalPolicy, judge, ids, scheduler,
            limitsSource, gate, audit, outcomes, writes, attachments, rateLimiter, clock, tx
        );
    }

    @Bean
    public OperationsService operationsService(
        OperationJournal journal,
        CurrentTargets targets,
        ChangeWaiters waiters,
        RunningExecutions running,
        OperationWrites writes,
        OutcomeAudit outcomes,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new OperationsService(journal, targets, waiters, running, writes, outcomes, clock, tx);
    }

    @Bean
    public OwnerReconciliationService ownerReconciliationService(
        OperationJournal journal,
        OperationQueueView queueView,
        ConcurrencyLimitsSource limitsSource,
        OperationWrites writes,
        AuditLog auditLog,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new OwnerReconciliationService(journal, queueView, limitsSource, writes, auditLog, clock, tx);
    }

    @Bean
    public ReadCommandService readCommandService(
        CurrentTargets targets,
        TargetPlatformRegistry platforms,
        OperationIntake intake,
        OperationsService operations,
        Digester digester,
        Clock clock
    ) {
        return new ReadCommandService(targets, platforms, intake, operations, digester, clock);
    }

    // --- file admission & direct transfer ---

    @Bean
    public OperationUploadAdmission operationUploadAdmission(RequestAdmission entrance, OperationIntake intake) {
        return new OperationUploadAdmission(entrance, intake);
    }

    @Bean
    public DirectTransferService directTransferService(
        ArtifactRegistry registry,
        ArtifactPayloadStore payloads,
        MaintenanceStore maintenance,
        CurrentTargets targets,
        TargetPlatformRegistry platforms,
        StagingTimes times,
        Digester digester,
        OperationIdGenerator operationIds,
        Clock clock,
        ObjectProvider<UploadAdmission> admissionProvider,
        ObjectProvider<OperationJournal> journalProvider,
        PlatformTransactionManager tx
    ) {
        return new DirectTransferService(
            registry, payloads, maintenance, targets, platforms, times, digester,
            operationIds, clock, admissionProvider, journalProvider, tx
        );
    }

    // --- execution & dispatch ---

    @Bean
    public RunTargets runTargets(TargetSource targets) {
        return new RunTargets(targets);
    }

    @Bean
    public CommandOutputWriter commandOutputWriter(
        OutputManifestStore manifests,
        OutputPayloadStore payloads,
        OutputRedactor redactor,
        JsonMapper json,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new CommandOutputWriter(manifests, payloads, redactor, json, clock, tx);
    }

    @Bean
    public SourcePlanRegistry sourcePlanRegistry(ApprovalPolicy policy) {
        return new SourcePlanRegistry(policy);
    }

    @Bean
    public CommandOperationRunner commandOperationRunner(
        RemoteExecutor executor,
        TargetSource targets,
        TargetPlatformRegistry platforms,
        CommandOutputWriter outputs,
        ExecutionLimits limits
    ) {
        return new CommandOperationRunner(executor, targets, platforms, outputs, limits);
    }

    @Bean
    public SourceOperationRunner sourceOperationRunner(
        RemoteExecutor executor,
        TargetSource targets,
        TargetPlatformRegistry platforms,
        CommandOutputWriter outputs,
        ExecutionLimits limits,
        SourcePlanRegistry plans,
        Digester digester,
        JsonMapper json
    ) {
        return new SourceOperationRunner(executor, targets, platforms, outputs, limits, plans, digester, json);
    }

    @Bean
    public UploadOperationRunner uploadOperationRunner(UploadService uploads, RunTargets targets) {
        return new UploadOperationRunner(uploads, targets);
    }

    @Bean
    public DownloadOperationRunner downloadOperationRunner(
        DownloadService downloads,
        RunTargets targets,
        TransferOutcomes outcomes
    ) {
        return new DownloadOperationRunner(downloads, targets, outcomes);
    }

    @Bean
    public DispatchChecks dispatchChecks(
        OperationJournal journal,
        TargetSource targets,
        MaintenanceView maintenance,
        ApprovalPolicy approvalPolicy,
        ApprovalJudge judge,
        AuditGate audit,
        OperationEvents events,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new DispatchChecks(journal, targets, maintenance, approvalPolicy, judge, audit, events, clock, tx);
    }

    @Bean
    public ExecutionDispatcher executionDispatcher(
        OperationJournal journal,
        OperationQueueView queueView,
        ClaimStore claims,
        OperationScheduler scheduler,
        ConcurrencyLimitsSource limitsSource,
        OperationExpiry expiry,
        OperationWrites writes,
        OutcomeAudit outcomes,
        OperationEvents events,
        RunningExecutions running,
        DispatchChecks checks,
        ExecutionTimelineStore timelines,
        TaskExecutor executor,
        Clock clock,
        List<OperationRunner> operationRunners,
        ObjectProvider<ExpiryTimers> expiryTimersProvider,
        PlatformTransactionManager tx
    ) {
        return new ExecutionDispatcher(
            journal, queueView, claims, scheduler, limitsSource, expiry, writes, outcomes,
            events, running, checks, timelines, executor, clock, operationRunners, expiryTimersProvider, tx
        );
    }

    @Bean
    public DispatchTrigger dispatchTrigger(ExecutionDispatcher dispatcher) {
        return new DispatchTrigger(dispatcher);
    }

    // --- recovery ---

    @Bean
    public SettlementRecovery settlementRecovery(
        StagedFileService staged,
        ArtifactRegistry registry,
        OperationJournal journal,
        TerminalNotifier terminal,
        ReapGate gate,
        Clock clock,
        PlatformTransactionManager tx
    ) {
        return new SettlementRecovery(staged, registry, journal, terminal, gate, clock, tx);
    }

    @Bean
    @Order(StartupStep.JOURNAL)
    public StartupRecovery startupRecovery(
        RestartRecovery recovery,
        OperationQueueView queueView,
        OperationEvents events,
        TerminalNotifier terminal,
        SettlementRecovery settlements,
        ExpiryTimers timers,
        ExecutionDispatcher dispatcher,
        ConcurrencyLimitsSource limitsSource,
        Clock clock,
        ObjectProvider<DesktopLeaseService> desktopLeases,
        PlatformTransactionManager tx
    ) {
        return new StartupRecovery(
            recovery, queueView, events, terminal, settlements, timers,
            dispatcher, limitsSource, clock, desktopLeases, tx
        );
    }
}
