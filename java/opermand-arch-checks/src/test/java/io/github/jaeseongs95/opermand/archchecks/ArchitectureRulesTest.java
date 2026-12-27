package io.github.jaeseongs95.opermand.archchecks;

import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import io.github.jaeseongs95.opermand.testing.VeridgerCase;
import io.github.jaeseongs95.opermand.testing.VeridgerKind;

/**
 * The design rules over the product: every class of every product module (opermand-domain ... opermand-migrate), their Java sources and their build files.
 * Cases A-* ; RuleFixturesTest proves that each rule can fail.
 */
@VeridgerKind("INT")
@TestInstance(Lifecycle.PER_CLASS)
class ArchitectureRulesTest {

    private static final ModuleTable TABLE = ModuleTable.product();
    private static final SourceRules SOURCES = new SourceRules(TABLE);

    // One import for the whole class (PER_CLASS lifecycle): instance fields, not static state.
    private JavaClasses product;
    private JavaClasses nonMainProduct;
    private Path root;
    private List<String> modules;
    private List<SourceRules.Violation> cachedSourceViolations;
    private List<SourceRules.Violation> cachedBuildFileViolations;

    @BeforeAll
    void importProduct() {
        // System.getProperty is allowed here: a JUnit test outside Spring reads the value Gradle's systemProperty sets; A-ENV and Principles 3.5 bind the product code.
        root = Path.of(System.getProperty("portal.arch.root"));
        modules = List.of(System.getProperty("portal.arch.modules").split(","));
        Path[] classDirectories = Arrays.stream(System.getProperty("portal.arch.classes").split(",")).map(Path::of).filter(Files::isDirectory).toArray(Path[]::new);
        product = new ClassFileImporter().importPaths(classDirectories);
        String nonMainProp = System.getProperty("portal.arch.nonMainClasses", "");
        Path[] nonMainDirectories = nonMainProp.isEmpty()
            ? new Path[0]
            : Arrays.stream(nonMainProp.split(",")).map(Path::of).filter(Files::isDirectory).toArray(Path[]::new);
        nonMainProduct = nonMainDirectories.length == 0
            ? new ClassFileImporter().importClasses()
            : new ClassFileImporter().importPaths(nonMainDirectories);
        List<SourceRules.Violation> sourceAll = new ArrayList<>();
        modules.forEach(module -> sourceAll.addAll(SOURCES.scanSources(root.resolve(module))));
        Path buildLogicDir = root.resolve("build-logic");
        if (Files.isDirectory(buildLogicDir.resolve("src/main/java"))) {
            sourceAll.addAll(SOURCES.scanSources(buildLogicDir));
        }
        cachedSourceViolations = List.copyOf(sourceAll);
        List<SourceRules.Violation> buildAll = new ArrayList<>(SOURCES.scanBuildFile(root.resolve("build.gradle.kts"), null));
        Path settingsFile = root.resolve("settings.gradle.kts");
        if (Files.isRegularFile(settingsFile)) {
            buildAll.addAll(SOURCES.scanBuildFile(settingsFile, null));
        }
        Path buildLogicBuild = root.resolve("build-logic").resolve("build.gradle.kts");
        if (Files.isRegularFile(buildLogicBuild)) {
            buildAll.addAll(SOURCES.scanBuildFile(buildLogicBuild, null));
        }
        Path buildLogicSettings = root.resolve("build-logic").resolve("settings.gradle.kts");
        if (Files.isRegularFile(buildLogicSettings)) {
            buildAll.addAll(SOURCES.scanBuildFile(buildLogicSettings, null));
        }
        modules.forEach(module -> buildAll.addAll(SOURCES.scanBuildFile(root.resolve(module).resolve("build.gradle.kts"), module.substring("opermand-".length()))));
        cachedBuildFileViolations = List.copyOf(buildAll);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0299")
    @Test
    void theProductClassesWereImported() {
        assertThat(modules).contains("opermand-domain", "opermand-app", "opermand-store", "opermand-ssh", "opermand-desktop", "opermand-web", "opermand-server", "opermand-client", "opermand-migrate");
        assertThat(product.contain("io.github.jaeseongs95.opermand.server.PortalServerApplication"))
            .as("the product classes were imported: a rule over nothing proves nothing").isTrue();
    }

    /**
     * S2-AR-01: the classes of the three modules stage 2 added are in the scope of A-UTIL, A-DOMAIN and A-OPTIONAL-SLOT and break none of them.
     * {@link #check} lets a rule pass over no class at all.
     * This test first proves that each module's package holds imported classes, then runs the three rules on those classes alone with no empty pass.
     */
    @VeridgerCase("SSH_PORTAL-TC-INT-0300")
    @Test
    @DisplayName("S2-AR-01: the classes of opermand-domain, opermand-app and opermand-store are in the scope of A-UTIL, A-DOMAIN and A-OPTIONAL-SLOT, and the three rules find no violation in them")
    void s2_ar_01_stage2ModulesAreUnderUtilDomainAndOptionalSlot() {
        assertThat(modules).contains("opermand-domain", "opermand-app", "opermand-store");
        List<String> stage2Packages = List.of(TABLE.packageOf("domain"), TABLE.packageOf("app"), TABLE.packageOf("store"));
        for (String stage2Package : stage2Packages) {
            assertThat(product.stream().filter(c -> c.getPackageName().startsWith(stage2Package + ".")).count()).as("classes below %s", stage2Package).isPositive();
        }
        assertThat(product.contain(TABLE.packageOf("domain") + ".operation.Operation")).isTrue();
        assertThat(product.contain(TABLE.packageOf("app") + ".journal.RestartRecovery")).isTrue();
        assertThat(product.contain(TABLE.packageOf("store") + ".journal.JdbcRestartRecovery")).isTrue();
        JavaClasses stage2 = product.that(DescribedPredicate.describe("in opermand-domain, opermand-app or opermand-store",
            (JavaClass c) -> stage2Packages.stream().anyMatch(p -> c.getPackageName().equals(p) || c.getPackageName().startsWith(p + "."))));
        assertThat(stage2.size()).isPositive();
        List<ArchRule> rules = new ArrayList<>();
        rules.addAll(PortalRules.util());
        rules.addAll(PortalRules.domain(TABLE));
        rules.addAll(PortalRules.optionalSlot());
        rules.forEach(rule -> rule.check(stage2));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0301")
    @Test
    void a_out_noStandardStreams() {
        check(PortalRules.out());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0302")
    @Test
    void a_stack_noPrintStackTrace() {
        check(PortalRules.stack());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0303")
    @Test
    void a_value_noValueAnnotation() {
        check(PortalRules.value());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0304")
    @Test
    void a_env_noEnvironmentOrSystemProperty() {
        check(PortalRules.env());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0305")
    @Test
    void a_json_noOwnJsonMapper() {
        check(PortalRules.json());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0306")
    @Test
    void a_string_noStringCopyOrIntern() {
        check(PortalRules.string());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0307")
    @Test
    void a_jdbc_noOwnJdbcAccess() {
        check(PortalRules.jdbc());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0308")
    @Test
    void a_web_oneAdviceAndRecordBoundaries() {
        check(PortalRules.web());
        long advices = product.stream().filter(c -> c.isAnnotatedWith("org.springframework.web.bind.annotation.RestControllerAdvice")
            || c.isAnnotatedWith("org.springframework.web.bind.annotation.ControllerAdvice")).count();
        assertThat(advices).as("at most one controller advice (Principles 3.8)").isLessThanOrEqualTo(1);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0309")
    @Test
    void a_util_noStaticOnlyBusinessHelpers() {
        check(PortalRules.util());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0310")
    @Test
    void a_dip_noGetBean() {
        check(PortalRules.dependencyInjection());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0311")
    @Test
    void a_encap_noPublicMutableFields() {
        check(PortalRules.encapsulation());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0312")
    @Test
    @DisplayName("S3-AB-05: A-NO-UOE is the rule A-LSP: no class of any module, opermand-ssh and opermand-app included, throws UnsupportedOperationException")
    void a_lsp_noUnsupportedOperation() {
        check(PortalRules.unsupported());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0313")
    @Test
    @DisplayName("S3-AB-02: A-MINA: only the classes of opermand-ssh use org.apache.sshd")
    void a_mina_onlyPortalSshUsesMina() {
        check(PortalRules.mina(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0314")
    @Test
    @DisplayName("S3-AB-03: A-NO-LOCAL-PROCESS: no class of opermand-ssh starts a local process")
    void a_noLocalProcess_portalSshStartsNoProcess() {
        check(PortalRules.noLocalProcess(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0315")
    @Test
    @DisplayName("S3-AB-04: A-NO-RETRY-EXEC: ssh.exec and the RemoteExecutor implementations use no @Retryable, RetryTemplate or @ConcurrencyLimit")
    void a_noRetryExec_execIsNeverSentAgain() {
        check(PortalRules.noRetryExec(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0316")
    @Test
    @DisplayName("S3-AB-09: A-SSH-NO-PLATFORM-BRANCH: opermand-ssh does not branch on TargetOs outside a TargetPlatform")
    void a_sshNoPlatformBranch_theOsIsChosenByThePlatformList() {
        check(PortalRules.noPlatformBranch(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0317")
    @Test
    @DisplayName("S3-AB-06: A-REMOTE-RESULT: the ports of app.remote answer with sealed results or records, not Optional or boolean")
    void a_remoteResult_portsAnswerWithSealedResults() {
        check(PortalRules.remoteResult(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0318")
    @Test
    @DisplayName("S3-AB-10: A-AUDIT-BOUNDARY: a public method of app.execution or app.file does not declare AuditFailedException")
    void a_auditBoundary_auditFailureIsConvertedAtTheUseCase() {
        check(PortalRules.auditBoundary(TABLE));
    }

    /**
     * S3-AB-08: the stage 3 rules are not vacuous over opermand-ssh. {@link #check} lets a rule pass over no class at all, which is right while the module has only
     * {@code package-info}; so this test says the other half: as soon as opermand-ssh has a Java source besides package-info, its compiled classes are among the
     * imported ones, and the rules that name the ssh package are run over exactly those classes.
     */
    @VeridgerCase("SSH_PORTAL-TC-INT-0319")
    @Test
    @DisplayName("S3-AB-08: when opermand-ssh has Java sources, its compiled classes are in the scope of A-MINA, A-NO-LOCAL-PROCESS, A-NO-RETRY-EXEC and A-SSH-NO-PLATFORM-BRANCH")
    void s3_ab_08_portalSshClassesAreInScope() throws IOException {
        Path sources = root.resolve("opermand-ssh").resolve("src").resolve("main").resolve("java");
        long sourceFiles = 0;
        if (Files.isDirectory(sources)) {
            try (Stream<Path> walk = Files.walk(sources)) {
                sourceFiles = walk.filter(p -> p.toString().endsWith(".java") && !"package-info.java".equals(p.getFileName().toString())).count();
            }
        }
        String ssh = TABLE.packageOf("ssh");
        JavaClasses sshClasses = product.that(DescribedPredicate.describe("in opermand-ssh", (JavaClass c) -> c.getPackageName().equals(ssh) || c.getPackageName().startsWith(ssh + ".")));
        assertThat(sourceFiles == 0 || !sshClasses.isEmpty())
            .as("opermand-ssh has %d Java sources besides package-info, so its compiled classes must have been imported (a rule over nothing proves nothing)", sourceFiles).isTrue();
        List<ArchRule> rules = new ArrayList<>();
        rules.addAll(PortalRules.noLocalProcess(TABLE));
        rules.addAll(PortalRules.noRetryExec(TABLE));
        rules.addAll(PortalRules.noPlatformBranch(TABLE));
        rules.forEach(rule -> rule.allowEmptyShould(true).check(sshClasses));
        PortalRules.mina(TABLE).forEach(rule -> rule.allowEmptyShould(true).check(product));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0320")
    @Test
    void a_time_noWallClockWithoutClock() {
        check(PortalRules.time());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0321")
    @Test
    void a_os_noOperatingSystemJudgement() {
        check(PortalRules.os());
        checkNonMain(PortalRules.os(PortalRules.NON_MAIN_OS_ALLOWED));
        assertThat(sourceViolations(RuleIds.OS)).isEmpty();
        assertThat(buildFileViolations(RuleIds.OS)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0322")
    @Test
    void a_native_onlyAllowlistedClassesUseNativeOrFfm() {
        check(PortalRules.nativeAccess(PortalRules.NATIVE_ALLOWED));
        checkNonMain(PortalRules.nativeAccess(PortalRules.NON_MAIN_NATIVE_ALLOWED));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0323")
    @Test
    void a_thread_noOwnThreads() {
        check(PortalRules.thread());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0324")
    @Test
    void a_process_onlyListedClassesStartProcesses() {
        check(PortalRules.process(PortalRules.PROCESS_ALLOWED));
        checkNonMain(PortalRules.process(PortalRules.NON_MAIN_PROCESS_ALLOWED));
        assertThat(buildFileViolations(RuleIds.PROCESS)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-1187")
    @Test
    @DisplayName("A-DYNAMIC-EXEC: no main, non-main, or build file uses dynamic script or expression evaluation")
    void a_dynamicExec_noDynamicCodeEvaluation() {
        assertThat(sourceViolations(RuleIds.DYNAMIC_EXEC)).isEmpty();
        assertThat(buildFileViolations(RuleIds.DYNAMIC_EXEC)).isEmpty();
        ArchRule noScriptBytecode = com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses()
            .should().dependOnClassesThat().resideInAPackage("javax.script..")
            .allowEmptyShould(true)
            .as(RuleIds.DYNAMIC_EXEC + ": no class depends on javax.script");
        check(List.of(noScriptBytecode));
        checkNonMain(List.of(noScriptBytecode));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0325")
    @Test
    void a_dir_moduleDependencyDirection() {
        check(PortalRules.direction(TABLE));
        assertThat(buildFileViolations(RuleIds.DIR)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0326")
    @Test
    void a_domain_domainDependsOnTheJdkOnly() {
        check(PortalRules.domain(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0327")
    @Test
    void a_cycle_noPackageCycleInAnyModule() {
        check(PortalRules.cycles(TABLE.mayUse().keySet().stream().sorted().map(TABLE::packageOf).toList()));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0328")
    @Test
    void a_lombok_noLombok() {
        check(PortalRules.lombok());
        checkNonMain(PortalRules.lombok());
        assertThat(sourceViolations(RuleIds.LOMBOK)).isEmpty();
        assertThat(buildFileViolations(RuleIds.LOMBOK)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0329")
    @Test
    void a_reflect_noSetAccessibleAddOpensOrPreview() {
        check(PortalRules.reflect());
        checkNonMain(PortalRules.reflect());
        assertThat(buildFileViolations(RuleIds.REFLECT)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0330")
    @Test
    void a_optionalSlot_optionalIsOnlyAReturnType() {
        check(PortalRules.optionalSlot());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0331")
    @Test
    void a_optionalGet_noOptionalGet() {
        check(PortalRules.optionalGet());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0332")
    @Test
    @DisplayName("S3-AB-07: A-NO-CHARSET-DEFAULT is the rule A-CHARSET: no class of any module, opermand-ssh included, converts bytes and text without a Charset")
    void a_charset_noDefaultCharset() {
        check(PortalRules.charset());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0333")
    @Test
    void a_sleep_noThreadSleep() {
        check(PortalRules.sleep());
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0334")
    @Test
    @DisplayName("A-TX-BOUNDARY & A-SWALLOWED-CATCH: TX boundaries belong only in app and no @Transactional method performs file I/O or swallows exceptions")
    void a_txBoundary_storeSetsNoTransactionBoundary() {
        check(PortalRules.transactionBoundary(TABLE));
        assertThat(sourceViolations(RuleIds.SWALLOWED_CATCH)).isEmpty();
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0335")
    @Test
    @DisplayName("A-MCP-TOOL: every MCP tool is a dedicated final *McpTool class in web.mcp.tool and no class registers SyncToolSpecification outside Public/UiToolDefinitions")
    void a_mcpTool_toolsFollowSingleClassContract() {
        String mcpToolInterface = TABLE.packageOf("web") + ".mcp.McpTool";
        long toolImplCount = product.stream()
            .filter(c -> !c.isInterface() && c.isAssignableTo(mcpToolInterface))
            .count();
        assertThat(toolImplCount)
            .as("all 24 McpTool implementations must be imported so A-MCP-TOOL is non-vacuous")
            .isEqualTo(24);
        check(PortalRules.mcpTools(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0336")
    @Test
    @DisplayName("A-RFB-ISOLATION: only opermand-desktop.rfb accesses com.shinyhut.vernacular")
    void a_rfbIsolation() {
        check(PortalRules.rfb(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0337")
    @Test
    @DisplayName("A-STARTUP-SEQUENCE: only StartupSequence implements SmartInitializingSingleton")
    void a_singleSmartInitializingSingleton() {
        check(PortalRules.startupSequence(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0338")
    @Test
    @DisplayName("A-OAUTH-APP-ISOLATION: no class in opermand-app outside app.oauth depends on app.oauth")
    void a_oauthAppIsolation() {
        String oauthPkg = TABLE.packageOf("app") + ".oauth";
        long oauthClassCount = product.stream()
            .filter(c -> c.getPackageName().equals(oauthPkg) || c.getPackageName().startsWith(oauthPkg + "."))
            .count();
        assertThat(oauthClassCount)
            .as("opermand-app oauth classes must be imported so A-OAUTH-APP-ISOLATION is non-vacuous")
            .isPositive();
        check(PortalRules.oauthAppIsolation(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0339")
    @Test
    @DisplayName("A-WEB-PORT-ISOLATION: web.mcp and web.admin never depend on each other in either direction")
    void a_webPortIsolation() {
        String mcpPkg = TABLE.packageOf("web") + ".mcp";
        String adminPkg = TABLE.packageOf("web") + ".admin";
        long mcpClassCount = product.stream()
            .filter(c -> c.getPackageName().equals(mcpPkg) || c.getPackageName().startsWith(mcpPkg + "."))
            .count();
        long adminClassCount = product.stream()
            .filter(c -> c.getPackageName().equals(adminPkg) || c.getPackageName().startsWith(adminPkg + "."))
            .count();
        assertThat(mcpClassCount)
            .as("web.mcp classes must be imported so A-WEB-PORT-ISOLATION is non-vacuous")
            .isPositive();
        assertThat(adminClassCount)
            .as("web.admin classes must be imported so A-WEB-PORT-ISOLATION is non-vacuous")
            .isPositive();
        check(PortalRules.webPortIsolation(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0340")
    @Test
    @DisplayName("A-EXPLICIT-WIRING: domain/app/ssh/desktop/migrate and concrete store classes avoid stereotypes, @Autowired, and @ComponentScan")
    void a_explicitWiring() {
        check(PortalRules.explicitWiring(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0341")
    @Test
    @DisplayName("A-WEB-NO-STORE: McpWebConfiguration and AdminWebConfiguration never depend on opermand-store")
    void a_noStoreInWebChildContexts() {
        check(PortalRules.noStoreInWebChildContexts(TABLE));
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0342")
    @Test
    @DisplayName("audit_record is append-only; no product source or SQL script contains UPDATE, DELETE, MERGE, TRUNCATE, DROP, ALTER, ALTER DEFAULT PRIVILEGES, CREATE FUNCTION, DO, EXECUTE, DROP SCHEMA, DROP OWNED, REASSIGN OWNED, GRANT, REVOKE, COPY FROM, ON CONFLICT DO UPDATE, POLICY, RULE, or TRIGGER mutations against audit_record")
    void s4_as_02_auditRecordIsAppendOnly() throws IOException {
        List<String> violations = new ArrayList<>();
        int javaCount = 0;
        int sqlCount = 0;
        for (String module : modules) {
            Path mainDir = root.resolve(module).resolve("src").resolve("main");
            if (!Files.isDirectory(mainDir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(mainDir)) {
                List<Path> files = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".sql"))
                    .toList();
                for (Path file : files) {
                    String text = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
                    boolean isJava = file.toString().endsWith(".java");
                    if (isJava) {
                        javaCount++;
                    } else {
                        sqlCount++;
                    }
                    boolean violated = isJava
                        ? hasAuditRecordMutationInJava(text)
                        : hasAuditRecordMutation(text);
                    if (violated) {
                        violations.add(root.relativize(file).toString());
                    }
                }
            }
        }
        assertThat(javaCount).as("at least one src/main Java file must be scanned").isPositive();
        assertThat(sqlCount).as("at least one src/main SQL file must be scanned").isPositive();
        assertThat(violations).as("audit_record must remain strictly append-only across all src/main Java and SQL files").isEmpty();
    }

    static boolean hasAuditRecordMutation(String text) {
        return AuditRecordSqlScanner.hasAuditRecordMutation(text);
    }

    static boolean hasAuditRecordMutationInJava(String javaSource) {
        return AuditRecordSqlScanner.hasAuditRecordMutationInJava(javaSource);
    }

    @VeridgerCase("SSH_PORTAL-TC-INT-0343")
    @Test
    @DisplayName("hasAuditRecordMutation catches schema-qualified, 3-part, quoted, nested-comment, multi-table, trigger, ONLY, and chained DDL mutations while sparing append-only SQL")
    void s4_as_02_auditRecordMutationDetectorCatchesEvasions() {
        assertThat(hasAuditRecordMutation("DELETE audit_record WHERE id = 1")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM ONLY audit_record WHERE id = '1'")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM ONLY public.audit_record WHERE id = '1'")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM db.public.audit_record WHERE id = 1;")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM \"db\".\"public\".\"audit_record\" WHERE id = 1;")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE /* bypass */ FROM ONLY \"audit_record\" WHERE id = '1'")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE /* a /* b */ c */ FROM audit_record WHERE id = 1;")).isTrue();
        assertThat(hasAuditRecordMutation("UPDATE public.audit_record SET action = 'x'")).isTrue();
        assertThat(hasAuditRecordMutation("UPDATE ONLY audit_record SET note = 'tampered'")).isTrue();
        assertThat(hasAuditRecordMutation("UPDATE \"audit_record\" SET action = 'x'")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE /* bypass */ FROM audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("MERGE INTO audit_record USING src ON (1=0) WHEN MATCHED THEN DELETE")).isTrue();
        assertThat(hasAuditRecordMutation("MERGE INTO ONLY audit_record USING src ON (1=0) WHEN MATCHED THEN DELETE")).isTrue();
        assertThat(hasAuditRecordMutation("TRUNCATE ONLY audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("TRUNCATE TABLE ONLY audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("TRUNCATE other_table, audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("TRUNCATE TABLE other_table, audit_record CASCADE;")).isTrue();
        assertThat(hasAuditRecordMutation("TRUNCATE TABLE ONLY other_table, ONLY public.audit_record CASCADE;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TABLE IF EXISTS audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TABLE IF EXISTS other_table, audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TABLE IF EXISTS audit_record, other_table;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TRIGGER trg_audit_record ON audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TRIGGER IF EXISTS trg_audit_record ON db.public.audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TRIGGER trg_audit_record ON audit_record RENAME TO trg_other;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP RULE protect_audit ON audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE public.\"audit_record\" DROP COLUMN action")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE ONLY audit_record DROP COLUMN note")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DISABLE TRIGGER ALL")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DROP CONSTRAINT pk_audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DROP CONSTRAINT IF EXISTS pk_audit_record")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_action, DROP COLUMN note")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_bypass CHECK (true), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_bypass CHECK (true), DISABLE TRIGGER ALL;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_bypass CHECK (1=1), RENAME TO audit_record_bak;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_bypass CHECK (action <> ')'), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_unclosed CHECK (true")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record RENAME TO x")).isTrue();
        assertThat(hasAuditRecordMutation("INSERT INTO t (note) VALUES ('/*');\nDELETE FROM audit_record WHERE id = 1;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT '--'; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $$/*$$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $tag$--$tag$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT E'\\\\'; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (action = $$);$$), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (action = $$);$$), DISABLE TRIGGER ALL;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (action = $tag$);$tag$), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (action = E'\\');'), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (action = e'\\');'), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (\"col)\" <> ''), DROP COLUMN note;")).isTrue();
        assertThat(hasAuditRecordMutation("PREPARE p AS UPDATE audit_record SET note = 'x';")).isTrue();
        assertThat(hasAuditRecordMutation("PREPARE p AS DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE r record; BEGIN FOR r IN SELECT 1 LOOP UPDATE audit_record SET note='x'; END LOOP; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE r record; BEGIN FOR r IN SELECT 1 LOOP DELETE FROM audit_record; END LOOP; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE x int; BEGIN x := (WITH d AS (DELETE FROM audit_record RETURNING 1) SELECT count(*) FROM d); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE x int; BEGIN x = (WITH d AS (DELETE FROM audit_record RETURNING 1) SELECT count(*) FROM d); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE x int DEFAULT (WITH d AS (DELETE FROM audit_record RETURNING 1) SELECT count(*) FROM d); BEGIN END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE q text := 'SELECT 1'; BEGIN IF true THEN q := 'DELETE FROM audit_record'; END IF; EXECUTE q; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE q text; BEGIN CASE WHEN true THEN q := 'DELETE FROM audit_record'; END CASE; EXECUTE q; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE other_table RENAME TO audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("REASSIGN OWNED BY app_user TO evil_user;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE pg_catalog.format('DELETE FROM %I', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE pg_catalog.concat('DELETE FROM ', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('%s FROM %I', VARIADIC ARRAY['DELETE', 'audit_record']); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE chr(68) || 'ELETE FROM audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE replace('XDELETE FROM audit_record', 'X', ''); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE reverse('drocer_tidua MORF ETELED'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE substr('XXDELETE FROM audit_record', 3); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE substring('XXDELETE FROM audit_record' FROM 3); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE overlay('INSERT FROM audit_record' PLACING 'DELETE' FROM 1 FOR 6); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE array_to_string(ARRAY['DELETE','FROM','audit_record'], ' '); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE q text; BEGIN SELECT 'DELETE FROM audit_record' INTO q; EXECUTE q; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('%9999999999999$s', 'DELETE FROM audit_record'); END $$;")).isFalse();
        assertThat(hasAuditRecordMutationInJava("String s = new StringBuilder(\"DELETE \").append(\"FROM audit_record\").toString();")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = new StringBuffer(\"DELETE \").append(\"FROM audit_record\").toString();")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = \"DELETE \".concat(\"FROM audit_record\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = \"DELETE \" + String.format(\"FROM %s\", \"audit_record\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = \"DELETE \" + String.join(\" \", \"FROM\", \"audit_record\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = \"%s\".formatted(String.join(\" \", \"DELETE\", \"FROM\", \"audit_record\"));")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = String.format(Locale.of(\"en\"), \"%s FROM audit_record\", \"DELETE\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = String.format(Locale.forLanguageTag(\"en\"), \"%s FROM audit_record\", \"DELETE\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = \"DELETE FROM \" + (flag ? \"audit_record\" : \"other\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = MessageFormat.format(\"{0} FROM {1}\", \"DELETE\", \"audit_record\");")).isTrue();
        assertThat(hasAuditRecordMutationInJava("String s = String.format(\"%9999999999999$s\", \"audit_record\");")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT 'x' AS delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("DROP TRIGGER \"trg-audit\" ON audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP TRIGGER \"trg with space\" ON \"public\".\"audit_record\";")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OR REPLACE RULE protect_audit AS ON DELETE TO audit_record DO INSTEAD NOTHING;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE RULE \"rule-audit\" AS ON UPDATE TO public.audit_record DO INSTEAD NOTHING;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN DELETE FROM audit_record; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $body$ BEGIN UPDATE audit_record SET note = 'x'; END $body$;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE FUNCTION f() RETURNS void AS $$ BEGIN DELETE FROM audit_record; END; $$ LANGUAGE plpgsql;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OR REPLACE PROCEDURE p() LANGUAGE plpgsql AS $p$ BEGIN TRUNCATE audit_record; END; $p$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $outer$ BEGIN EXECUTE $inner$DELETE FROM audit_record$inner$; END $outer$;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE TRIGGER trg_bad BEFORE INSERT ON audit_record FOR EACH ROW EXECUTE FUNCTION f();")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OR REPLACE CONSTRAINT TRIGGER \"trg-bad\" AFTER UPDATE OF note ON public.audit_record FOR EACH ROW EXECUTE FUNCTION f();")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit_record\";")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"\\0061udit_record\";")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!005Frecord\" UESCAPE '!';")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!+00005Frecord\" UESCAPE '!';")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM public.U&\"audit_\\+000072ecord\";")).isTrue();
        assertThat(hasAuditRecordMutationInJava("// don't mutate\nclass X { String q = \"DELETE /* x */ FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"DELETE \" + \"FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String a = \"User's profile\"; String q = \"DELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String a = \"--\"; String q = \"DELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String a = \"/*\"; String q = \"DELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String a = \"$$\"; String q = \"DELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { char c = '\"'; String q = \"DELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\"\"\nDEL\\\nETE\\sFROM\\saudit_record\n\"\"\"; }")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN INSERT INTO audit_record (id) VALUES (1); END $$;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT U&\"other_table\";")).isFalse();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\"\"\nINSERT INTO audit_record (id) VALUES (1)\n\"\"\"; }")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_action;")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_action CHECK (action IN ('a'))")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_x CHECK (1=1)")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_action CHECK (CASE action WHEN 'A''B' THEN 1 ELSE 0 END = 1);")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_action CHECK (action <> $$);$$);")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record ADD CONSTRAINT ck_audit_record_action CHECK (action <> E'\\');');")).isFalse();
        assertThat(hasAuditRecordMutation("INSERT INTO audit_record (id, action) VALUES (1, 'ok')")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT * FROM audit_record ORDER BY id")).isFalse();
        assertThat(hasAuditRecordMutation("DROP TABLE IF EXISTS other_table;\nSELECT * FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_record DROP CONSTRAINT ck_audit_record_action CASCADE;")).isTrue();
        // Arbitrarily deep nested dollar quoting (no depth fail-open)
        assertThat(hasAuditRecordMutation(wrapDollarQuotes("DELETE FROM audit_record;", 9))).isTrue();
        assertThat(hasAuditRecordMutation(wrapDollarQuotes("DELETE FROM audit_record;", 10))).isTrue();
        assertThat(hasAuditRecordMutation(wrapDollarQuotes("DELETE FROM audit_record;", 25))).isTrue();
        assertThat(hasAuditRecordMutation(wrapDollarQuotes("INSERT INTO audit_record (id) VALUES (1);", 10))).isFalse();
        // Unicode / non-ASCII dollar-quote tags must not leak comments or quotes into trailing SQL
        assertThat(hasAuditRecordMutation("SELECT $가$/*$가$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $가$'$가$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $가$--$가$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $é$'$é$; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT $a$'$a$; DELETE FROM audit_record;")).isTrue();
        // UESCAPE with zero whitespace and/or SQL comments
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!005Frecord\"UESCAPE '!';")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!005Frecord\" /* c */ UESCAPE '!';")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!005Frecord\" -- c\nUESCAPE '!';")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit!005Frecord\"/*c*/UESCAPE/*c*/'!';")).isTrue();
        // Upsert, COPY FROM, GRANT, REVOKE, non-ASCII schemas, and dynamic EXECUTE strings
        assertThat(hasAuditRecordMutation("INSERT INTO audit_record (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET note = 'x';")).isTrue();
        assertThat(hasAuditRecordMutation("INSERT INTO audit_record (id) VALUES (1) ON CONFLICT DO NOTHING;")).isFalse();
        assertThat(hasAuditRecordMutation("COPY audit_record FROM '/tmp/evil.csv';")).isTrue();
        assertThat(hasAuditRecordMutation("COPY public.\"audit_record\" FROM STDIN;")).isTrue();
        assertThat(hasAuditRecordMutation("COPY audit_record (id, action) FROM PROGRAM 'cat /tmp/evil';")).isTrue();
        assertThat(hasAuditRecordMutation("COPY audit_record TO STDOUT;")).isFalse();
        assertThat(hasAuditRecordMutation("GRANT UPDATE, DELETE ON audit_record TO app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("GRANT ALL ON TABLE public.audit_record TO PUBLIC;")).isTrue();
        assertThat(hasAuditRecordMutation("REVOKE INSERT ON audit_record FROM app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE 내스키마.audit_record RENAME TO x;")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM 내스키마.audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DELETE FROM \"스 키 마\".\"audit_record\";")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE E'\\x44ELETE FROM audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE U&'\\0044ELETE FROM audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE U&'!0044ELETE FROM audit_record'/*c*/UESCAPE '!'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE TRIGGER \"t ON audit_record\" AFTER INSERT ON other_table EXECUTE FUNCTION f();")).isFalse();
        // JLS Unicode and octal escapes inside Java literals and concatenation
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\\u0044ELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\\uu0044ELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \\u0022DELETE FROM audit_record\\u0022; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\\104ELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"DEL\" + \"ETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = 'D' + \"ELETE FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\\\\u0044ELETE FROM audit_record\"; }")).isFalse();
        assertThat(hasAuditRecordMutationInJava("class X { String q = \"\\u005cu0044ELETE FROM audit_record\"; }")).isFalse();
        // Schema-wide grants/revokes, partition/inheritance, RLS policies, schema/owned drops & renames, EXECUTE/Java assembly, and backticks
        assertThat(hasAuditRecordMutation("GRANT ALL ON ALL TABLES IN SCHEMA public TO u;")).isTrue();
        assertThat(hasAuditRecordMutation("GRANT DELETE ON ALL TABLES IN SCHEMA public TO u;")).isTrue();
        assertThat(hasAuditRecordMutation("REVOKE ALL ON ALL TABLES IN SCHEMA public FROM u;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_parent ATTACH PARTITION audit_record FOR VALUES IN (1);")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE audit_parent DETACH PARTITION audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE child_tbl INHERIT audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER TABLE child_tbl NO INHERIT audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE POLICY p ON audit_record FOR DELETE USING (true);")).isTrue();
        assertThat(hasAuditRecordMutation("DROP POLICY p ON audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP POLICY IF EXISTS p ON public.audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER POLICY p ON audit_record USING (true);")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE POLICY p ON other_table FOR DELETE USING (true);")).isFalse();
        assertThat(hasAuditRecordMutation("DROP POLICY p ON other_table;")).isFalse();
        assertThat(hasAuditRecordMutation("DROP SCHEMA public CASCADE;")).isTrue();
        assertThat(hasAuditRecordMutation("DROP SCHEMA empty_schema;")).isFalse();
        assertThat(hasAuditRecordMutation("DROP OWNED BY app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER SCHEMA public RENAME TO old_pub;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE 'DEL'\n'ETE FROM audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE ('DELETE FROM audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE 'DELETE FROM ' || 'audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('DELETE FROM %I', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('%1$s FROM %2$I', 'DELETE', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('%-10s FROM %I', 'DELETE', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('UPDATE %2$I %1$s', 'SET note = ''x''', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE concat('DELETE FROM ', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE concat_ws(' ', 'DELETE', 'FROM', 'audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE 'DELETE FROM ' || quote_ident('audit_record'); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE format('%s FROM %s', 'DELETE', quote_ident('audit_record')); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE q text := 'DELETE FROM audit_record'; BEGIN EXECUTE q; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE q text; BEGIN q := 'DELETE FROM ' || 'audit_record'; EXECUTE q; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ DECLARE t text := 'audit_record'; BEGIN EXECUTE format('DELETE FROM %I', t); END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE FUNCTION f() RETURNS void AS 'BEGIN DELETE FROM audit_record; END;' LANGUAGE plpgsql;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE FUNCTION f() RETURNS void AS 'BEGIN UPDATE public.audit_record SET note=''x''; END;' LANGUAGE plpgsql;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OR REPLACE PROCEDURE p() LANGUAGE plpgsql AS 'BEGIN TRUNCATE audit_record; END;';")).isTrue();
        assertThat(hasAuditRecordMutation("DO 'BEGIN DELETE FROM audit_record; END;' LANGUAGE plpgsql;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT DELETE ON TABLES TO app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER DEFAULT PRIVILEGES GRANT ALL ON TABLES TO app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE INSERT ON TABLES FROM app_user;")).isTrue();
        assertThat(hasAuditRecordMutation("SELECT delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT 'x' AS delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT 'x' delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT id, delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT t.delete FROM audit_record t;")).isFalse();
        assertThat(hasAuditRecordMutation("INSERT INTO other_table SELECT delete FROM audit_record;")).isFalse();
        assertThat(hasAuditRecordMutation("SELECT 1; DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("WITH d AS (DELETE FROM audit_record) SELECT * FROM d;")).isTrue();
        assertThat(hasAuditRecordMutation("DO $$ BEGIN EXECUTE U&'\\0044EL'\n'ETE FROM audit_record'; END $$;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OPERATOR ` (LEFTARG=int); DELETE FROM audit_record;")).isTrue();
        assertThat(hasAuditRecordMutation("CREATE OPERATOR ` (LEFTARG=int); DELETE FROM audit_record; SELECT `ok`;")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = \"DEL\" + (\"ETE FROM audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = (\"DEL\" + \"ETE\") + \" FROM audit_record\"; }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", \"DELETE\", \"FROM\", \"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", \"DEL\" + \"ETE\", \"FROM\", \"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", new String[]{\"DELETE\", \"FROM\", \"audit_record\"}); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", List.of(\"DELETE\", \"FROM\", \"audit_record\")); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", java.util.List.of(\"DELETE\", \"FROM\", \"audit_record\")); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.join(\" \", java.util.Arrays.asList(\"DELETE\", \"FROM\", \"audit_record\")); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.format(\"DELETE FROM %s\", \"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.format(java.util.Locale.ROOT, \"DELETE FROM %s\", \"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = \"DELETE FROM %s\".formatted(\"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = \"\"\"\nDELETE FROM %s\n\"\"\".formatted(\"audit_record\"); }")).isTrue();
        assertThat(hasAuditRecordMutationInJava("class A { String s = String.format(\"INSERT INTO %s (id) VALUES (1)\", \"audit_record\"); }")).isFalse();
        // Fullwidth Unicode digits must NOT be accepted as ASCII hex digits
        assertThat(hasAuditRecordMutation("DELETE FROM U&\"audit\\uff10\\uff10\\uff15Frecord\";")).isFalse();
        assertThat(hasAuditRecordMutationInJava("class A { String s = \"\\u\\uff10\\uff10\\uff14\\uff14ELETE FROM audit_record\"; }")).isFalse();
        // Large no-semicolon GRANT input stays linear (O(N))
        String manyGrants = "GRANT SELECT ON other_table ".repeat(10_000);
        long start = System.nanoTime();
        assertThat(hasAuditRecordMutation(manyGrants)).isFalse();
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - start)).isLessThan(java.time.Duration.ofSeconds(2));
    }

    private static String wrapDollarQuotes(String innerSql, int depth) {
        StringBuilder prefix = new StringBuilder();
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            String tag = "$d" + i + "$";
            prefix.append("DO ").append(tag).append(' ');
            suffix.insert(0, " " + tag + ";");
        }
        return prefix.append(innerSql).append(suffix).toString();
    }

    private void check(List<ArchRule> rules) {
        // A module whose package holds only package-info has no class yet; that is not a failure of the rule.
        rules.forEach(rule -> rule.allowEmptyShould(true).check(product));
    }

    private void checkNonMain(List<ArchRule> rules) {
        assertThat(nonMainProduct.isEmpty())
            .as("non-main product classes must be imported so non-main ArchUnit checks are non-vacuous")
            .isFalse();
        rules.forEach(rule -> rule.allowEmptyShould(true).check(nonMainProduct));
    }

    private List<SourceRules.Violation> sourceViolations(RuleIds rule) {
        return cachedSourceViolations.stream().filter(v -> Objects.equals(rule, v.rule())).toList();
    }

    private List<SourceRules.Violation> buildFileViolations(RuleIds rule) {
        return cachedBuildFileViolations.stream().filter(v -> Objects.equals(rule, v.rule())).toList();
    }
}
