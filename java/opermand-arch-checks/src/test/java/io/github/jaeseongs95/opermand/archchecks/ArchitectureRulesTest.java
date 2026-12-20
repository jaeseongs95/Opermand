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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

/**
 * The design rules over the product: every class of every product module (opermand-domain ... opermand-migrate), their Java sources and their build files.
 * Cases A-* ; RuleFixturesTest proves that each rule can fail.
 */
@TestInstance(Lifecycle.PER_CLASS)
class ArchitectureRulesTest {

    private static final ModuleTable TABLE = ModuleTable.product();
    private static final SourceRules SOURCES = new SourceRules(TABLE);
    private static final String SQL_IDENT = "(?:\\w++|\"(?:[^\"]++|\"\")++\"|`[^`]++`|\\[[^\\]]++\\])";
    private static final String QUALIFIED_AUDIT_RECORD = "(?:" + SQL_IDENT + "\\s*+\\.\\s*+){0,2}[\"`\\[]?audit_record\\b[\"`\\]]?";
    private static final String PRECEDING_TABLE_LIST = "(?:(?:ONLY\\s++)?(?!" + QUALIFIED_AUDIT_RECORD
        + ")(?:" + SQL_IDENT + "\\s*+\\.\\s*+){0,2}" + SQL_IDENT + "(?:\\s*+\\*)?\\s*+,\\s*+)*+";
    private static final Pattern DIRECT_AUDIT_MUTATION = Pattern.compile(
        "(?i)\\b(?:UPDATE|DELETE(?:\\s++FROM)?|MERGE(?:\\s++INTO)?)"
            + "\\s++(?:ONLY\\s++)?" + QUALIFIED_AUDIT_RECORD
            + "|\\b(?:TRUNCATE(?:\\s++TABLE)?|DROP\\s++TABLE(?:\\s++IF\\s++EXISTS)?)"
            + "\\s++" + PRECEDING_TABLE_LIST + "(?:ONLY\\s++)?" + QUALIFIED_AUDIT_RECORD
            + "|\\b(?:DROP|ALTER)\\s++(?:TRIGGER|RULE)(?:\\s++IF\\s++EXISTS)?\\s++" + SQL_IDENT + "\\s++ON\\s++" + QUALIFIED_AUDIT_RECORD
            + "|\\bCREATE\\s++(?:OR\\s++REPLACE\\s++)?RULE\\s++" + SQL_IDENT
            + "\\s++AS\\s++ON\\s++(?:SELECT|INSERT|UPDATE|DELETE)\\s++TO\\s++" + QUALIFIED_AUDIT_RECORD
    );
    private static final Pattern CREATE_TRIGGER_HEADER = Pattern.compile(
        "(?i)\\bCREATE\\s++(?:OR\\s++REPLACE\\s++)?(?:CONSTRAINT\\s++)?TRIGGER\\s++" + SQL_IDENT
    );
    private static final Pattern TRIGGER_ON_AUDIT_RECORD = Pattern.compile(
        "(?i)\\bON\\s++" + QUALIFIED_AUDIT_RECORD
    );
    private static final Pattern UESCAPE_CLAUSE = Pattern.compile(
        "(?i)^\\s++UESCAPE\\s*+'([^'])'"
    );
    private static final int MAX_DOLLAR_QUOTE_DEPTH = 8;
    private static final Pattern ALTER_AUDIT_TABLE = Pattern.compile(
        "(?i)\\bALTER\\s++TABLE(?:\\s++IF\\s++EXISTS)?\\s++(ONLY\\s++)?" + QUALIFIED_AUDIT_RECORD
    );
    private static final Pattern ALLOWED_DROP_CHECK = Pattern.compile(
        "(?i)\\s*+DROP\\s++CONSTRAINT\\s++(?:IF\\s++EXISTS\\s++)?[\"`\\[]?ck_audit_record_\\w++[\"`\\]]?\\s*+(?:;|$)"
    );
    private static final Pattern ALLOWED_ADD_CHECK_PREFIX = Pattern.compile(
        "(?i)\\s*+ADD\\s++CONSTRAINT\\s++[\"`\\[]?ck_\\w*+[\"`\\]]?\\s++CHECK\\s*+\\("
    );

    // One import for the whole class (PER_CLASS lifecycle): instance fields, not static state.
    private JavaClasses product;
    private Path root;
    private List<String> modules;

    @BeforeAll
    void importProduct() {
        // System.getProperty is allowed here: a JUnit test outside Spring reads the value Gradle's systemProperty sets; A-ENV and Principles 3.5 bind the product code.
        root = Path.of(System.getProperty("portal.arch.root"));
        modules = List.of(System.getProperty("portal.arch.modules").split(","));
        Path[] classDirectories = Arrays.stream(System.getProperty("portal.arch.classes").split(",")).map(Path::of).filter(Files::isDirectory).toArray(Path[]::new);
        product = new ClassFileImporter().importPaths(classDirectories);
    }

    @Test
    void theProductClassesWereImported() {
        assertThat(modules).contains("opermand-domain", "opermand-app", "opermand-store", "opermand-ssh", "opermand-desktop", "opermand-web", "opermand-server", "opermand-client", "opermand-migrate");
        assertThat(product.contain("io.github.jaeseongs95.opermand.server.PortalServerApplication"))
            .as("the product classes were imported: a rule over nothing proves nothing").isTrue();
    }

    /**
     * S2-AR-01: the classes of the three modules stage 2 added are in the scope of A-UTIL, A-DOMAIN and A-OPTIONAL-SLOT and break none of them. {@link #check} lets a
     * rule pass over no class at all, so this test first proves that each module's package holds classes (the compiled directories of opermand-domain, opermand-app and
     * opermand-store were imported, and a class of each stage 2 package is among them) and then runs the three rules on those classes alone, with no empty pass.
     */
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

    @Test
    void a_out_noStandardStreams() {
        check(PortalRules.out());
    }

    @Test
    void a_stack_noPrintStackTrace() {
        check(PortalRules.stack());
    }

    @Test
    void a_value_noValueAnnotation() {
        check(PortalRules.value());
    }

    @Test
    void a_env_noEnvironmentOrSystemProperty() {
        check(PortalRules.env());
    }

    @Test
    void a_json_noOwnJsonMapper() {
        check(PortalRules.json());
    }

    @Test
    void a_string_noStringCopyOrIntern() {
        check(PortalRules.string());
    }

    @Test
    void a_jdbc_noOwnJdbcAccess() {
        check(PortalRules.jdbc());
    }

    @Test
    void a_web_oneAdviceAndRecordBoundaries() {
        check(PortalRules.web());
        long advices = product.stream().filter(c -> c.isAnnotatedWith("org.springframework.web.bind.annotation.RestControllerAdvice")
            || c.isAnnotatedWith("org.springframework.web.bind.annotation.ControllerAdvice")).count();
        assertThat(advices).as("at most one controller advice (Principles 3.8)").isLessThanOrEqualTo(1);
    }

    @Test
    void a_util_noStaticOnlyBusinessHelpers() {
        check(PortalRules.util());
    }

    @Test
    void a_dip_noGetBean() {
        check(PortalRules.dependencyInjection());
    }

    @Test
    void a_encap_noPublicMutableFields() {
        check(PortalRules.encapsulation());
    }

    @Test
    @DisplayName("S3-AB-05: A-NO-UOE is the rule A-LSP: no class of any module, opermand-ssh and opermand-app included, throws UnsupportedOperationException")
    void a_lsp_noUnsupportedOperation() {
        check(PortalRules.unsupported());
    }

    @Test
    @DisplayName("S3-AB-02: A-MINA: only the classes of opermand-ssh use org.apache.sshd")
    void a_mina_onlyPortalSshUsesMina() {
        check(PortalRules.mina(TABLE));
    }

    @Test
    @DisplayName("S3-AB-03: A-NO-LOCAL-PROCESS: no class of opermand-ssh starts a local process")
    void a_noLocalProcess_portalSshStartsNoProcess() {
        check(PortalRules.noLocalProcess(TABLE));
    }

    @Test
    @DisplayName("S3-AB-04: A-NO-RETRY-EXEC: ssh.exec and the RemoteExecutor implementations use no @Retryable, RetryTemplate or @ConcurrencyLimit")
    void a_noRetryExec_execIsNeverSentAgain() {
        check(PortalRules.noRetryExec(TABLE));
    }

    @Test
    @DisplayName("S3-AB-09: A-SSH-NO-PLATFORM-BRANCH: opermand-ssh does not branch on TargetOs outside a TargetPlatform")
    void a_sshNoPlatformBranch_theOsIsChosenByThePlatformList() {
        check(PortalRules.noPlatformBranch(TABLE));
    }

    @Test
    @DisplayName("S3-AB-06: A-REMOTE-RESULT: the ports of app.remote answer with sealed results or records, not Optional or boolean")
    void a_remoteResult_portsAnswerWithSealedResults() {
        check(PortalRules.remoteResult(TABLE));
    }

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

    @Test
    void a_time_noWallClockWithoutClock() {
        check(PortalRules.time());
    }

    @Test
    void a_os_noOperatingSystemJudgement() {
        check(PortalRules.os());
        assertThat(sourceViolations("A-OS")).isEmpty();
        assertThat(buildFileViolations("A-OS")).isEmpty();
    }

    @Test
    void a_native_onlyAllowlistedClassesUseNativeOrFfm() {
        check(PortalRules.nativeAccess(PortalRules.NATIVE_ALLOWED));
    }

    @Test
    void a_thread_noOwnThreads() {
        check(PortalRules.thread());
    }

    @Test
    void a_process_onlyListedClassesStartProcesses() {
        check(PortalRules.process(PortalRules.PROCESS_ALLOWED));
    }

    @Test
    void a_dir_moduleDependencyDirection() {
        check(PortalRules.direction(TABLE));
        assertThat(buildFileViolations("A-DIR")).isEmpty();
    }

    @Test
    void a_domain_domainDependsOnTheJdkOnly() {
        check(PortalRules.domain(TABLE));
    }

    @Test
    void a_cycle_noPackageCycleInAnyModule() {
        check(PortalRules.cycles(TABLE.mayUse().keySet().stream().sorted().map(TABLE::packageOf).toList()));
    }

    @Test
    void a_lombok_noLombok() {
        check(PortalRules.lombok());
        assertThat(sourceViolations("A-LOMBOK")).isEmpty();
        assertThat(buildFileViolations("A-LOMBOK")).isEmpty();
    }

    @Test
    void a_reflect_noSetAccessibleAddOpensOrPreview() {
        check(PortalRules.reflect());
        assertThat(buildFileViolations("A-REFLECT")).isEmpty();
    }

    @Test
    void a_optionalSlot_optionalIsOnlyAReturnType() {
        check(PortalRules.optionalSlot());
    }

    @Test
    void a_optionalGet_noOptionalGet() {
        check(PortalRules.optionalGet());
    }

    @Test
    @DisplayName("S3-AB-07: A-NO-CHARSET-DEFAULT is the rule A-CHARSET: no class of any module, opermand-ssh included, converts bytes and text without a Charset")
    void a_charset_noDefaultCharset() {
        check(PortalRules.charset());
    }

    @Test
    void a_sleep_noThreadSleep() {
        check(PortalRules.sleep());
    }

    @Test
    @DisplayName("A-TX-BOUNDARY & A-SWALLOWED-CATCH: TX boundaries belong only in app and no @Transactional method performs file I/O or swallows exceptions")
    void a_txBoundary_storeSetsNoTransactionBoundary() {
        check(PortalRules.transactionBoundary(TABLE));
        assertThat(sourceViolations("A-SWALLOWED-CATCH")).isEmpty();
    }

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

    @Test
    @DisplayName("A-RFB-ISOLATION: only opermand-desktop.rfb accesses com.shinyhut.vernacular")
    void a_rfbIsolation() {
        check(PortalRules.rfb(TABLE));
    }

    @Test
    @DisplayName("A-STARTUP-SEQUENCE: only StartupSequence implements SmartInitializingSingleton")
    void a_singleSmartInitializingSingleton() {
        check(PortalRules.startupSequence(TABLE));
    }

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

    @Test
    @DisplayName("A-EXPLICIT-WIRING: domain/app/ssh/desktop/migrate and concrete store classes avoid stereotypes, @Autowired, and @ComponentScan")
    void a_explicitWiring() {
        check(PortalRules.explicitWiring(TABLE));
    }

    @Test
    @DisplayName("A-WEB-NO-STORE: McpWebConfiguration and AdminWebConfiguration never depend on opermand-store")
    void a_noStoreInWebChildContexts() {
        check(PortalRules.noStoreInWebChildContexts(TABLE));
    }

    @Test
    @DisplayName("audit_record is append-only; no product source or SQL script contains UPDATE, DELETE, MERGE, TRUNCATE, DROP, or ALTER against audit_record")
    void s4_as_02_auditRecordIsAppendOnly() throws IOException {
        List<String> violations = new ArrayList<>();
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
                    boolean violated = file.toString().endsWith(".java")
                        ? hasAuditRecordMutationInJava(text)
                        : hasAuditRecordMutation(text);
                    if (violated) {
                        violations.add(root.relativize(file).toString());
                    }
                }
            }
        }
        assertThat(violations).as("audit_record must remain strictly append-only across all src/main Java and SQL files").isEmpty();
    }

    static boolean hasAuditRecordMutation(String text) {
        return hasAuditRecordMutation(text, 0);
    }

    private static boolean hasAuditRecordMutation(String text, int depth) {
        if (depth > MAX_DOLLAR_QUOTE_DEPTH) {
            return false;
        }
        List<String> dollarBodies = new ArrayList<>();
        String normalized = normalizeSql(text, dollarBodies);
        if (DIRECT_AUDIT_MUTATION.matcher(normalized).find()) {
            return true;
        }
        if (hasCreateTriggerOnAuditRecord(normalized)) {
            return true;
        }
        Matcher alter = ALTER_AUDIT_TABLE.matcher(normalized);
        while (alter.find()) {
            if (alter.group(1) != null || !isAllowedAuditRecordAlter(normalized, alter.end())) {
                return true;
            }
        }
        for (String body : dollarBodies) {
            if (hasAuditRecordMutation(body, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCreateTriggerOnAuditRecord(String normalized) {
        Matcher header = CREATE_TRIGGER_HEADER.matcher(normalized);
        while (header.find()) {
            int stmtEnd = findUnquotedSemicolon(normalized, header.end());
            if (TRIGGER_ON_AUDIT_RECORD.matcher(normalized).region(header.end(), stmtEnd).find()) {
                return true;
            }
        }
        return false;
    }

    private static int findUnquotedSemicolon(String sql, int start) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = advanceSqlSingleQuoted(sql, i + 1) - 1;
            } else if (c == '"') {
                i = advanceSqlDoubleQuoted(sql, i + 1) - 1;
            } else if (c == ';') {
                return i;
            }
        }
        return len;
    }

    static boolean hasAuditRecordMutationInJava(String javaSource) {
        for (String expr : extractJavaSqlExpressions(javaSource)) {
            if (hasAuditRecordMutation(expr)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> extractJavaSqlExpressions(String source) {
        List<String> expressions = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int len = source.length();
        boolean prevWasLiteral = false;
        boolean sawPlus = false;
        for (int i = 0; i < len; ) {
            char c = source.charAt(i);
            char next = i + 1 < len ? source.charAt(i + 1) : 0;
            if (c == '/' && next == '/') {
                i = skipToLineBreak(source, i + 2);
                continue;
            }
            if (c == '/' && next == '*') {
                int close = source.indexOf("*/", i + 2);
                i = close >= 0 ? close + 2 : len;
                continue;
            }
            if (c == '\'') {
                i = skipJavaQuoted(source, i + 1);
                flushExpression(expressions, current);
                prevWasLiteral = false;
                sawPlus = false;
                continue;
            }
            if (c == '"') {
                if (prevWasLiteral && !sawPlus) {
                    flushExpression(expressions, current);
                }
                if (i + 2 < len && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                    i = appendJavaTextBlock(source, i + 3, current);
                } else {
                    i = appendJavaString(source, i + 1, current);
                }
                prevWasLiteral = true;
                sawPlus = false;
                continue;
            }
            if (c == '+' && prevWasLiteral) {
                sawPlus = true;
            } else if (!Character.isWhitespace(c)) {
                flushExpression(expressions, current);
                prevWasLiteral = false;
                sawPlus = false;
            }
            i++;
        }
        flushExpression(expressions, current);
        return expressions;
    }

    private static void flushExpression(List<String> expressions, StringBuilder current) {
        if (!current.isEmpty()) {
            expressions.add(current.toString());
            current.setLength(0);
        }
    }

    private static int skipToLineBreak(String text, int start) {
        int i = start;
        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }
        return i;
    }

    private static int skipJavaQuoted(String text, int start) {
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '\'') {
                return i + 1;
            }
        }
        return len;
    }

    private static int appendJavaString(String text, int start, StringBuilder out) {
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendJavaEscape(text, i + 1, out, false);
            } else if (c == '"') {
                return i + 1;
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendJavaTextBlock(String text, int start, StringBuilder out) {
        int len = text.length();
        int i = skipToLineBreak(text, start);
        if (i < len && text.charAt(i) == '\r') {
            i++;
        }
        if (i < len && text.charAt(i) == '\n') {
            i++;
        }
        for (; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < len) {
                i = appendJavaEscape(text, i + 1, out, true);
            } else if (c == '"' && i + 2 < len && text.charAt(i + 1) == '"' && text.charAt(i + 2) == '"') {
                return i + 3;
            } else {
                out.append(c);
            }
        }
        return len;
    }

    private static int appendJavaEscape(String text, int escapeIndex, StringBuilder out, boolean textBlock) {
        char escaped = text.charAt(escapeIndex);
        if (textBlock && (escaped == '\n' || escaped == '\r')) {
            // JLS 3.10.6: line terminator escape joins adjacent lines without inserting a newline.
            if (escaped == '\r' && escapeIndex + 1 < text.length() && text.charAt(escapeIndex + 1) == '\n') {
                return escapeIndex + 1;
            }
            return escapeIndex;
        }
        switch (escaped) {
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            case 's' -> out.append(' ');
            case '"', '\'', '\\' -> out.append(escaped);
            default -> out.append('\\').append(escaped);
        }
        return escapeIndex;
    }

    private static String normalizeSql(String text, List<String> dollarBodies) {
        StringBuilder out = new StringBuilder(text.length());
        int len = text.length();
        for (int i = 0; i < len; ) {
            char c = text.charAt(i);
            char next = i + 1 < len ? text.charAt(i + 1) : 0;
            if (c == '/' && next == '*') {
                out.append(' ');
                i = advanceBlockComment(text, i + 2);
                continue;
            }
            if (c == '-' && next == '-') {
                out.append(' ');
                i = advanceLineComment(text, i + 2, out);
                continue;
            }
            if ((c == 'U' || c == 'u') && next == '&' && i + 2 < len && text.charAt(i + 2) == '"'
                && (i == 0 || !isSqlIdentPart(text.charAt(i - 1)))) {
                i = appendDecodedUnicodeIdent(text, i + 3, out);
                continue;
            }
            if ((c == 'E' || c == 'e') && next == '\'' && (i == 0 || !isSqlIdentPart(text.charAt(i - 1)))) {
                out.append("''");
                i = advanceSqlEscapeQuoted(text, i + 2);
                continue;
            }
            if (c == '\'') {
                out.append("''");
                i = advanceSqlSingleQuoted(text, i + 1);
                continue;
            }
            if (c == '$') {
                int tagEnd = matchDollarTagEnd(text, i);
                if (tagEnd > i) {
                    String tag = text.substring(i, tagEnd + 1);
                    out.append("''");
                    int close = text.indexOf(tag, tagEnd + 1);
                    int bodyEnd = close >= 0 ? close : len;
                    dollarBodies.add(text.substring(tagEnd + 1, bodyEnd));
                    i = close >= 0 ? close + tag.length() : len;
                    continue;
                }
            }
            if (c == '"') {
                int end = advanceSqlDoubleQuoted(text, i + 1);
                out.append(text, i, end);
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int appendDecodedUnicodeIdent(String text, int startAfterOpenQuote, StringBuilder out) {
        int end = advanceSqlDoubleQuoted(text, startAfterOpenQuote);
        int rawEnd = end > startAfterOpenQuote && text.charAt(end - 1) == '"' ? end - 1 : end;
        String raw = text.substring(startAfterOpenQuote, rawEnd).replace("\"\"", "\"");
        char esc = '\\';
        int nextIndex = end;
        Matcher uescape = UESCAPE_CLAUSE.matcher(text).region(end, text.length());
        if (uescape.lookingAt()) {
            esc = uescape.group(1).charAt(0);
            nextIndex = uescape.end();
        }
        String decoded = decodeUnicodeEscapes(raw, esc);
        out.append('"').append(decoded.replace("\"", "\"\"")).append('"');
        return nextIndex;
    }

    private static String decodeUnicodeEscapes(String raw, char esc) {
        StringBuilder decoded = new StringBuilder(raw.length());
        int len = raw.length();
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == esc && i + 1 < len) {
                char next = raw.charAt(i + 1);
                if (next == esc) {
                    decoded.append(esc);
                    i++;
                    continue;
                }
                if (next == '+' && i + 7 < len) {
                    int cp = parseHex(raw, i + 2, 6);
                    if (cp >= 0 && Character.isValidCodePoint(cp)) {
                        decoded.appendCodePoint(cp);
                        i += 7;
                        continue;
                    }
                } else if (i + 4 < len) {
                    int cp = parseHex(raw, i + 1, 4);
                    if (cp >= 0) {
                        decoded.append((char) cp);
                        i += 4;
                        continue;
                    }
                }
            }
            decoded.append(c);
        }
        return decoded.toString();
    }

    private static int parseHex(String text, int start, int length) {
        int value = 0;
        for (int i = 0; i < length; i++) {
            int digit = Character.digit(text.charAt(start + i), 16);
            if (digit < 0) {
                return -1;
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    private static int advanceBlockComment(String text, int start) {
        int depth = 1;
        int len = text.length();
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            char next = i + 1 < len ? text.charAt(i + 1) : 0;
            if (c == '/' && next == '*') {
                depth++;
                i++;
            } else if (c == '*' && next == '/') {
                depth--;
                i++;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return len;
    }

    private static int advanceLineComment(String text, int start, StringBuilder out) {
        int i = start;
        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }
        if (i < text.length()) {
            out.append(text.charAt(i));
            return i + 1;
        }
        return i;
    }

    private static int advanceSqlSingleQuoted(String sql, int start) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            if (sql.charAt(i) == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        return len;
    }

    private static int advanceSqlEscapeQuoted(String sql, int start) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            char c = sql.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        return len;
    }

    private static int advanceSqlDoubleQuoted(String sql, int start) {
        int len = sql.length();
        for (int i = start; i < len; i++) {
            if (sql.charAt(i) == '"') {
                if (i + 1 < len && sql.charAt(i + 1) == '"') {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }
        return len;
    }

    private static int matchDollarTagEnd(String sql, int dollarIndex) {
        int len = sql.length();
        if (dollarIndex + 1 >= len) {
            return -1;
        }
        char first = sql.charAt(dollarIndex + 1);
        if (first == '$') {
            return dollarIndex + 1;
        }
        if (!isDollarTagStart(first)) {
            return -1;
        }
        for (int j = dollarIndex + 2; j < len; j++) {
            char ch = sql.charAt(j);
            if (ch == '$') {
                return j;
            }
            if (!isDollarTagPart(ch)) {
                return -1;
            }
        }
        return -1;
    }

    private static boolean isDollarTagStart(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch == '_';
    }

    private static boolean isDollarTagPart(char ch) {
        return isDollarTagStart(ch) || (ch >= '0' && ch <= '9');
    }

    private static boolean isSqlIdentPart(char ch) {
        return isDollarTagPart(ch) || ch == '$';
    }

    private static boolean isAllowedAuditRecordAlter(String stripped, int pos) {
        if (ALLOWED_DROP_CHECK.matcher(stripped).region(pos, stripped.length()).lookingAt()) {
            return true;
        }
        Matcher addCheck = ALLOWED_ADD_CHECK_PREFIX.matcher(stripped).region(pos, stripped.length());
        if (!addCheck.lookingAt()) {
            return false;
        }
        int afterCloseParen = findMatchingCloseParen(stripped, addCheck.end());
        if (afterCloseParen < 0) {
            return false;
        }
        int idx = afterCloseParen;
        while (idx < stripped.length() && Character.isWhitespace(stripped.charAt(idx))) {
            idx++;
        }
        return idx == stripped.length() || stripped.charAt(idx) == ';';
    }

    private static int findMatchingCloseParen(String sql, int startAfterOpenParen) {
        int depth = 1;
        for (int i = startAfterOpenParen; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                i = advanceSqlSingleQuoted(sql, i + 1) - 1;
            } else if (c == '"') {
                i = advanceSqlDoubleQuoted(sql, i + 1) - 1;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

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
    }

    private void check(List<ArchRule> rules) {
        // A module whose package holds only package-info has no class yet; that is not a failure of the rule.
        rules.forEach(rule -> rule.allowEmptyShould(true).check(product));
    }

    private List<SourceRules.Violation> sourceViolations(String rule) {
        List<SourceRules.Violation> all = new ArrayList<>();
        modules.forEach(module -> all.addAll(SOURCES.scanSources(root.resolve(module))));
        return all.stream().filter(v -> Objects.equals(rule, v.rule())).toList();
    }

    private List<SourceRules.Violation> buildFileViolations(String rule) {
        List<SourceRules.Violation> all = new ArrayList<>(SOURCES.scanBuildFile(root.resolve("build.gradle.kts"), null));
        modules.forEach(module -> all.addAll(SOURCES.scanBuildFile(root.resolve(module).resolve("build.gradle.kts"), module.substring("opermand-".length()))));
        return all.stream().filter(v -> Objects.equals(rule, v.rule())).toList();
    }
}
