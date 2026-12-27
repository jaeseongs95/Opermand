package io.github.jaeseongs95.opermand.archchecks;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.io.TempDir;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * Each rule must be able to fail: it is run over classes (and files) that break it on purpose and has to name every one of them, and must not name the clean ones.
 * Without this a rule that matches nothing (a wrong owner name, a changed API) would pass the real product vacuously. Cases A-*
 */
@VeridgerKind("INT")
@TestInstance(Lifecycle.PER_CLASS)
class RuleFixturesTest {

    private static final String FIXTURES = "io.github.jaeseongs95.opermand.archchecks.fixtures";
    /** A fixture class name in a failure detail: the lower-case package segments below {@code fixtures} (for example {@code dir}, {@code cycle.alpha}, or {@code s3.ssh.exec}), then the class name. */
    private static final Pattern FIXTURE_CLASS = Pattern.compile("io\\.github\\.jaeseongs95\\.opermand\\.archchecks\\.fixtures\\.(?:[a-z]\\w*\\.)*([A-Z]\\w*)");
    private static final ModuleTable FIXTURE_TABLE = new ModuleTable(FIXTURES + ".dir", Map.of("domain", Set.of(), "app", Set.of("domain")));
    /** The stage 3 fixtures mirror the product layout (for example s3.domain.target.TargetOs, s3.app.remote.RemoteExecutor, or s3.ssh.exec), so the rules read them through a table. */
    private static final ModuleTable S3_TABLE = new ModuleTable(FIXTURES + ".s3",
        Map.of("domain", Set.of(), "app", Set.of("domain"), "store", Set.of("app", "domain"), "ssh", Set.of("app", "domain"),
            "desktop", Set.of("app", "domain"), "web", Set.of("app", "domain")));
    private static final ModuleTable DI_TABLE = new ModuleTable(FIXTURES + ".di",
        Map.of("domain", Set.of(), "app", Set.of("domain"), "store", Set.of("app", "domain"),
            "ssh", Set.of("app", "domain"), "desktop", Set.of("app", "domain"), "migrate", Set.of("store", "domain"),
            "server", Set.of("app", "domain", "store")));
    private static final ModuleTable DI_TRANSITIVE_TABLE = new ModuleTable(FIXTURES + ".di2",
        Map.of("domain", Set.of(), "app", Set.of("domain"), "store", Set.of("app", "domain"),
            "server", Set.of("app", "domain", "store")));
    private static final ModuleTable PRODUCT_TABLE = ModuleTable.product();
    private static final Set<String> NEVER_FLAGGED = Set.of("Clean", "GoodApp", "PureDomain", "Counter", "GoodAdvice", "GoodController", "Answer", "Order", "GammaUser",
        "MinaAdapter", "PlainExec", "PosixPlatform", "GoodPort", "CancelToken", "ConvertsAuditFailure", "CleanStore", "GoodSampleMcpTool",
        "DesktopRfbClientFixture", "StartupSequence", "CleanOAuthPeer", "CleanAppService", "CleanAdminEndpoint", "CleanMcpEndpoint");
    /** The sub-packages {@code alpha} and {@code beta} of this package depend on each other on purpose; {@code gamma} only uses {@code alpha}. */
    private static final String CYCLE_FIXTURES = FIXTURES + ".cycle";

    // One import for the whole class (PER_CLASS lifecycle): an instance field, not static state.
    private JavaClasses fixtures;

    @BeforeAll
    void importFixtures() {
        fixtures = new ClassFileImporter().importPackages(FIXTURES);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0344")
    @Test
    void a_out() {
        assertFlags(PortalRules.out(), "StreamsOut", "StreamsErr");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0345")
    @Test
    void a_stack() {
        assertFlags(PortalRules.stack(), "StackPrinter");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0346")
    @Test
    void a_value() {
        assertFlags(PortalRules.value(), "ValueOnField", "ValueOnMethod", "ValueOnParameter");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0347")
    @Test
    void a_env() {
        assertFlags(PortalRules.env(), "GetsEnv", "GetsProperty", "GetsProperties", "GetsInteger", "GetsBoolean");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0348")
    @Test
    void a_json() {
        assertFlags(PortalRules.json(), "NewsJacksonThree", "BuildsJacksonThree", "NewsJacksonTwo");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0349")
    @Test
    void a_string() {
        assertFlags(PortalRules.string(), "NewsStringCopy", "InternsString");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0350")
    @Test
    void a_jdbc() {
        assertFlags(PortalRules.jdbc(), "NewsJdbcTemplate", "UsesDriverManager");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0351")
    @Test
    void a_web() {
        assertThat(flagged(PortalRules.web())).contains("PlainAdvice", "LocalHandlerController", "BytesBodyController", "MapResponseController")
            .doesNotContain("GoodAdvice", "GoodController");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0352")
    @Test
    void a_util() {
        assertFlags(PortalRules.util(), "StaticOnlyHelper");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0353")
    @Test
    void a_util_theAllowListLetsAListedClassThrough() {
        assertThat(flagged(PortalRules.util(Set.of(FIXTURES + ".StaticOnlyHelper")))).doesNotContain("StaticOnlyHelper");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0354")
    @Test
    void a_dip() {
        assertFlags(PortalRules.dependencyInjection(), "GetsBean");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0355")
    @Test
    void a_encap() {
        assertFlags(PortalRules.encapsulation(), "PublicMutableField");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0356")
    @Test
    void a_lsp() {
        assertFlags(PortalRules.unsupported(), "ReadOnlyStore");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0357")
    @Test
    void a_time() {
        assertFlags(PortalRules.time(), "NowInstant", "NowLocalDate", "NowInZone", "SystemZone", "UsesDate", "UsesCalendar");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0358")
    @Test
    void a_os() {
        assertFlags(PortalRules.os(), "ReadsFileSeparator", "ReadsFileSystemSeparator");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0359")
    @Test
    void a_thread() {
        assertFlags(PortalRules.thread(), "NewsThread", "ExtendsThread", "VirtualThreads", "UsesExecutors", "NewsPool", "NewsTimer");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0360")
    @Test
    void a_process() {
        assertFlags(PortalRules.process(Set.of()), "StartsProcess", "ExecsRuntime");
        assertThat(flagged(PortalRules.process(Set.of(FIXTURES + ".StartsProcess"))))
            .as("a class on the allow list may start a process, the others may not").doesNotContain("StartsProcess").contains("ExecsRuntime");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0361")
    @Test
    void a_dir() {
        assertFlags(PortalRules.direction(FIXTURE_TABLE), "BadDomain");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0362")
    @Test
    void a_domain() {
        assertFlags(PortalRules.domain(FIXTURE_TABLE), "BadDomain", "SpringInDomain", "StereotypeInDomain");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0363")
    @Test
    void a_cycle() {
        // alpha uses beta and beta uses alpha: both classes are named; gamma uses alpha only, so it is on no cycle and is not named.
        assertFlagsAndSparesCleanClasses(PortalRules.cycles(List.of(CYCLE_FIXTURES)), "AlphaPart", "BetaPart");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0364")
    @Test
    void a_lombok() {
        assertFlags(PortalRules.lombok(), "UsesLombok");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0365")
    @Test
    void a_reflect() {
        assertFlags(PortalRules.reflect(), "SetsAccessible");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0366")
    @Test
    void a_optionalSlot() {
        assertFlagsAndSparesCleanClasses(PortalRules.optionalSlot(), "OptionalField", "OptionalParameter", "OptionalComponent");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0367")
    @Test
    void a_optionalGet() {
        assertFlagsAndSparesCleanClasses(PortalRules.optionalGet(), "GetsOptional");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0368")
    @Test
    void a_charset() {
        assertFlagsAndSparesCleanClasses(PortalRules.charset(), "GetsBytesWithDefaultCharset", "NewsStringFromBytes", "NewsStringFromByteRange",
            "NewsInputStreamReader", "NewsOutputStreamWriter");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0369")
    @Test
    void a_sleep() {
        assertFlagsAndSparesCleanClasses(PortalRules.sleep(), "SleepsMillis", "SleepsDuration");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0370")
    @Test
    @DisplayName("S3-AB-01: A-DIR names a opermand-ssh class that uses opermand-store")
    void a_dir_sshDoesNotUseStore() {
        assertFlagsAndSparesCleanClasses(PortalRules.direction(S3_TABLE), "UsesStore");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0371")
    @Test
    @DisplayName("S3-AB-02: A-MINA names the app and store classes that use org.apache.sshd and spares the opermand-ssh class that does")
    void a_mina() {
        assertFlagsAndSparesCleanClasses(PortalRules.mina(S3_TABLE), "AppUsesMina", "StoreUsesMina");
        assertThat(flagged(PortalRules.mina(S3_TABLE))).doesNotContain("MinaAdapter");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0372")
    @Test
    @DisplayName("S3-AB-03: A-NO-LOCAL-PROCESS names the opermand-ssh classes that start a local process")
    void a_noLocalProcess() {
        assertFlagsAndSparesCleanClasses(PortalRules.noLocalProcess(S3_TABLE), "StartsLocalProcess", "ExecsLocalRuntime");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0373")
    @Test
    @DisplayName("S3-AB-04: A-NO-RETRY-EXEC names the exec classes with @Retryable, RetryTemplate or @ConcurrencyLimit and a RemoteExecutor implementation outside ssh.exec")
    void a_noRetryExec() {
        assertFlagsAndSparesCleanClasses(PortalRules.noRetryExec(S3_TABLE), "RetriesExec", "RetryTemplateExec", "LimitsExec", "RetryingRemoteExecutor");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0374")
    @Test
    @DisplayName("S3-AB-05: A-NO-UOE is the rule A-LSP, which covers every module including opermand-ssh and opermand-app; it names a new UnsupportedOperationException")
    void a_noUoe_isTheRuleALsp() {
        assertFlagsAndSparesCleanClasses(PortalRules.unsupported(), "ReadOnlyStore");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0375")
    @Test
    @DisplayName("S3-AB-06: A-REMOTE-RESULT names the ports that answer with Optional, boolean or an interface that is not sealed")
    void a_remoteResult() {
        assertFlagsAndSparesCleanClasses(PortalRules.remoteResult(S3_TABLE), "OptionalLookupPort", "BooleanPort", "LooseResultPort");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0376")
    @Test
    @DisplayName("S3-AB-07: A-NO-CHARSET-DEFAULT is the rule A-CHARSET, which covers every module including opermand-ssh; it names a conversion without a Charset")
    void a_noCharsetDefault_isTheRuleACharset() {
        assertFlagsAndSparesCleanClasses(PortalRules.charset(), "GetsBytesWithDefaultCharset", "NewsStringFromBytes", "NewsInputStreamReader");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0377")
    @Test
    @DisplayName("S3-AB-09: A-SSH-NO-PLATFORM-BRANCH names the opermand-ssh classes that switch on, compare or enumerate TargetOs and spares a TargetPlatform that names its own OS")
    void a_sshNoPlatformBranch() {
        assertFlagsAndSparesCleanClasses(PortalRules.noPlatformBranch(S3_TABLE), "SwitchesOnOs", "ComparesOs", "EnumeratesOs");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0378")
    @Test
    @DisplayName("S3-AB-10: A-AUDIT-BOUNDARY names the public methods of app.execution and app.file that declare AuditFailedException")
    void a_auditBoundary() {
        assertFlagsAndSparesCleanClasses(PortalRules.auditBoundary(S3_TABLE), "LeaksAuditFailure", "LeaksFileAuditFailure");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0379")
    @Test
    @DisplayName("A-TX-BOUNDARY and A-TX-NO-FILE-IO catch TX misuse in store/web and file I/O in @Transactional or programmatic TX callbacks")
    void a_txBoundary() {
        assertFlagsAndSparesCleanClasses(PortalRules.transactionBoundary(S3_TABLE),
            "TransactionalStore", "TemplateStore", "TxManagerStore", "TransactionalWebController",
            "TransactionalFileIoService", "ProgrammaticTxFileIoService");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0380")
    @Test
    @DisplayName("A-MCP-TOOL catches misplaced, misnamed, non-final McpTool and direct stateful/stateless Sync/AsyncToolSpecification construction outside registrars")
    void a_mcpTool() {
        assertFlagsAndSparesCleanClasses(PortalRules.mcpTools(S3_TABLE),
            "MisplacedMcpTool", "MutableSampleMcpTool", "BadNamedTool",
            "DirectSyncToolSpecConstructorCaller", "DirectAsyncToolSpecCaller",
            "DirectStatelessSyncToolSpecConstructorCaller", "DirectStatelessSyncToolSpecBuilderCaller",
            "DirectStatelessAsyncToolSpecCaller", "DirectStatelessAsyncToolSpecBuilderCaller");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0381")
    @Test
    @DisplayName("A-RFB-ISOLATION catches Vernacular access outside desktop.rfb while sparing desktop.rfb")
    void a_rfbIsolation() {
        assertFlagsAndSparesCleanClasses(PortalRules.rfb(S3_TABLE), "AppUsesVernacular");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0382")
    @Test
    @DisplayName("A-STARTUP-SEQUENCE catches extra SmartInitializingSingleton implementations outside StartupSequence")
    void a_startupSequence() {
        assertFlagsAndSparesCleanClasses(PortalRules.startupSequence(S3_TABLE), "ExtraSingletonInit");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0383")
    @Test
    @DisplayName("A-OAUTH-APP-ISOLATION catches opermand-app dependencies on app.oauth outside app.oauth while sparing app.oauth peers and web adapters")
    void a_oauthAppIsolation() {
        assertFlagsAndSparesCleanClasses(PortalRules.oauthAppIsolation(S3_TABLE), "AppUsesOAuth");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0384")
    @Test
    @DisplayName("A-WEB-PORT-ISOLATION catches web.mcp <-> web.admin cross-dependencies in both directions while sparing isolated port adapters")
    void a_webPortIsolation() {
        List<ArchRule> rules = PortalRules.webPortIsolation(S3_TABLE);
        assertThat(rules).hasSize(2);
        assertThat(flagged(rules.get(0))).contains("McpUsesAdmin").doesNotContain("AdminUsesMcp", "CleanMcpEndpoint", "CleanAdminEndpoint");
        assertThat(flagged(rules.get(1))).contains("AdminUsesMcp").doesNotContain("McpUsesAdmin", "CleanMcpEndpoint", "CleanAdminEndpoint");
        assertFlagsAndSparesCleanClasses(rules, "McpUsesAdmin", "AdminUsesMcp");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0385")
    @Test
    @DisplayName("A-EXPLICIT-WIRING catches stereotypes, scans, @ImportResource, meta-annotations, and declared/inherited injection across modules while sparing repository interfaces")
    void a_explicitWiring() {
        List<ArchRule> rules = PortalRules.explicitWiring(DI_TABLE);
        assertThat(flagged(rules)).contains(
            "BadAppComponent",
            "BadStoreComponent",
            "BadServiceInApp",
            "BadControllerInApp",
            "BadRestControllerInApp",
            "BadComponentScanInApp",
            "BadComponentScansInApp",
            "BadImportResourceInApp",
            "BadMetaAnnotatedInApp",
            "BadInheritedAutowiredInApp",
            "BadAutowiredCtorInApp",
            "BadAutowiredFieldInApp",
            "BadAutowiredMethodInApp",
            "BadServiceInDomain",
            "BadServiceInSsh",
            "BadServiceInDesktop",
            "BadServiceInMigrate"
        ).doesNotContain("CleanCrudRepo");
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0386")
    @Test
    @DisplayName("A-EXPLICIT-WIRING catches JSR-330/Jakarta/javax @Named, @Inject, and @Resource annotations on classes, fields, methods, and constructors")
    void a_explicitWiring_flagsJsrAndJakartaAnnotations(@TempDir Path tempDir) throws IOException {
        List<ArchRule> rules = PortalRules.explicitWiring(DI_TABLE);
        for (String classAnn : List.of(
            "jakarta.inject.Named",
            "javax.inject.Named",
            "jakarta.inject.Singleton",
            "javax.inject.Singleton",
            "jakarta.annotation.ManagedBean",
            "javax.annotation.ManagedBean",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource",
            "org.springframework.boot.context.properties.ConfigurationPropertiesScan",
            "org.springframework.boot.web.servlet.ServletComponentScan",
            "org.springframework.boot.web.server.servlet.ServletComponentScan",
            "org.springframework.beans.factory.annotation.Configurable"
        )) {
            String simple = "SyntheticClass_" + classAnn.replace('.', '_');
            String fqcn = FIXTURES + ".di.app." + simple;
            byte[] bytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(fqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                    .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                        java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(classAnn))
                    ))
            );
            Path classFile = tempDir.resolve(simple + ".class");
            Files.write(classFile, bytes);
            JavaClasses imported = new ClassFileImporter().importPath(classFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(imported).hasViolation()))
                .as("class annotation %s in app must be flagged", classAnn)
                .isTrue();

            String storeIfaceSimple = "SyntheticStoreIface_" + classAnn.replace('.', '_');
            String storeIfaceFqcn = FIXTURES + ".di.store." + storeIfaceSimple;
            byte[] storeIfaceBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(storeIfaceFqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_INTERFACE | java.lang.classfile.ClassFile.ACC_ABSTRACT)
                    .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                        java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(classAnn))
                    ))
            );
            Path storeIfaceFile = tempDir.resolve(storeIfaceSimple + ".class");
            Files.write(storeIfaceFile, storeIfaceBytes);
            JavaClasses importedStoreIface = new ClassFileImporter().importPath(storeIfaceFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedStoreIface).hasViolation()))
                .as("store interface annotation %s must be flagged", classAnn)
                .isTrue();
        }
        String scanIfaceFqcn = FIXTURES + ".di.store.SyntheticStoreScanIface";
        byte[] scanIfaceBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(scanIfaceFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_INTERFACE | java.lang.classfile.ClassFile.ACC_ABSTRACT)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.context.annotation.ComponentScan"))
                ))
        );
        Path scanIfaceFile = tempDir.resolve("SyntheticStoreScanIface.class");
        Files.write(scanIfaceFile, scanIfaceBytes);
        JavaClasses importedScanIface = new ClassFileImporter().importPath(scanIfaceFile);
        assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedScanIface).hasViolation()))
            .as("store interface @ComponentScan must be flagged")
            .isTrue();

        String repoAnnFqcn = FIXTURES + ".di.store.SyntheticStoreRepoAnnotation";
        byte[] repoAnnBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(repoAnnFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC
                    | java.lang.classfile.ClassFile.ACC_INTERFACE
                    | java.lang.classfile.ClassFile.ACC_ABSTRACT
                    | java.lang.classfile.ClassFile.ACC_ANNOTATION)
                .withSuperclass(java.lang.constant.ConstantDescs.CD_Object)
                .withInterfaceSymbols(java.lang.constant.ClassDesc.of("java.lang.annotation.Annotation"))
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.stereotype.Repository"))
                ))
        );
        Path repoAnnFile = tempDir.resolve("SyntheticStoreRepoAnnotation.class");
        Files.write(repoAnnFile, repoAnnBytes);
        JavaClasses importedRepoAnn = new ClassFileImporter().importPath(repoAnnFile);
        assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedRepoAnn).hasViolation()))
            .as("store annotation type (@interface) with @Repository must be flagged")
            .isTrue();

        for (String paramAnn : List.of(
            "org.springframework.beans.factory.annotation.Autowired",
            "jakarta.inject.Inject",
            "javax.inject.Inject",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource"
        )) {
            String methodParamSimple = "SyntheticMethodParam_" + paramAnn.replace('.', '_');
            String methodParamFqcn = FIXTURES + ".di.app." + methodParamSimple;
            byte[] methodParamBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(methodParamFqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                    .withMethod("wire",
                        java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, java.lang.constant.ConstantDescs.CD_Object),
                        java.lang.classfile.ClassFile.ACC_PUBLIC,
                        mb -> mb.with(java.lang.classfile.attribute.RuntimeVisibleParameterAnnotationsAttribute.of(
                                List.of(List.of(java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(paramAnn))))))
                            .withCode(java.lang.classfile.CodeBuilder::return_))
            );
            Path methodParamFile = tempDir.resolve(methodParamSimple + ".class");
            Files.write(methodParamFile, methodParamBytes);
            JavaClasses importedMethodParam = new ClassFileImporter().importPath(methodParamFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedMethodParam).hasViolation()))
                .as("method parameter annotation %s in app must be flagged", paramAnn)
                .isTrue();

            String ctorParamSimple = "SyntheticCtorParam_" + paramAnn.replace('.', '_');
            String ctorParamFqcn = FIXTURES + ".di.store." + ctorParamSimple;
            byte[] ctorParamBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(ctorParamFqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                    .withMethod("<init>",
                        java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, java.lang.constant.ConstantDescs.CD_Object),
                        java.lang.classfile.ClassFile.ACC_PUBLIC,
                        mb -> mb.with(java.lang.classfile.attribute.RuntimeVisibleParameterAnnotationsAttribute.of(
                                List.of(List.of(java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(paramAnn))))))
                            .withCode(code -> code.aload(0)
                                .invokespecial(java.lang.constant.ConstantDescs.CD_Object, "<init>",
                                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void))
                                .return_()))
            );
            Path ctorParamFile = tempDir.resolve(ctorParamSimple + ".class");
            Files.write(ctorParamFile, ctorParamBytes);
            JavaClasses importedCtorParam = new ClassFileImporter().importPath(ctorParamFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedCtorParam).hasViolation()))
                .as("constructor parameter annotation %s in store must be flagged", paramAnn)
                .isTrue();
        }
        for (String memberAnn : List.of(
            "jakarta.inject.Inject",
            "javax.inject.Inject",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource"
        )) {
            String fieldSimple = "SyntheticField_" + memberAnn.replace('.', '_');
            String fieldFqcn = FIXTURES + ".di.app." + fieldSimple;
            byte[] fieldBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(fieldFqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                    .withField("dep", java.lang.constant.ConstantDescs.CD_Object, fb -> fb
                        .withFlags(java.lang.classfile.ClassFile.ACC_PRIVATE)
                        .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                            java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(memberAnn))
                        )))
            );
            Path fieldFile = tempDir.resolve(fieldSimple + ".class");
            Files.write(fieldFile, fieldBytes);
            JavaClasses importedField = new ClassFileImporter().importPath(fieldFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedField).hasViolation()))
                .as("field annotation %s in app must be flagged", memberAnn)
                .isTrue();

            String ctorSimple = "SyntheticCtor_" + memberAnn.replace('.', '_');
            String ctorFqcn = FIXTURES + ".di.store." + ctorSimple;
            byte[] ctorBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(ctorFqcn),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                    .withMethod("<init>", java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void),
                        java.lang.classfile.ClassFile.ACC_PUBLIC, mb -> mb
                            .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                                java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of(memberAnn))
                            ))
                            .withCode(code -> code.aload(0)
                                .invokespecial(java.lang.constant.ConstantDescs.CD_Object, "<init>",
                                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void))
                                .return_()))
            );
            Path ctorFile = tempDir.resolve(ctorSimple + ".class");
            Files.write(ctorFile, ctorBytes);
            JavaClasses importedCtor = new ClassFileImporter().importPath(ctorFile);
            assertThat(rules.stream().anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedCtor).hasViolation()))
                .as("constructor annotation %s in store must be flagged", memberAnn)
                .isTrue();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0387")
    @Test
    @DisplayName("A-WEB-NO-STORE catches direct, transitive, and renamed web child configs and keeps traversing allowed legacy store leaves")
    void a_noStoreInWebChildContexts(@TempDir Path tempDir) throws IOException {
        assertFlags(PortalRules.noStoreInWebChildContexts(DI_TABLE), "McpWebConfiguration", "AdminWebConfiguration");
        List<ArchRule> transitiveRules = PortalRules.noStoreInWebChildContexts(DI_TRANSITIVE_TABLE);
        JavaClasses di2AndOther = new ClassFileImporter().importPackages(FIXTURES + ".di2", FIXTURES + ".diother");
        List<String> details = transitiveRules.stream()
            .flatMap(rule -> rule.evaluate(di2AndOther).getFailureReport().getDetails().stream())
            .toList();
        assertThat(details)
            .anyMatch(d -> d.contains("fixtures.di2.server.McpWebConfiguration") && d.contains("McpStoreHelper") && d.contains("IndirectStoreTarget"))
            .noneMatch(d -> d.contains("fixtures.diother.other.McpWebConfiguration"));

        // Renamed web child configuration importing a servlet web auto-config must still be caught.
        String serverPkg = PRODUCT_TABLE.packageOf("server");
        String storePkg = PRODUCT_TABLE.packageOf("store");
        String renamedConfigFqcn = serverPkg + ".CustomChildServletConfig";
        String badStoreFqcn = storePkg + ".SyntheticLeakedStoreRepo";
        byte[] badStoreBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(badStoreFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
        );
        byte[] renamedConfigBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(renamedConfigFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.boot.autoconfigure.ImportAutoConfiguration"))
                ))
                .withField("webAuto", java.lang.constant.ClassDesc.of("org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration"), java.lang.classfile.ClassFile.ACC_PRIVATE)
                .withField("leaked", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)
        );
        Path storeFile = tempDir.resolve("SyntheticLeakedStoreRepo.class");
        Path renamedFile = tempDir.resolve("CustomChildServletConfig.class");
        Files.write(storeFile, badStoreBytes);
        Files.write(renamedFile, renamedConfigBytes);
        JavaClasses renamedClasses = new ClassFileImporter().importPaths(storeFile, renamedFile);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(renamedClasses).hasViolation()))
            .as("renamed web child config importing WebMvcAutoConfiguration must be caught")
            .isTrue();

        // BFS must NOT stop at an allowed legacy store leaf (PrivateFileVault): if PrivateFileVault later depends on another store class, flag it.
        String childConfigFqcn = serverPkg + ".McpWebConfiguration";
        String bridgeFqcn = serverPkg + ".lifecycle.StartupFailureGuard";
        String vaultFqcn = storePkg + ".storage.PrivateFileVault";
        Path childFile = tempDir.resolve("McpWebConfiguration.class");
        Path bridgeFile = tempDir.resolve("StartupFailureGuard.class");
        Path vaultFile = tempDir.resolve("PrivateFileVault.class");
        Files.write(childFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(childConfigFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .withField("bridge", java.lang.constant.ClassDesc.of(bridgeFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        Files.write(bridgeFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(bridgeFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .withField("vault", java.lang.constant.ClassDesc.of(vaultFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        Files.write(vaultFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(vaultFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .withField("leaked", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        JavaClasses chainedClasses = new ClassFileImporter().importPaths(childFile, bridgeFile, vaultFile, storeFile);
        List<String> chainedDetails = PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .flatMap(rule -> rule.allowEmptyShould(true).evaluate(chainedClasses).getFailureReport().getDetails().stream())
            .toList();
        assertThat(chainedDetails)
            .anyMatch(d -> d.contains("PrivateFileVault") && d.contains("SyntheticLeakedStoreRepo"));

        // Direct @Import(WebMvcAutoConfiguration.class) must be caught.
        String directImportFqcn = serverPkg + ".DirectImportChildConfig";
        Path directImportFile = tempDir.resolve("DirectImportChildConfig.class");
        Files.write(directImportFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(directImportFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(
                                    java.lang.constant.ClassDesc.of("org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration")))))
                ))
                .withField("leaked", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)
        ));
        JavaClasses directImportClasses = new ClassFileImporter().importPaths(storeFile, directImportFile);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(directImportClasses).hasViolation()))
            .as("direct @Import(WebMvcAutoConfiguration.class) referencing opermand-store must be caught")
            .isTrue();

        // Indirect @Import(ChildWebAutoHelper.class) -> @Import(WebMvcAutoConfiguration.class) must be caught.
        String helperFqcn = serverPkg + ".ChildWebAutoHelper";
        String outerFqcn = serverPkg + ".OuterImportingWebHelper";
        Path helperFile = tempDir.resolve("ChildWebAutoHelper.class");
        Path outerFile = tempDir.resolve("OuterImportingWebHelper.class");
        Files.write(helperFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(helperFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(
                                    java.lang.constant.ClassDesc.of("org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration")))))
                ))
        ));
        Files.write(outerFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(outerFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(
                                    java.lang.constant.ClassDesc.of(helperFqcn)))))
                ))
                .withField("leaked", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)
        ));
        JavaClasses indirectImportClasses = new ClassFileImporter().importPaths(storeFile, helperFile, outerFile);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(indirectImportClasses).hasViolation()))
            .as("indirect @Import(ChildWebAutoHelper.class) referencing opermand-store must be caught")
            .isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0388")
    @Test
    void cleanClassesAreNeverFlaggedByAnyRule() {
        List<ArchRule> all = new java.util.ArrayList<>();
        all.addAll(PortalRules.out());
        all.addAll(PortalRules.stack());
        all.addAll(PortalRules.value());
        all.addAll(PortalRules.env());
        all.addAll(PortalRules.json());
        all.addAll(PortalRules.string());
        all.addAll(PortalRules.jdbc());
        all.addAll(PortalRules.web());
        all.addAll(PortalRules.util());
        all.addAll(PortalRules.encapsulation());
        all.addAll(PortalRules.unsupported());
        all.addAll(PortalRules.dependencyInjection());
        all.addAll(PortalRules.time());
        all.addAll(PortalRules.os());
        all.addAll(PortalRules.nativeAccess(Set.of()));
        all.addAll(PortalRules.thread());
        all.addAll(PortalRules.process(Set.of()));
        all.addAll(PortalRules.direction(FIXTURE_TABLE));
        all.addAll(PortalRules.domain(FIXTURE_TABLE));
        all.addAll(PortalRules.lombok());
        all.addAll(PortalRules.reflect());
        all.addAll(PortalRules.optionalSlot());
        all.addAll(PortalRules.optionalGet());
        all.addAll(PortalRules.charset());
        all.addAll(PortalRules.sleep());
        all.addAll(PortalRules.cycles(List.of(CYCLE_FIXTURES)));
        all.addAll(PortalRules.direction(S3_TABLE));
        all.addAll(PortalRules.mina(S3_TABLE));
        all.addAll(PortalRules.noLocalProcess(S3_TABLE));
        all.addAll(PortalRules.noRetryExec(S3_TABLE));
        all.addAll(PortalRules.noPlatformBranch(S3_TABLE));
        all.addAll(PortalRules.remoteResult(S3_TABLE));
        all.addAll(PortalRules.auditBoundary(S3_TABLE));
        all.addAll(PortalRules.transactionBoundary(S3_TABLE));
        all.addAll(PortalRules.mcpTools(S3_TABLE));
        all.addAll(PortalRules.rfb(S3_TABLE));
        all.addAll(PortalRules.startupSequence(S3_TABLE));
        all.addAll(PortalRules.oauthAppIsolation(S3_TABLE));
        all.addAll(PortalRules.webPortIsolation(S3_TABLE));
        all.addAll(PortalRules.explicitWiring(DI_TABLE));
        all.addAll(PortalRules.noStoreInWebChildContexts(DI_TABLE));
        assertThat(flagged(all)).doesNotContainAnyElementsOf(NEVER_FLAGGED);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0389")
    @Test
    void moduleTableForbidsTheDirectionsTheDesignForbids(@TempDir Path directory) throws IOException {
        // The product table: nothing uses server; client needs domain only; migrate needs store and domain only; siblings do not use each other.
        assertThat(PRODUCT_TABLE.mayUse().get("client")).containsExactly("domain");
        assertThat(PRODUCT_TABLE.mayUse().get("migrate")).containsExactlyInAnyOrder("store", "domain");
        assertThat(PRODUCT_TABLE.mayUse().values()).noneMatch(allowed -> allowed.contains("server"));
        assertThat(PRODUCT_TABLE.mayUse().get("web")).doesNotContain("store", "ssh", "desktop");
        // Build files: a project dependency in the wrong direction, Lombok, add-opens and enable-preview are found; the allowed direction is not.
        Path wrong = directory.resolve("wrong.gradle.kts");
        Files.writeString(wrong, """
            val os = System.getProperty("os.name")
            dependencies {
              api(project(":opermand-app"))
              implementation(project(':opermand-store'))
              runtimeOnly(project(path = ":opermand-ssh"))
              testImplementation(project(":opermand-store", configuration = "testFixtures"))
              implementation(project(path = ":opermand-ssh", configuration = "default"))
              implementation(project(configuration = "default", path = ":opermand-desktop"))
              api(projects.opermandWeb)
              compileOnly("org.projectlombok:lombok")
            }
            tasks { jvmArgs("--add-opens=a/b=ALL-UNNAMED", "--enable-preview") }
            """);
        SourceRules sources = new SourceRules(PRODUCT_TABLE);
        assertThat(sources.scanBuildFile(wrong, "domain")).extracting(SourceRules.Violation::rule)
            .containsExactlyInAnyOrder(
                RuleIds.OS,
                RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.DIR,
                RuleIds.LOMBOK, RuleIds.REFLECT, RuleIds.REFLECT);
        Path right = directory.resolve("right.gradle.kts");
        Files.writeString(right, "dependencies { api(project(\":opermand-domain\")); api(projects.opermandDomain) }\n");
        assertThat(sources.scanBuildFile(right, "app")).isEmpty();
        // Sources: the "os.name" literal, obfuscated variants, and lombok are found; a clean file and an enum value named os (os.name()) are not.
        Path source = directory.resolve("opermand-x/src/main/java/p");
        Files.createDirectories(source);
        Files.writeString(source.resolve("Os.java"), "package p;\nclass Os { String n = \"os.name\"; }\n");
        Files.writeString(source.resolve("OsConcat.java"), "package p;\nclass OsConcat { String n = \"os.\" + \"name\"; }\n");
        Files.writeString(source.resolve("OsConcatComment.java"), "package p;\nclass OsConcatComment { String n = \"os.\" /*c*/ + \"name\"; }\n");
        Files.writeString(source.resolve("OsMethodConcat.java"), "package p;\nclass OsMethodConcat { String n = \"os.\".concat(\"name\"); }\n");
        Files.writeString(source.resolve("OsStringJoin.java"), "package p;\nclass OsStringJoin { String n = String.join(\".\", \"os\", \"name\"); }\n");
        Files.writeString(source.resolve("OsTextBlock.java"), "package p;\nclass OsTextBlock { String n = \"\"\"\nos.name\"\"\"; }\n");
        Files.writeString(source.resolve("OsCharArray.java"), "package p;\nclass OsCharArray { char[] n = new char[]{'o','s','.','n','a','m','e'}; }\n");
        String longConcat = String.join(" + ", java.util.Collections.nCopies(260, "\"\"")) + " + \"os.\" + \"name\"";
        Files.writeString(source.resolve("OsLongConcat.java"), "package p;\nclass OsLongConcat { String n = " + longConcat + "; }\n");
        Files.writeString(source.resolve("OsUnicode.java"), "package p;\nclass OsUnicode { String n = \"\\u006fs.name\"; }\n");
        Files.writeString(source.resolve("OsStdProp.java"), "package p;\nclass OsStdProp { String n = StandardSystemProperty.OS_NAME.value(); }\n");
        Files.writeString(source.resolve("OsCommonsSysProps.java"), "package p;\nclass OsCommonsSysProps { String n = SystemProperties.getOsName(); }\n");
        Files.writeString(source.resolve("OsMxBean.java"), "package p;\nclass OsMxBean { String n = ManagementFactory.getOperatingSystemMXBean().getName(); }\n");
        Files.writeString(source.resolve("OsGradle.java"), "package p;\nclass OsGradle { Object o = OperatingSystem.current(); }\n");
        Files.writeString(source.resolve("OsJna.java"), "package p;\nclass OsJna { boolean b = Platform.isWindows(); }\n");
        Files.writeString(source.resolve("OsJnaType.java"), "package p;\nclass OsJnaType { int t = Platform.getOSType(); }\n");
        Files.writeString(source.resolve("L.java"), "package p;\nimport lombok.Getter;\nclass L { }\n");
        Files.writeString(source.resolve("Ok.java"), "package p;\nclass Ok { }\n");
        Files.writeString(source.resolve("Target.java"), "package p;\nclass Target { enum TargetOs { LINUX } TargetOs os; String n() { return os.name(); } }\n");
        Files.writeString(source.resolve("Swallow.java"), "package p;\nclass Swallow { void f() { try { Thread.yield(); } catch (RuntimeException e) { } } }\n");
        Files.writeString(source.resolve("SwallowComment.java"), "package p;\nclass SwallowComment { void f() { try { Thread.yield(); } catch (RuntimeException e) { // ignored\n } } }\n");
        Files.writeString(source.resolve("SwallowSemi.java"), "package p;\nclass SwallowSemi { void f() { try { Thread.yield(); } catch (RuntimeException e) { ; } } }\n");
        Files.writeString(source.resolve("SwallowReturnNull.java"), "package p;\nclass SwallowReturnNull { Object f() { try { Thread.yield(); } catch (RuntimeException e) { return null; } return this; } }\n");
        Files.writeString(source.resolve("SwallowReturnCommentNull.java"), "package p;\nclass SwallowReturnCommentNull { Object f() { try { Thread.yield(); } catch (RuntimeException e) { return /*c*/ null /*c*/; } return this; } }\n");
        Files.writeString(source.resolve("SwallowReturnParenNull.java"), "package p;\nclass SwallowReturnParenNull { Object f() { try { Thread.yield(); } catch (RuntimeException e) { return (null); } return this; } }\n");
        Files.writeString(source.resolve("SwallowNestedEmpty.java"), "package p;\nclass SwallowNestedEmpty { void f() { try { Thread.yield(); } catch (RuntimeException e) { { } } } }\n");
        Files.writeString(source.resolve("SwallowAnnotatedCatch.java"), "package p;\nclass SwallowAnnotatedCatch { void f() { try { Thread.yield(); } catch (@Deprecated(\")\") final RuntimeException e) { } } }\n");
        Files.writeString(source.resolve("CatchInStringOk.java"), "package p;\nclass CatchInStringOk { String s = \"catch (Exception e) {}\"; }\n");
        Files.writeString(source.resolve("CatchInCommentOk.java"), "package p;\nclass CatchInCommentOk { // catch (Exception e) {}\n/* catch (Exception e) {} */\n}\n");
        Path testSource = directory.resolve("opermand-x/src/test/java/p");
        Files.createDirectories(testSource);
        Files.writeString(testSource.resolve("TestOsSniff.java"), "package p;\nclass TestOsSniff { String a = \"os.arch\"; }\n");
        Files.writeString(testSource.resolve("TestSystemUtils.java"), "package p;\nimport org.apache.commons.lang3.SystemUtils;\nclass TestSystemUtils { Object h = SystemUtils.USER_HOME; }\n");
        Files.writeString(testSource.resolve("TestEnabledOnOs.java"), "package p;\n@EnabledOnOs(OS.WINDOWS)\nclass TestEnabledOnOs { }\n");
        Files.writeString(testSource.resolve("TestOtherOsEnum.java"), "package p;\nclass TestOtherOsEnum { Object o = OS.FREEBSD; }\n");
        Files.writeString(testSource.resolve("TestCleanFsUtils.java"), "package p;\nimport org.springframework.util.FileSystemUtils;\nclass TestCleanFsUtils { }\n");
        Path externalDbmsSource = directory.resolve("opermand-x/src/externalDbmsTest/java/p");
        Files.createDirectories(externalDbmsSource);
        Files.writeString(externalDbmsSource.resolve("ExternalDbmsOsSniff.java"), "package p;\nclass ExternalDbmsOsSniff { String a = \"os.name\"; }\n");
        assertThat(sources.scanSources(directory.resolve("opermand-x"))).extracting(SourceRules.Violation::rule)
            .containsExactlyInAnyOrder(
                RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS,
                RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS,
                RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS,
                RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS, RuleIds.OS,
                RuleIds.LOMBOK,
                RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH,
                RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH, RuleIds.SWALLOWED_CATCH);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0390")
    @Test
    void a_native_flagsUnlistedFfmNativeLoadAndNativeMethodsWhileSparingAllowlist(@TempDir Path tempDir) throws IOException {
        assertFlagsAndSparesCleanClasses(PortalRules.nativeAccess(Set.of()), "UsesFfm", "DeclaresNativeMethod");
        String allowedFfm = "io.github.jaeseongs95.opermand.archchecks.fixtures.UsesFfm";
        assertThat(flagged(PortalRules.nativeAccess(Set.of(allowedFfm))))
            .contains("DeclaresNativeMethod")
            .doesNotContain("UsesFfm");

        // Synthesize bytecode calling System.loadLibrary(String) via standard JDK ClassFile API (avoids JEP 472 restricted compiler warning in test sources)
        String syntheticClassName = "io.github.jaeseongs95.opermand.archchecks.fixtures.SyntheticNativeLoader";
        byte[] bytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(syntheticClassName),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_FINAL)
                .withMethodBody(
                    "run",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void),
                    java.lang.classfile.ClassFile.ACC_STATIC,
                    code -> code
                        .ldc("fake_native")
                        .invokestatic(
                            java.lang.constant.ClassDesc.of("java.lang.System"),
                            "loadLibrary",
                            java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void, java.lang.constant.ConstantDescs.CD_String)
                        )
                        .return_()
                )
        );
        Path classFile = tempDir.resolve("SyntheticNativeLoader.class");
        Files.write(classFile, bytes);
        var syntheticClasses = new com.tngtech.archunit.core.importer.ClassFileImporter().importPath(classFile);
        boolean flaggedUnlisted = PortalRules.nativeAccess(Set.of()).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(syntheticClasses).hasViolation());
        assertThat(flaggedUnlisted).isTrue();
        boolean flaggedAllowlisted = PortalRules.nativeAccess(Set.of(syntheticClassName)).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(syntheticClasses).hasViolation());
        assertThat(flaggedAllowlisted).isFalse();

        // Synthesize bytecode referencing sun.misc.Unsafe and jdk.internal.misc.Unsafe without compiler warnings.
        for (String unsafeOwner : List.of("sun.misc.Unsafe", "jdk.internal.misc.Unsafe")) {
            String holderName = "io.github.jaeseongs95.opermand.archchecks.fixtures.Synthetic" + unsafeOwner.replace('.', '_');
            byte[] unsafeBytes = java.lang.classfile.ClassFile.of().build(
                java.lang.constant.ClassDesc.of(holderName),
                cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_FINAL)
                    .withField("ref", java.lang.constant.ClassDesc.of(unsafeOwner), java.lang.classfile.ClassFile.ACC_PRIVATE)
            );
            Path unsafeClass = tempDir.resolve(holderName.substring(holderName.lastIndexOf('.') + 1) + ".class");
            Files.write(unsafeClass, unsafeBytes);
            JavaClasses importedUnsafe = new ClassFileImporter().importPath(unsafeClass);
            assertThat(PortalRules.nativeAccess(Set.of()).stream()
                .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedUnsafe).hasViolation()))
                .as("unlisted %s reference must be flagged", unsafeOwner)
                .isTrue();
            assertThat(PortalRules.nativeAccess(Set.of(holderName)).stream()
                .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedUnsafe).hasViolation()))
                .as("allowlisted %s reference must be spared", unsafeOwner)
                .isFalse();
        }
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0391")
    @Test
    @DisplayName("A-MCP-TOOL catches Spring AI @Tool annotations and McpToolUtils usage outside governed tool definitions")
    void a_mcpTool_flagsSpringAiToolAnnotationAndMcpToolUtils(@TempDir Path tempDir) throws IOException {
        String annotatedName = "io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.SyntheticSpringAiTool";
        byte[] annotatedBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(annotatedName),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .withMethod(
                    "bypass",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_void),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    mb -> mb.with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                        java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.ai.tool.annotation.Tool"))
                    )).withCode(java.lang.classfile.CodeBuilder::return_)
                )
        );
        Path annotatedClass = tempDir.resolve("SyntheticSpringAiTool.class");
        Files.write(annotatedClass, annotatedBytes);
        JavaClasses importedAnnotated = new ClassFileImporter().importPath(annotatedClass);
        assertThat(PortalRules.mcpTools(S3_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedAnnotated).hasViolation()))
            .isTrue();

        String utilsCallerName = "io.github.jaeseongs95.opermand.archchecks.fixtures.s3.web.mcp.SyntheticMcpToolUtilsCaller";
        byte[] utilsCallerBytes = java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(utilsCallerName),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_FINAL)
                .withField("utils", java.lang.constant.ClassDesc.of("org.springframework.ai.mcp.McpToolUtils"), java.lang.classfile.ClassFile.ACC_PRIVATE)
        );
        Path utilsCallerClass = tempDir.resolve("SyntheticMcpToolUtilsCaller.class");
        Files.write(utilsCallerClass, utilsCallerBytes);
        JavaClasses importedUtilsCaller = new ClassFileImporter().importPath(utilsCallerClass);
        assertThat(PortalRules.mcpTools(S3_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importedUtilsCaller).hasViolation()))
            .isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1172")
    @Test
    @DisplayName("Hardened SourceRules and PortalRules catch catch-evasions, OS folding evasions, build-script bypasses, and web child config @Import bypasses")
    void hardenedArchRulesCatchAdversarialEvasions(@TempDir Path tempDir) throws IOException {
        SourceRules sources = new SourceRules(PRODUCT_TABLE);
        Path build = tempDir.resolve("build.gradle.kts");
        Files.writeString(build, """
            // lombok --add-opens --enable-preview in comment must NOT fire
            /* lombok --add-exports */
            dependencies {
              implementation(project(":opermand-" + "store"))
              implementation(project(mapOf("path" to ":opermand-store")))
              implementation(project(path = (":opermand-store")))
            }
            tasks { jvmArgs("--add-exports=a/b=ALL-UNNAMED") }
            val p = ProcessBuilder("node", "-v")
            """);
        assertThat(sources.scanBuildFile(build, "domain")).extracting(SourceRules.Violation::rule)
            .containsExactlyInAnyOrder(RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.REFLECT, RuleIds.PROCESS);

        Path main = tempDir.resolve("opermand-y/src/main/java/p");
        Files.createDirectories(main);
        Files.writeString(main.resolve("CastNull.java"), "package p; class CastNull { Object f() { try { Thread.yield(); } catch (Exception e) { return (Object) null; } return this; } }");
        Files.writeString(main.resolve("RetFalse.java"), "package p; class RetFalse { boolean f() { try { Thread.yield(); } catch (RuntimeException e) { return false; } return true; } }");
        Files.writeString(main.resolve("RetZero.java"), "package p; class RetZero { int f() { try { Thread.yield(); } catch (Exception e) { return 0; } return 1; } }");
        Files.writeString(main.resolve("RetBare.java"), "package p; class RetBare { void f() { try { Thread.yield(); } catch (Exception e) { return; } } }");
        Files.writeString(main.resolve("RetCont.java"), "package p; class RetCont { void f() { for (int i=0;i<1;i++) { try { Thread.yield(); } catch (Exception e) { continue; } } } }");
        Files.writeString(main.resolve("RetEmpty.java"), "package p; class RetEmpty { String f() { try { Thread.yield(); } catch (Exception e) { return \"\"; } return \"x\"; } }");
        Files.writeString(main.resolve("RetOpt.java"), "package p; import java.util.*; class RetOpt { Optional<String> f() { try { Thread.yield(); } catch (Exception e) { return Optional.empty(); } return Optional.of(\"x\"); } }");
        Files.writeString(main.resolve("RetList.java"), "package p; import java.util.*; class RetList { List<String> f() { try { Thread.yield(); } catch (Exception e) { return List.of(); } return List.of(\"x\"); } }");
        Files.writeString(main.resolve("DeepCatch.java"), "package p; class DeepCatch { void f() { try { Thread.yield(); } catch (Exception e) { " + "{".repeat(66) + "}".repeat(66) + " } } }");
        Files.writeString(main.resolve("OsParen.java"), "package p; class OsParen { String s = \"os.\" + (\"na\" + \"me\"); }");
        Files.writeString(main.resolve("OsConcatParen.java"), "package p; class OsConcatParen { String s = \"os.\".concat((\"name\")); }");
        Files.writeString(main.resolve("OsSetJoin.java"), "package p; import java.util.*; class OsSetJoin { String s = String.join(\".\", Set.of(\"os\", \"name\")); }");
        Files.writeString(main.resolve("OsFormat.java"), "package p; class OsFormat { String s = String.format(\"%s.%s\", \"os\", \"name\"); }");
        Files.writeString(main.resolve("OsFormatted.java"), "package p; class OsFormatted { String s = \"%s.%s\".formatted(\"os\", \"name\"); }");
        Files.writeString(main.resolve("OsBuilder.java"), "package p; class OsBuilder { String s = new StringBuilder(\"os.\").append(\"name\").toString(); }");
        Files.writeString(main.resolve("OsLower.java"), "package p; class OsLower { String s = \"OS.NAME\".toLowerCase(); }");
        Files.writeString(main.resolve("OsEnv.java"), "package p; class OsEnv { String s = System.getenv(\"OS\"); }");
        Files.writeString(main.resolve("OsClib.java"), "package p; class OsClib { String s = Platform.C_LIBRARY_NAME; }");
        Files.writeString(main.resolve("OsSep.java"), "package p; class OsSep { String s = File.separator; }");
        Files.writeString(main.resolve("DynExec.java"), "package p; class DynExec { Object e = new ScriptEngineManager(); }");
        List<SourceRules.Violation> found = sources.scanSources(tempDir.resolve("opermand-y"));
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.SWALLOWED_CATCH)).hasSize(9);
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.OS)).hasSize(10);
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.DYNAMIC_EXEC)).hasSize(1);

        // Bytecode check: @Import(Benign) + @EnableAutoConfiguration + WebMvcAutoConfiguration + store leak must fail A-WEB-NO-STORE
        String serverPkg = PRODUCT_TABLE.packageOf("server");
        String storePkg = PRODUCT_TABLE.packageOf("store");
        String benignFqcn = serverPkg + ".BenignHelper";
        String badStoreFqcn = storePkg + ".SyntheticAutoLeakStore";
        String childFqcn = serverPkg + ".AutoChildCfg";
        Path benignFile = tempDir.resolve("BenignHelper.class");
        Path badStoreFile = tempDir.resolve("SyntheticAutoLeakStore.class");
        Path childFile = tempDir.resolve("AutoChildCfg.class");
        Files.write(benignFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(benignFqcn), cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)));
        Files.write(badStoreFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(badStoreFqcn), cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)));
        Files.write(childFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(childFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(java.lang.constant.ClassDesc.of(benignFqcn))))),
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.boot.autoconfigure.EnableAutoConfiguration"))))
                .withField("mvc", java.lang.constant.ClassDesc.of("org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration"), java.lang.classfile.ClassFile.ACC_PRIVATE)
                .withField("leak", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        JavaClasses autoClasses = new ClassFileImporter().importPaths(benignFile, badStoreFile, childFile);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(autoClasses).hasViolation()))
            .isTrue();

        // Bytecode check: @Import(ImportSelector) referencing DelegatingWebMvcConfiguration + store leak must fail A-WEB-NO-STORE
        String selectorFqcn = serverPkg + ".WebSelector";
        String selChildFqcn = serverPkg + ".SelChildCfg";
        Path selectorFile = tempDir.resolve("WebSelector.class");
        Path selChildFile = tempDir.resolve("SelChildCfg.class");
        Files.write(selectorFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(selectorFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withInterfaceSymbols(java.lang.constant.ClassDesc.of("org.springframework.context.annotation.ImportSelector"))
                .withField("mvc", java.lang.constant.ClassDesc.of("org.springframework.web.servlet.config.annotation.DelegatingWebMvcConfiguration"), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        Files.write(selChildFile, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(selChildFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(java.lang.constant.ClassDesc.of(selectorFqcn)))))))
                .withField("leak", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        JavaClasses selClasses = new ClassFileImporter().importPaths(selectorFile, selChildFile, badStoreFile);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(selClasses).hasViolation()))
            .isTrue();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1188")
    @Test
    @DisplayName("PortalRules catches WebMvcConfigurationSupport inheritance/@Import and respects @Repository on plain store interfaces")
    void portalRulesWebMvcInheritanceAndRepositoryStoreInterface(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        String serverPkg = PRODUCT_TABLE.packageOf("server");
        String storePkg = PRODUCT_TABLE.packageOf("store");
        String badStoreFqcn = storePkg + ".SyntheticWebSupportLeakStore";
        String directChildFqcn = serverPkg + ".DirectWebMvcSupportCfg";
        String subSupportFqcn = serverPkg + ".SubWebMvcSupport";
        String importingChildFqcn = serverPkg + ".ImportingWebMvcSupportCfg";
        Path badStore = tempDir.resolve("SyntheticWebSupportLeakStore.class");
        Path directChild = tempDir.resolve("DirectWebMvcSupportCfg.class");
        Path subSupport = tempDir.resolve("SubWebMvcSupport.class");
        Path importingChild = tempDir.resolve("ImportingWebMvcSupportCfg.class");
        Files.write(badStore, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(badStoreFqcn), cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)));
        Files.write(directChild, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(directChildFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withSuperclass(java.lang.constant.ClassDesc.of("org.springframework.web.servlet.config.annotation.WebMvcConfigurationSupport"))
                .withField("leak", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));
        Files.write(subSupport, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(subSupportFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withSuperclass(java.lang.constant.ClassDesc.of("org.springframework.web.servlet.config.annotation.WebMvcConfigurationSupport"))));
        Files.write(importingChild, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(importingChildFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(
                        java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Import"),
                        java.lang.classfile.AnnotationElement.of("value",
                            java.lang.classfile.AnnotationValue.ofArray(
                                java.lang.classfile.AnnotationValue.ofClass(java.lang.constant.ClassDesc.of(subSupportFqcn)))))))
                .withField("leak", java.lang.constant.ClassDesc.of(badStoreFqcn), java.lang.classfile.ClassFile.ACC_PRIVATE)));

        JavaClasses directClasses = new ClassFileImporter().importPaths(badStore, directChild);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(directClasses).hasViolation())).isTrue();

        JavaClasses importClasses = new ClassFileImporter().importPaths(badStore, subSupport, importingChild);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(importClasses).hasViolation())).isTrue();

        String repoIfaceFqcn = storePkg + ".PlainRepoInterface";
        Path repoIface = tempDir.resolve("PlainRepoInterface.class");
        Files.write(repoIface, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(repoIfaceFqcn),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_INTERFACE | java.lang.classfile.ClassFile.ACC_ABSTRACT)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.stereotype.Repository"))))));
        JavaClasses repoClasses = new ClassFileImporter().importPaths(repoIface);
        assertThat(PortalRules.explicitWiring(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(repoClasses).hasViolation())).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1189")
    @Test
    @DisplayName("AuditRecordSqlScanner catches dynamic SQL EXECUTE, quoted funcs, PL/pgSQL variants, and Java compound assembly evasions")
    void auditRecordSqlScannerCatchesSqlAndJavaEvasions() {
        List<String> badSql = List.of(
            "DO $$ BEGIN EXECUTE \"format\"('DELETE FROM %I', 'audit_record'); END $$;",
            "DO $$ BEGIN EXECUTE \"pg_catalog\".\"format\"('DELETE FROM %I', 'audit_record'); END $$;",
            "DO $$ BEGIN EXECUTE \"concat\"('DELETE FROM ', 'audit_record'); END $$;",
            "DO 'BEGIN DEL'\n'ETE FROM audit_record; END';",
            "CREATE FUNCTION f() RETURNS void LANGUAGE plpgsql AS 'BEGIN DEL'\n'ETE FROM audit_record; END';",
            "DO $$ BEGIN EXECUTE translate('DXLXTX FROM audit_record', 'X', 'E'); END $$;",
            "DO $$ BEGIN EXECUTE btrim('  DELETE FROM audit_record  '); END $$;",
            "DO $$ BEGIN EXECUTE left('DELETE FROM audit_record --', 24); END $$;",
            "DO $$ BEGIN EXECUTE coalesce(NULL, 'DELETE FROM audit_record'); END $$;",
            "DO $$ BEGIN EXECUTE convert_from(decode('44454c455445', 'hex'), 'UTF8'); END $$;",
            "DO $$ BEGIN EXECUTE CASE WHEN true THEN 'DELETE FROM audit_record' ELSE '' END; END $$;",
            "DO $$ DECLARE q text; BEGIN <<lbl>> q := 'DELETE FROM audit_record'; EXECUTE q; END $$;",
            "DO $$ DECLARE q text; BEGIN IF false THEN q := 'SELECT 1'; ELSEIF true THEN q := 'DELETE FROM audit_record'; END IF; EXECUTE q; END $$;",
            "DO $$ DECLARE q text; BEGIN SELECT 'DELETE FROM audit_record' INTO q; EXECUTE q; END $$;",
            "DO $$ BEGIN EXECUTE chr(68::int) || 'ELETE FROM audit_record'; END $$;",
            "DO $$ BEGIN EXECUTE substr('xxDELETE FROM audit_record', (3)); END $$;"
        );
        for (String sql : badSql) {
            assertThat(AuditRecordSqlScanner.hasAuditRecordMutation(sql)).as("SQL evasion: %s", sql).isTrue();
        }
        assertThat(AuditRecordSqlScanner.hasAuditRecordMutation("SELECT id FROM audit_record WHERE id = 1;")).isFalse();
        assertThat(AuditRecordSqlScanner.hasAuditRecordMutation("EXECUTE prepared_safe_plan;")).isFalse();

        List<String> badJava = List.of(
            "class X { String s = new StringBuilder(\"DELETE \").append(\"FROM \").toString() + \"audit_record\"; }",
            "class X { String s = new StringBuilder(64).append(\"DELETE FROM \").append(\"audit_record\").toString(); }",
            "class X { String s = new java.lang.StringBuilder(\"DELETE FROM \").append(\"audit_record\").toString(); }",
            "class X { void f() { StringBuilder sb = new StringBuilder(); sb.append(\"DELETE FROM \"); sb.append(\"audit_record\"); } }",
            "class X { static final String T = \"audit_record\"; String s = \"DELETE FROM \" + T; }",
            "class X { String s = \"%s\".formatted(\"DELETE FROM %s\".formatted(\"audit_record\")); }",
            "class X { String s = String.format(new Locale(\"en\"), \"DELETE FROM %s\", \"audit_record\"); }",
            "class X { String s = MessageFormat.format(\"DELETE FROM {0}\", new Object[]{\"audit_record\"}); }",
            "class X { String s = (flag ? \"DELETE FROM \" : \"SELECT * FROM \") + \"audit_record\"; }",
            "class X { String s = \"DELETE \" + (flag ? \"FROM \" : \"ONLY \") + \"audit_record\"; }",
            "class X { String s = new StringJoiner(\" \").add(\"DELETE\").add(\"FROM\").add(\"audit_record\").toString(); }",
            "class X { String s = new String(new char[]{'D','E','L','E','T','E',' ','F','R','O','M',' ','a','u','d','i','t','_','r','e','c','o','r','d'}); }",
            "class X { String s = \"  DELETE FROM  \".trim() + \" audit_record\"; }",
            "class X { String s = \"REMOVE FROM audit_record\".replace(\"REMOVE\", \"DELETE\"); }",
            "class X { String s = \"DELETE FROM \" + \"\".replace(\"DELETE\", \"SELECT\") + \"audit_record\"; }",
            "class X { void f() { StringBuilder sb = new StringBuilder(); sb.append(\"DELETE \").append(\"FROM \").append(\"audit_record\"); } }",
            "class X { void f() { var sb = new StringBuilder(); sb.append(\"DELETE FROM \").append(\"audit_record\"); } }",
            "class X { void f() { var s = \"DELETE FROM \"; s += \"audit_record\"; } }",
            "class X { String s = new String(new byte[]{(byte)68,(byte)69,(byte)76,(byte)69,(byte)84,(byte)69,(byte)32,(byte)70,(byte)82,(byte)79,(byte)77,(byte)32,(byte)97,(byte)117,(byte)100,(byte)105,(byte)116,(byte)95,(byte)114,(byte)101,(byte)99,(byte)111,(byte)114,(byte)100}); }",
            "class X { String s = new String(new byte[]{'D','E','L','E','T','E',' ','F','R','O','M',' ','a','u','d','i','t','_','r','e','c','o','r','d'}); }",
            "class X { String s = new StringBuilder(\"drocer_tidua MORF ETELED\").reverse().toString(); }",
            "class X { String s = \"XXDELETE FROM audit_recordYY\".substring(2, 26); }",
            "class X { void f() { java.util.StringJoiner sj = new java.util.StringJoiner(\" \"); sj.add(\"DELETE\").add(\"FROM\").add(\"audit_record\"); } }"
        );
        for (String java : badJava) {
            assertThat(AuditRecordSqlScanner.hasAuditRecordMutationInJava(java)).as("Java evasion: %s", java).isTrue();
        }
        List<String> badSqlDynamicExecute = List.of(
            "DO $$ BEGIN EXECUTE ' ' || translate('abc', 'a', 'b'); END $$;",
            "DO $$ BEGIN EXECUTE 'SELECT 1; ' || convert_from(decode('41', 'hex'), 'UTF8'); END $$;",
            "DO $$ BEGIN EXECUTE ' ' || CASE WHEN true THEN 'SELECT 1' ELSE 'SELECT 2' END; END $$;",
            "DO $$ BEGIN EXECUTE ' ' || coalesce(current_setting('x'), 'SELECT 1'); END $$;",
            "DO $$ BEGIN EXECUTE 'SELECT 1; ' || unknown_func(); END $$;",
            "DO $$ BEGIN EXECUTE concat('SELECT 1; ', translate('a', 'a', 'b')); END $$;",
            "DO $$ BEGIN EXECUTE concat_ws(' ', 'SELECT 1;', translate('a', 'a', 'b')); END $$;",
            "DO $$ BEGIN EXECUTE format('%s %s', 'SELECT 1;', translate('a', 'a', 'b')); END $$;",
            "DO $$ DECLARE q text := 'SELECT 1'; BEGIN q := translate('a', 'a', 'b'); EXECUTE q; END $$;",
            "DO $$ DECLARE q text := 'SELECT 1'; BEGIN SELECT translate('a', 'a', 'b') INTO q; EXECUTE q; END $$;"
        );
        for (String sql : badSqlDynamicExecute) {
            assertThat(AuditRecordSqlScanner.hasAuditRecordMutation(sql)).as("SQL dynamic execute fail-closed: %s", sql).isTrue();
        }
        assertThat(AuditRecordSqlScanner.hasAuditRecordMutation(
            "DO $$ DECLARE v int; BEGIN EXECUTE 'SELECT 1' INTO v; END $$;"
        )).isFalse();
        assertThat(AuditRecordSqlScanner.hasAuditRecordMutationInJava(
            "class Ok { String q = \"SELECT count(*) FROM audit_record\"; }"
        )).isFalse();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1190")
    @Test
    @DisplayName("SourceRules catches catch/OS/build evasions and RuleFixturesTest covers A-WEB, A-TIME, A-DYNAMIC-EXEC, and inherited web child configs")
    void sourceRulesCatchesAllEvasionsAndWebTimeFixtures(@org.junit.jupiter.api.io.TempDir Path tempDir) throws Exception {
        SourceRules sources = new SourceRules(PRODUCT_TABLE);
        Path main = tempDir.resolve("opermand-z/src/main/java/p");
        Files.createDirectories(main);
        String[] catchSamples = {
            "CastArr.java", "package p; class CastArr { byte[] f() { try { Thread.yield(); } catch (Exception e) { return (byte[]) null; } return new byte[0]; } }",
            "CastGen.java", "package p; import java.util.*; class CastGen { List<String> f() { try { Thread.yield(); } catch (Exception e) { return (List<String>) null; } return List.of(); } }",
            "CastBool.java", "package p; class CastBool { Boolean f() { try { Thread.yield(); } catch (Exception e) { return (Boolean) false; } return true; } }",
            "CastInt.java", "package p; class CastInt { int f() { try { Thread.yield(); } catch (Exception e) { return (int) 0; } return 1; } }",
            "RetLong.java", "package p; class RetLong { long f() { try { Thread.yield(); } catch (Exception e) { return 0L; } return 1L; } }",
            "RetSet.java", "package p; import java.util.*; class RetSet { Set<String> f() { try { Thread.yield(); } catch (Exception e) { return Set.of(); } return Set.of(\"a\"); } }",
            "RetBreak.java", "package p; class RetBreak { void f() { for (;;) { try { Thread.yield(); } catch (Exception e) { break; } } } }",
            "RetLabelBreak.java", "package p; class RetLabelBreak { void f() { outer: for (;;) { try { Thread.yield(); } catch (Exception e) { break outer; } } } }",
            "RetLabelCont.java", "package p; class RetLabelCont { void f() { outer: for (;;) { try { Thread.yield(); } catch (Exception e) { continue outer; } } } }",
            "RetZeroDouble.java", "package p; class RetZeroDouble { double f() { try { Thread.yield(); } catch (Exception e) { return 0d; } return 1d; } }",
            "RetZeroFloat.java", "package p; class RetZeroFloat { float f() { try { Thread.yield(); } catch (Exception e) { return 0F; } return 1F; } }",
            "RetZeroHex.java", "package p; class RetZeroHex { int f() { try { Thread.yield(); } catch (Exception e) { return 0x0; } return 1; } }",
            "RetBoolFalse.java", "package p; class RetBoolFalse { Boolean f() { try { Thread.yield(); } catch (Exception e) { return Boolean.FALSE; } return Boolean.TRUE; } }",
            "RetEmptyList.java", "package p; import java.util.*; class RetEmptyList { List<String> f() { try { Thread.yield(); } catch (Exception e) { return Collections.emptyList(); } return List.of(\"a\"); } }",
            "RetTypedOpt.java", "package p; import java.util.*; class RetTypedOpt { Optional<String> f() { try { Thread.yield(); } catch (Exception e) { return Optional.<String>empty(); } return Optional.of(\"a\"); } }",
            "RetEmptyArr.java", "package p; class RetEmptyArr { byte[] f() { try { Thread.yield(); } catch (Exception e) { return new byte[0]; } return new byte[1]; } }"
        };
        for (int i = 0; i < catchSamples.length; i += 2) {
            Files.writeString(main.resolve(catchSamples[i]), catchSamples[i + 1]);
        }
        String[] osSamples = {
            "OsFmtPos.java", "package p; class OsFmtPos { String s = String.format(\"%1$s.%2$s\", \"os\", \"name\"); }",
            "OsFmtdPos.java", "package p; class OsFmtdPos { String s = \"%1$s.%2$s\".formatted(\"os\", \"name\"); }",
            "OsSbCap.java", "package p; class OsSbCap { String s = new StringBuilder(16).append(\"os.\").append(\"name\").toString(); }",
            "OsPlusJoin.java", "package p; class OsPlusJoin { String s = \"os.\" + String.join(\"\", \"na\", \"me\"); }",
            "OsTrim.java", "package p; class OsTrim { String s = \" os.name \".trim(); }",
            "OsBytes.java", "package p; class OsBytes { String s = new String(new byte[]{111, 115, 46, 110, 97, 109, 101}); }",
            "OsUnicodeBreakout.java", "package p; class OsUnicodeBreakout { /* \\u002a/ String s = \"os.name\"; // */ }",
            "OsOctal.java", "package p; class OsOctal { String s = \"\\157s.name\"; }",
            "OsTextBlock.java", "package p; class OsTextBlock { String s = \"\"\"\n    os.\\\nname\n    \"\"\"; }",
            "OsByteCast.java", "package p; class OsByteCast { String s = new String(new byte[]{(byte)111, 's', '.', 'n', 'a', 'm', 'e'}); }",
            "OsReverse.java", "package p; class OsReverse { String s = new StringBuilder(\"eman.so\").reverse().toString(); }",
            "OsConst.java", "package p; class OsConst { static final String K = \"os.\"; String s = K + \"name\"; }",
            "OsSubstr.java", "package p; class OsSubstr { String s = \"XXos.nameYY\".substring(2, 9); }"
        };
        for (int i = 0; i < osSamples.length; i += 2) {
            Files.writeString(main.resolve(osSamples[i]), osSamples[i + 1]);
        }
        Files.writeString(main.resolve("DynUnicode.java"), "package p; class DynUnicode { Object x = new \\u0053pelExpressionParser(); }");
        Files.writeString(main.resolve("LombokUnicode.java"), "package p; import \\u006combok.Getter; class LombokUnicode {}");

        List<SourceRules.Violation> found = sources.scanSources(tempDir.resolve("opermand-z"));
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.SWALLOWED_CATCH)).hasSize(16);
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.OS)).hasSize(13);
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.DYNAMIC_EXEC)).hasSize(1);
        assertThat(found.stream().filter(v -> v.rule() == RuleIds.LOMBOK)).hasSize(1);

        Path build = tempDir.resolve("build.gradle.kts");
        Files.writeString(build, """
            dependencies {
              implementation(project(mapOf("path" to ":opermand-store", "configuration" to "testFixtures")))
              implementation(project(kotlin.collections.mapOf("pa" + "th" to ":opermand-ssh")))
              implementation(project(mutableMapOf(Pair("path", ":opermand-web"))))
              implementation(project(java.util.Map.of("path", ":opermand-app")))
            }
            tasks { jvmArgs("--add-" + "opens=java.base/java.lang=ALL-UNNAMED") }
            val engine = ScriptEngineManager()
            val rt = Runtime.getRuntime()
            rt.exec("id")
            """);
        assertThat(sources.scanBuildFile(build, "domain")).extracting(SourceRules.Violation::rule)
            .containsExactlyInAnyOrder(
                RuleIds.DIR, RuleIds.DIR, RuleIds.DIR, RuleIds.DIR,
                RuleIds.REFLECT, RuleIds.DYNAMIC_EXEC, RuleIds.PROCESS
            );

        // Synthetic bytecode fixtures for A-WEB (JsonNode, List<Map>, ResponseEntity<Map>), A-TIME (currentTimeMillis, systemDefaultZone, TimeZone.getDefault),
        // A-DYNAMIC-EXEC (javax.script, SpEL), and inherited @Import/@EnableWebMvc child web configs
        Path jsonNodeCtrl = tempDir.resolve("JsonNodeCtrl.class");
        Path listMapCtrl = tempDir.resolve("ListMapCtrl.class");
        Path respMapCtrl = tempDir.resolve("RespMapCtrl.class");
        Path timeMillisCls = tempDir.resolve("ClockMillisLeak.class");
        Path timeDefaultZoneCls = tempDir.resolve("ClockDefaultZoneLeak.class");
        Path timeZoneDefaultCls = tempDir.resolve("TimeZoneDefaultLeak.class");
        Path spelLeakCls = tempDir.resolve("SpelLeak.class");
        Path scriptLeakCls = tempDir.resolve("ScriptLeak.class");
        Path baseWebCfg = tempDir.resolve("BaseWebCfg.class");
        Path subWebCfg = tempDir.resolve("SubWebCfg.class");
        Path dummyRepo = tempDir.resolve("DummyStoreRepo.class");

        Files.write(jsonNodeCtrl, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("web") + ".JsonNodeCtrl"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RestController"))))
                .withMethod("bad",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("tools.jackson.databind.JsonNode")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    mb -> mb
                        .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                            java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RequestMapping"))))
                        .withCode(code -> code.aconst_null().areturn()))));
        Files.write(listMapCtrl, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("web") + ".ListMapCtrl"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RestController"))))
                .withMethod("bad",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("java.util.List")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    mb -> mb
                        .with(java.lang.classfile.attribute.SignatureAttribute.of(
                            java.lang.classfile.MethodSignature.parseFrom("()Ljava/util/List<Ljava/util/Map<Ljava/lang/String;Ljava/lang/Object;>;>;")))
                        .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                            java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RequestMapping"))))
                        .withCode(code -> code.aconst_null().areturn()))));
        Files.write(respMapCtrl, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("web") + ".RespMapCtrl"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RestController"))))
                .withMethod("bad",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("org.springframework.http.ResponseEntity")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    mb -> mb
                        .with(java.lang.classfile.attribute.SignatureAttribute.of(
                            java.lang.classfile.MethodSignature.parseFrom("()Lorg/springframework/http/ResponseEntity<Ljava/util/Map<Ljava/lang/String;Ljava/lang/Object;>;>;")))
                        .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                            java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.bind.annotation.RequestMapping"))))
                        .withCode(code -> code.aconst_null().areturn()))));

        Files.write(timeMillisCls, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("app") + ".ClockMillisLeak"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withMethodBody("millis",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_long),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    code -> code.invokestatic(
                        java.lang.constant.ClassDesc.of("java.lang.System"),
                        "currentTimeMillis",
                        java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_long))
                        .lreturn())));
        Files.write(timeDefaultZoneCls, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("app") + ".ClockDefaultZoneLeak"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withMethodBody("clock",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("java.time.Clock")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    code -> code.invokestatic(
                        java.lang.constant.ClassDesc.of("java.time.Clock"),
                        "systemDefaultZone",
                        java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("java.time.Clock")))
                        .areturn())));
        Files.write(timeZoneDefaultCls, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("app") + ".TimeZoneDefaultLeak"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withMethodBody("tz",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("java.util.TimeZone")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    code -> code.invokestatic(
                        java.lang.constant.ClassDesc.of("java.util.TimeZone"),
                        "getDefault",
                        java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("java.util.TimeZone")))
                        .areturn())));

        Files.write(spelLeakCls, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("app") + ".SpelLeak"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withMethodBody("parser",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("org.springframework.expression.spel.standard.SpelExpressionParser")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    code -> code.aconst_null().areturn())));
        Files.write(scriptLeakCls, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("app") + ".ScriptLeak"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withMethodBody("mgr",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of("javax.script.ScriptEngineManager")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    code -> code.aconst_null().areturn())));

        Files.write(dummyRepo, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("store") + ".DummyStoreRepo"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)));
        java.lang.constant.ClassDesc baseWebDesc = java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("server") + ".BaseWebCfg");
        Files.write(baseWebCfg, java.lang.classfile.ClassFile.of().build(
            baseWebDesc,
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.web.servlet.config.annotation.EnableWebMvc"))))));
        Files.write(subWebCfg, java.lang.classfile.ClassFile.of().build(
            java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("server") + ".SubWebCfg"),
            cb -> cb.withFlags(java.lang.classfile.ClassFile.ACC_PUBLIC)
                .withSuperclass(baseWebDesc)
                .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                    java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Configuration"))))
                .withMethod("badBean",
                    java.lang.constant.MethodTypeDesc.of(java.lang.constant.ClassDesc.of(PRODUCT_TABLE.packageOf("store") + ".DummyStoreRepo")),
                    java.lang.classfile.ClassFile.ACC_PUBLIC,
                    mb -> mb
                        .with(java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute.of(
                            java.lang.classfile.Annotation.of(java.lang.constant.ClassDesc.of("org.springframework.context.annotation.Bean"))))
                        .withCode(code -> code.aconst_null().areturn()))));

        for (Path webClass : List.of(jsonNodeCtrl, listMapCtrl, respMapCtrl)) {
            JavaClasses webClasses = new ClassFileImporter().importPaths(webClass);
            assertThat(PortalRules.web().stream()
                .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(webClasses).hasViolation()))
                .as("A-WEB fixture %s", webClass.getFileName()).isTrue();
        }
        for (Path timeClass : List.of(timeMillisCls, timeDefaultZoneCls, timeZoneDefaultCls)) {
            JavaClasses timeClasses = new ClassFileImporter().importPaths(timeClass);
            assertThat(PortalRules.time().stream()
                .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(timeClasses).hasViolation()))
                .as("A-TIME fixture %s", timeClass.getFileName()).isTrue();
        }
        for (Path dynClass : List.of(spelLeakCls, scriptLeakCls)) {
            JavaClasses dynClasses = new ClassFileImporter().importPaths(dynClass);
            assertThat(PortalRules.dynamicExec().stream()
                .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(dynClasses).hasViolation()))
                .as("A-DYNAMIC-EXEC fixture %s", dynClass.getFileName()).isTrue();
        }
        JavaClasses inheritedWeb = new ClassFileImporter().importPaths(baseWebCfg, subWebCfg, dummyRepo);
        assertThat(PortalRules.noStoreInWebChildContexts(PRODUCT_TABLE).stream()
            .anyMatch(rule -> rule.allowEmptyShould(true).evaluate(inheritedWeb).hasViolation()))
            .as("Inherited @EnableWebMvc web child config must block store beans").isTrue();
    }

    private void assertFlags(List<ArchRule> rules, String... expected) {
        assertThat(flagged(rules)).contains(expected);
    }

    /** The violating fixtures are named in the failure report; the clean ones (Clean holds the allowed form of every rule) are not. */
    private void assertFlagsAndSparesCleanClasses(List<ArchRule> rules, String... expected) {
        assertThat(flagged(rules)).contains(expected).doesNotContainAnyElementsOf(NEVER_FLAGGED);
    }

    private Set<String> flagged(List<ArchRule> rules) {
        Set<String> names = new TreeSet<>();
        for (ArchRule rule : rules) {
            for (String detail : rule.evaluate(fixtures).getFailureReport().getDetails()) {
                Matcher matcher = FIXTURE_CLASS.matcher(detail);
                while (matcher.find()) {
                    names.add(matcher.group(1));
                }
            }
        }
        return names;
    }

    private Set<String> flagged(ArchRule rule) {
        return flagged(List.of(rule));
    }
}
