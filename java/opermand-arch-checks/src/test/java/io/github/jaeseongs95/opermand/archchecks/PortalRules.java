package io.github.jaeseongs95.opermand.archchecks;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaAnnotation;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.JavaParameter;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.domain.properties.CanBeAnnotated;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import com.tngtech.archunit.library.GeneralCodingRules;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.lang.reflect.AccessibleObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.Deque;
import java.util.GregorianCalendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * The bytecode rules. Each rule names the section of "Java·Spring 개발원칙" it enforces (Principles X.Y) and the case id
 * A rule that finds nothing proves nothing, so RuleFixturesTest runs every rule over classes that break it on purpose.
 */
final class PortalRules {

    /** Classes that may start an operating system process (e.g. Linux Secret Service CLI outside opermand-ssh). */
    static final Set<String> PROCESS_ALLOWED = Set.of(
        "io.github.jaeseongs95.opermand.server.keychain.LinuxSecretToolKeychain",
        "io.github.jaeseongs95.opermand.client.autostart.ProcessCommandRunner"
    );

    /** Classes that may use JDK FFM ({@code java.lang.foreign..}) or native library bindings (Windows Credential Manager key lookup). */
    static final Set<String> NATIVE_ALLOWED = Set.of(
        "io.github.jaeseongs95.opermand.server.keychain.WindowsCredReadKeychain"
    );

    /**
     * Static-only classes that may exist: a constant holder or a pure value calculation, each with its reason.
     * Allowlisted entries: {@code OAuthTokens} (stateless token hashing, constant-time comparison, and PKCE S256 verification)
     * and {@code OAuthOwnerIdFormat} (OAuth owner ID prefix constant and pure format validation/parsing).
     */
    static final Set<String> UTILITY_ALLOWED = Set.of(
        "io.github.jaeseongs95.opermand.app.oauth.OAuthTokens",
        "io.github.jaeseongs95.opermand.domain.oauth.OAuthOwnerIdFormat"
    );

    private static final String VALUE = "org.springframework.beans.factory.annotation.Value";
    private static final Set<String> JSON_MAPPER_TYPES = Set.of("com.fasterxml.jackson.databind.ObjectMapper", "com.fasterxml.jackson.databind.json.JsonMapper",
        "tools.jackson.databind.ObjectMapper", "tools.jackson.databind.json.JsonMapper");
    private static final Set<String> NOW_OWNERS = Set.of("java.time.Instant", "java.time.LocalDate", "java.time.LocalDateTime", "java.time.LocalTime",
        "java.time.ZonedDateTime", "java.time.OffsetDateTime", "java.time.OffsetTime", "java.time.Year", "java.time.YearMonth", "java.time.MonthDay");
    private static final Set<String> FILE_SEPARATOR_FIELDS = Set.of("separator", "separatorChar", "pathSeparator", "pathSeparatorChar");
    private static final Set<String> THREAD_FACTORIES = Set.of("ofVirtual", "ofPlatform", "startVirtualThread");
    private static final Set<String> POOL_TYPES = Set.of("java.util.concurrent.ThreadPoolExecutor", "java.util.concurrent.ScheduledThreadPoolExecutor",
        "java.util.concurrent.ForkJoinPool", "java.util.Timer");
    /** A parameter of one of these types states the character set (a name or an object), so the constructor or method does not fall back to the default. */
    private static final Set<String> CHARSET_PARAMETER_TYPES = Set.of("java.lang.String", "java.nio.charset.Charset", "java.nio.charset.CharsetDecoder",
        "java.nio.charset.CharsetEncoder");

    /** The Spring Framework 7 resilience and retry types A-NO-RETRY-EXEC keeps out of the exec code (the older spring-retry package is matched by prefix). */
    private static final Set<String> RETRY_TYPES = Set.of("org.springframework.resilience.annotation.Retryable", "org.springframework.resilience.annotation.ConcurrencyLimit",
        "org.springframework.resilience.annotation.EnableResilientMethods", "org.springframework.core.retry.RetryTemplate", "org.springframework.core.retry.RetryPolicy");
    /** The enum methods through which bytecode compares, orders or enumerates a TargetOs value. */
    private static final Set<String> OS_BRANCH_METHODS = Set.of("ordinal", "values", "valueOf", "equals", "compareTo");

    private PortalRules() {
    }

    /** A-OUT, Principles 6: logging goes through SLF4J, never the standard streams. */
    static List<ArchRule> out() {
        return List.of(GeneralCodingRules.NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS.as("A-OUT: no class accesses System.out or System.err (Principles 6)"));
    }

    /** A-STACK, Principles 6: an exception goes to the logger as the last argument. */
    static List<ArchRule> stack() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("calls printStackTrace on a Throwable",
                c -> "printStackTrace".equals(c.getTarget().getName()) && c.getTargetOwner().isAssignableTo(Throwable.class)))
            .as("A-STACK: no class calls Throwable.printStackTrace (Principles 6)"));
    }

    /** A-VALUE, Principles 3.5 and 2.2 category 7: configuration is a @ConfigurationProperties record. Fields, methods and constructor parameters. */
    static List<ArchRule> value() {
        ArchCondition<JavaCodeUnit> parameterWithValue = new ArchCondition<>("have a parameter annotated with @Value") {
            @Override
            public void check(JavaCodeUnit unit, ConditionEvents events) {
                for (JavaParameter parameter : unit.getParameters()) {
                    if (parameter.isAnnotatedWith(VALUE)) {
                        events.add(SimpleConditionEvent.violated(unit, unit.getFullName() + " has a parameter annotated with @Value"));
                    }
                }
            }
        };
        return List.of(
            ArchRuleDefinition.noFields().should().beAnnotatedWith(VALUE).as("A-VALUE: no field is annotated with @Value (Principles 3.5)"),
            ArchRuleDefinition.noMethods().should().beAnnotatedWith(VALUE).as("A-VALUE: no method is annotated with @Value (Principles 3.5)"),
            ArchRuleDefinition.codeUnits().should(parameterWithValue).as("A-VALUE: no method or constructor parameter is annotated with @Value (Principles 3.5)"));
    }

    /** A-ENV, Principles 3.5: environment and system properties are read by Boot's Binder, not by the code. This also covers {@code System.getProperty("os.name")}. */
    static List<ArchRule> env() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("reads the environment or a system property", c -> {
                String owner = c.getTargetOwner().getName(), name = c.getTarget().getName();
                return "java.lang.System".equals(owner) && Set.of("getenv", "getProperty", "getProperties").contains(name)
                    || "java.lang.Integer".equals(owner) && "getInteger".equals(name)
                    || "java.lang.Long".equals(owner) && "getLong".equals(name)
                    || "java.lang.Boolean".equals(owner) && "getBoolean".equals(name);
            }))
            .as("A-ENV: no class calls System.getenv or System.getProperty (Principles 3.5)"));
    }

    /** A-JSON, Principles 2.2 category 2: one Boot JsonMapper bean (JsonMapperBuilderCustomizer for settings); no exception, not even a configuration class. */
    static List<ArchRule> json() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("builds a JSON mapper", c -> JSON_MAPPER_TYPES.contains(c.getTargetOwner().getName())
                && ("<init>".equals(c.getTarget().getName()) || "builder".equals(c.getTarget().getName()))))
            .as("A-JSON: no class does new ObjectMapper / new JsonMapper / JsonMapper.builder() (Principles 2.2 category 2)"));
    }

    /** A-TIME, Principles 4.5: the injected Clock is the one source of time; no system default zone, no Date, no Calendar. */
    static List<ArchRule> time() {
        return List.of(
            ArchRuleDefinition.noClasses()
                .should().callCodeUnitWhere(call("reads the wall clock without a Clock", c -> {
                    String owner = c.getTargetOwner().getName(), name = c.getTarget().getName();
                    List<JavaClass> parameters = c.getTarget().getRawParameterTypes();
                    boolean clockParameter = parameters.size() == 1 && "java.time.Clock".equals(parameters.getFirst().getName());
                    return NOW_OWNERS.contains(owner) && "now".equals(name) && !clockParameter
                        || "java.time.ZoneId".equals(owner) && "systemDefault".equals(name)
                        || "java.time.Clock".equals(owner) && "systemDefaultZone".equals(name)
                        || "java.util.TimeZone".equals(owner) && "getDefault".equals(name);
                }))
                .as("A-TIME: no now() without a Clock, no ZoneId.systemDefault, Clock.systemDefaultZone or TimeZone.getDefault (Principles 4.5)"),
            ArchRuleDefinition.noClasses()
                .should().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(Date.class, Calendar.class, GregorianCalendar.class))
                .as("A-TIME: no class uses java.util.Date or Calendar (Principles 4.5)"));
    }

    /** A-OS (bytecode half), Principles 1.1 and 1.2: no operating system judgement through File or FileSystem separators. The "os.name" literal is checked in the sources (SourceRules). */
    static List<ArchRule> os() {
        return List.of(
            ArchRuleDefinition.noClasses()
                .should().accessFieldWhere(DescribedPredicate.describe("access a java.io.File separator field",
                    a -> "java.io.File".equals(a.getTarget().getOwner().getName()) && FILE_SEPARATOR_FIELDS.contains(a.getTarget().getName())))
                .as("A-OS: no class reads File.separator or File.pathSeparator (Principles 1.1, 1.2)"),
            ArchRuleDefinition.noClasses()
                .should().callCodeUnitWhere(call("reads FileSystem.getSeparator()",
                    c -> "java.nio.file.FileSystem".equals(c.getTargetOwner().getName()) && "getSeparator".equals(c.getTarget().getName())))
                .as("A-OS: no class calls FileSystem.getSeparator() (Principles 1.1, 1.2)"));
    }

    /** A-THREAD, Principles 2.2 category 8: threads come from the Spring TaskExecutor and the scheduler. */
    static List<ArchRule> thread() {
        return List.of(
            ArchRuleDefinition.noClasses().should().beAssignableTo(Thread.class).as("A-THREAD: no class is a Thread (Principles 2.2 category 8)"),
            ArchRuleDefinition.noClasses()
                .should().callCodeUnitWhere(call("creates a thread or a pool", c -> {
                    String owner = c.getTargetOwner().getName(), name = c.getTarget().getName();
                    return "java.lang.Thread".equals(owner) && ("<init>".equals(name) || THREAD_FACTORIES.contains(name))
                        || "java.util.concurrent.Executors".equals(owner)
                        || POOL_TYPES.contains(owner) && "<init>".equals(name);
                }))
                .as("A-THREAD: no class creates a Thread, uses Executors or builds a pool or Timer (Principles 2.2 category 8)"));
    }

    /** A-PROCESS, Principles 1.4 and 2.2 category 6: starting an OS process is allowed only in the listed classes. */
    static List<ArchRule> process(Set<String> allowedClasses) {
        return List.of(ArchRuleDefinition.noClasses().that(notIn(allowedClasses))
            .should().callCodeUnitWhere(call("starts an operating system process", PortalRules::startsProcess))
            .as("A-PROCESS: only the listed classes use ProcessBuilder or Runtime.exec (Principles 1.4, 2.2 category 6)"));
    }

    /** A-NATIVE: JDK FFM ({@code java.lang.foreign..}), JNA, {@code Unsafe}, {@code System/Runtime.load*}, and {@code native} methods are restricted to allowlisted classes. */
    static List<ArchRule> nativeAccess(Set<String> allowedClasses) {
        DescribedPredicate<JavaClass> unsafeTypes = DescribedPredicate.describe("sun.misc.Unsafe or jdk.internal.misc.Unsafe",
            c -> "sun.misc.Unsafe".equals(c.getName()) || "jdk.internal.misc.Unsafe".equals(c.getName()));
        return List.of(
            ArchRuleDefinition.noClasses().that(notIn(allowedClasses))
                .should().dependOnClassesThat().resideInAnyPackage("java.lang.foreign..", "com.sun.jna..")
                .as("A-NATIVE: only the listed classes use java.lang.foreign or com.sun.jna"),
            ArchRuleDefinition.noClasses().that(notIn(allowedClasses))
                .should().dependOnClassesThat(unsafeTypes)
                .as("A-NATIVE: only the listed classes use sun.misc.Unsafe or jdk.internal.misc.Unsafe"),
            ArchRuleDefinition.noClasses().that(notIn(allowedClasses))
                .should().callCodeUnitWhere(call("loads a native library", c -> {
                    String owner = c.getTargetOwner().getName();
                    String name = c.getTarget().getName();
                    return ("java.lang.System".equals(owner) || "java.lang.Runtime".equals(owner))
                        && ("load".equals(name) || "loadLibrary".equals(name));
                }))
                .as("A-NATIVE: only the listed classes call System.load/loadLibrary or Runtime.load/loadLibrary"),
            ArchRuleDefinition.noMethods().that().areDeclaredInClassesThat(notIn(allowedClasses))
                .should().haveModifier(JavaModifier.NATIVE)
                .as("A-NATIVE: only the listed classes declare native methods")
        );
    }

    private static boolean startsProcess(JavaCall<?> call) {
        String owner = call.getTargetOwner().getName();
        return "java.lang.ProcessBuilder".equals(owner) || "java.lang.Runtime".equals(owner) && "exec".equals(call.getTarget().getName());
    }

    /**
     * A-MINA (S3-AB-02), stage 3 design 2.1: the vendor boundary. Only the classes of opermand-ssh (the {@code ssh} package of the table) may use {@code org.apache.sshd};
     * app, domain, store and every other module see the ports, never the SSH library (Principles 3.2, vendor independence).
     */
    static List<ArchRule> mina(ModuleTable table) {
        return List.of(ArchRuleDefinition.noClasses().that().resideOutsideOfPackage(table.packageOf("ssh") + "..")
            .should().dependOnClassesThat().resideInAnyPackage("org.apache.sshd..")
            .as("A-MINA: only opermand-ssh uses org.apache.sshd (stage 3 design 2.1; Principles 3.2)"));
    }

    /**
     * A-RFB-ISOLATION: only {@code opermand-desktop.rfb} may access {@code com.shinyhut.vernacular..};
     * all callers outside that package must use desktop port abstractions.
     */
    static List<ArchRule> rfb(ModuleTable table) {
        return List.of(ArchRuleDefinition.noClasses()
            .that().resideOutsideOfPackage(table.packageOf("desktop") + ".rfb..")
            .should().dependOnClassesThat().resideInAnyPackage("com.shinyhut.vernacular..")
            .as("A-RFB-ISOLATION: only opermand-desktop.rfb uses com.shinyhut.vernacular"));
    }

    /**
     * A-STARTUP-SEQUENCE: only {@code StartupSequence} may implement {@code SmartInitializingSingleton}
     * so startup execution order stays deterministic via {@code StartupStep} ordering.
     */
    static List<ArchRule> startupSequence(ModuleTable table) {
        String allowed = table.packageOf("app") + ".lifecycle.StartupSequence";
        return List.of(ArchRuleDefinition.noClasses()
            .that(notIn(Set.of(allowed)))
            .should().implement("org.springframework.beans.factory.SmartInitializingSingleton")
            .allowEmptyShould(true)
            .as("A-STARTUP-SEQUENCE: only StartupSequence implements SmartInitializingSingleton"));
    }

    /**
     * A-NO-LOCAL-PROCESS (S3-AB-03): a remote command is an SSH channel, never a local process. A-PROCESS has an allow list; this rule keeps every class of opermand-ssh
     * off that list for good, whatever the list holds (currently only {@code LinuxSecretToolKeychain} for Linux Secret Service access and {@code ProcessCommandRunner} for client autostart).
     */
    static List<ArchRule> noLocalProcess(ModuleTable table) {
        return List.of(ArchRuleDefinition.noClasses().that().resideInAPackage(table.packageOf("ssh") + "..")
            .should().callCodeUnitWhere(call("starts an operating system process", PortalRules::startsProcess))
            .as("A-NO-LOCAL-PROCESS: no class of opermand-ssh uses ProcessBuilder or Runtime.exec (stage 3 design 2.1)"));
    }

    /**
     * A-NO-RETRY-EXEC (S3-AB-04): an exec or upload request is never sent again by the framework. The {@code ssh.exec} package and every implementation of
     * {@code app.remote.RemoteExecutor} stay free of {@code @Retryable}, {@code RetryTemplate}, {@code @ConcurrencyLimit} and the older spring-retry types.
     * A hand-written retry loop is not visible in bytecode; it is a review item and the S3-EX no-resend cases fix the behaviour.
     */
    static List<ArchRule> noRetryExec(ModuleTable table) {
        DescribedPredicate<JavaClass> execClasses = JavaClass.Predicates.resideInAPackage(table.packageOf("ssh") + ".exec..")
            .or(JavaClass.Predicates.assignableTo(table.packageOf("app") + ".remote.RemoteExecutor"));
        DescribedPredicate<JavaClass> retryTypes = DescribedPredicate.describe("are retry or concurrency-limit types",
            type -> RETRY_TYPES.contains(type.getName()) || type.getName().startsWith("org.springframework.retry."));
        return List.of(ArchRuleDefinition.noClasses().that(execClasses).should().dependOnClassesThat(retryTypes)
            .as("A-NO-RETRY-EXEC: ssh.exec and the RemoteExecutor implementations use no @Retryable, RetryTemplate or @ConcurrencyLimit (stage 3 design 2.1; Principles 3.6)"));
    }

    /**
     * A-SSH-NO-PLATFORM-BRANCH (S3-AB-09), pattern 8.12: the target OS is chosen by the {@code List<TargetPlatform>} the registry collects, not by a branch in the shared
     * code. In the classes of opermand-ssh the bytecode of a branch on {@code TargetOs} shows as {@code ordinal()}, {@code values()}, {@code valueOf}, {@code equals},
     * {@code compareTo}, a {@code $SwitchMap$...TargetOs} read (the old-style switch), or a read of one of its constants outside a {@code TargetPlatform}
     * implementation (the {@code ==} comparison). A {@code TargetPlatform} may name its own constant ({@code return TargetOs.WINDOWS}), and so may a
     * {@code CommandLineGrammar} ({@code platform()} answers the OS whose command line it quotes; the registry joins the grammars by that answer as it joins the
     * platforms). The registry sits in opermand-app.
     * Not visible: a pattern switch (invokedynamic) and an {@code ==} inside a {@code TargetPlatform} or a {@code CommandLineGrammar}; those are review items.
     */
    static List<ArchRule> noPlatformBranch(ModuleTable table) {
        String ssh = table.packageOf("ssh") + "..";
        String targetOs = table.packageOf("domain") + ".target.TargetOs";
        String targetPlatform = table.packageOf("app") + ".target.TargetPlatform";
        String commandLineGrammar = table.packageOf("domain") + ".command.CommandLineGrammar";
        String switchMap = "$SwitchMap$" + targetOs.replace('.', '$');
        return List.of(
            ArchRuleDefinition.noClasses().that().resideInAPackage(ssh)
                .should().callCodeUnitWhere(call("branches on or enumerates the target OS",
                    c -> targetOs.equals(c.getTargetOwner().getName()) && OS_BRANCH_METHODS.contains(c.getTarget().getName())))
                .as("A-SSH-NO-PLATFORM-BRANCH: no class of opermand-ssh calls ordinal, values, valueOf, equals or compareTo on TargetOs (pattern 8.12)"),
            ArchRuleDefinition.noClasses().that().resideInAPackage(ssh)
                .should().accessFieldWhere(DescribedPredicate.describe("read the switch map of the target OS", a -> switchMap.equals(a.getTarget().getName())))
                .as("A-SSH-NO-PLATFORM-BRANCH: no class of opermand-ssh switches on TargetOs (pattern 8.12)"),
            ArchRuleDefinition.noClasses().that().resideInAPackage(ssh).and().areNotAssignableTo(targetPlatform).and().areNotAssignableTo(commandLineGrammar)
                .should().accessFieldWhere(DescribedPredicate.describe("read a TargetOs constant",
                    a -> targetOs.equals(a.getTarget().getOwner().getName())))
                .as("A-SSH-NO-PLATFORM-BRANCH: only a TargetPlatform or CommandLineGrammar implementation of opermand-ssh reads a TargetOs constant (pattern 8.12)"));
    }

    /**
     * A-REMOTE-RESULT (S3-AB-06), Principles 35: the methods of the ports (the interfaces of {@code app.remote}) do not answer with {@code Optional}, {@code boolean} or
     * {@code Boolean}, which fold "none", "unsupported" and "unknown" into one value, and an own result type that is an interface must be {@code sealed}. The result
     * types of the design are sealed interfaces or records ({@code ExecutionReport}). The one flag query is {@code CancelToken.requested()}: it reports a request
     * that was made, not an outcome of the remote side.
     */
    static List<ArchRule> remoteResult(ModuleTable table) {
        String remote = table.packageOf("app") + ".remote";
        String flagQuery = remote + ".CancelToken";
        ArchCondition<JavaMethod> sealedResult = new ArchCondition<>("answer with a sealed result, a record or void, not Optional or boolean") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                if (flagQuery.equals(method.getOwner().getName())) {
                    return;
                }
                JavaClass type = method.getRawReturnType();
                boolean folded = type.isEquivalentTo(Optional.class) || type.isEquivalentTo(boolean.class) || type.isEquivalentTo(Boolean.class);
                boolean ownLooseInterface = type.isInterface() && !type.isSealed()
                    && (type.getPackageName().equals(remote) || type.getPackageName().startsWith(remote + "."));
                if (folded || ownLooseInterface) {
                    events.add(SimpleConditionEvent.violated(method, method.getFullName() + " answers with " + type.getName()
                        + (folded ? ", which folds none, unsupported and unknown into one value" : ", an interface that is not sealed")));
                }
            }
        };
        return List.of(ArchRuleDefinition.methods().that().areDeclaredInClassesThat().resideInAPackage(remote + "..")
            .and().areDeclaredInClassesThat().areInterfaces()
            .should(sealedResult)
            .as("A-REMOTE-RESULT: a port of app.remote answers with a sealed result or a record, not Optional or boolean (stage 3 design 2.1; Principles 35)"));
    }

    /**
     * A-AUDIT-BOUNDARY (S3-AB-10), (b): {@code AuditFailedException} is an infrastructure exception; the use case turns it into
     * {@code DispatchRefusedException(AUDIT_FAILED)} at its boundary. A public method of {@code app.execution} or {@code app.file} therefore does not declare it in
     * {@code throws}. The exception is unchecked, so an undeclared leak is not visible in bytecode; the S3-UC cases fix the conversion at run time.
     */
    static List<ArchRule> auditBoundary(ModuleTable table) {
        String app = table.packageOf("app");
        String auditFailed = app + ".audit.AuditFailedException";
        ArchCondition<JavaMethod> noAuditThrows = new ArchCondition<>("not declare AuditFailedException") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                if (method.getThrowsClause().containsType(auditFailed)) {
                    events.add(SimpleConditionEvent.violated(method, method.getFullName() + " declares AuditFailedException in its throws clause"));
                }
            }
        };
        return List.of(ArchRuleDefinition.methods().that().arePublic()
            .and().areDeclaredInClassesThat().resideInAnyPackage(app + ".execution..", app + ".file..")
            .should(noAuditThrows)
            .as("A-AUDIT-BOUNDARY: a public method of app.execution or app.file does not let AuditFailedException out"));
    }

    /** A-DIR, Principles 3.2: a module's classes depend only on the modules the table allows. */
    static List<ArchRule> direction(ModuleTable table) {
        List<ArchRule> rules = new ArrayList<>();
        for (String module : table.mayUse().keySet()) {
            for (String other : table.mayUse().keySet()) {
                if (!Objects.equals(other, module) && !table.mayUse().get(module).contains(other)) {
                    rules.add(ArchRuleDefinition.noClasses().that().resideInAPackage(table.packageOf(module) + "..")
                        .should().dependOnClassesThat().resideInAPackage(table.packageOf(other) + "..")
                        .as("A-DIR: " + module + " does not depend on " + other + " (Principles 3.2)"));
                }
            }
        }
        return rules;
    }

    /** A-DOMAIN, Principles 3.2: the domain module uses only the JDK, Jackson annotations, and itself. */
    static List<ArchRule> domain(ModuleTable table) {
        String domain = table.packageOf("domain");
        return List.of(ArchRuleDefinition.classes().that().resideInAPackage(domain + "..")
            .should().onlyDependOnClassesThat().resideInAnyPackage(
                "java..", "javax..", "com.fasterxml.jackson.annotation..", domain + "..")
            .allowEmptyShould(true)
            .as("A-DOMAIN: the domain module depends on the JDK, Jackson annotations and itself only (Principles 3.2)"));
    }

    /**
     * A-CYCLE, Principles 3.2: the sub-packages directly below a module's root package form no dependency cycle. A cycle means two packages that cannot be understood,
     * tested or moved one without the other (stage 2 design 13.6, the contract / operation / failure cycles of opermand-domain). Classes that sit in the root
     * package itself are not part of any slice. One rule per package root, so the report names the module.
     */
    static List<ArchRule> cycles(List<String> packageRoots) {
        List<ArchRule> rules = new ArrayList<>();
        for (String root : packageRoots) {
            rules.add(SlicesRuleDefinition.slices().matching(root + ".(*)..").should().beFreeOfCycles()
                .as("A-CYCLE: the sub-packages of " + root + " have no dependency cycle (Principles 3.2)"));
        }
        return rules;
    }

    /** A-STRING, Principles 3.3 (check 26): no new String("..."), no hand-made intern. The comparisons themselves ({@code ==}, {@code v.equals("c")}) are a review judgement. */
    static List<ArchRule> string() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("copies a string or interns it", c -> {
                if (!"java.lang.String".equals(c.getTargetOwner().getName())) {
                    return false;
                }
                List<JavaClass> parameters = c.getTarget().getRawParameterTypes();
                return "intern".equals(c.getTarget().getName())
                    || "<init>".equals(c.getTarget().getName()) && parameters.size() == 1 && "java.lang.String".equals(parameters.getFirst().getName());
            }))
            .as("A-STRING: no new String(String) and no String.intern (Principles 3.3)"));
    }

    /** A-JDBC, Principles 4.1: Spring Data JDBC and the Boot DataSource; no JdbcTemplate of our own, no DriverManager. */
    static List<ArchRule> jdbc() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("builds raw JDBC access", c -> {
                String owner = c.getTargetOwner().getName(), name = c.getTarget().getName();
                return Set.of("org.springframework.jdbc.core.JdbcTemplate", "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate").contains(owner)
                    && "<init>".equals(name)
                    || "org.springframework.jdbc.core.simple.JdbcClient".equals(owner) && "create".equals(name)
                    || "java.sql.DriverManager".equals(owner);
            }))
            .as("A-JDBC: no new JdbcTemplate, JdbcClient.create or DriverManager (Principles 4.1)"));
    }

    /** A-WEB, Principles 3.8 (checks 27, 28): one advice that extends ResponseEntityExceptionHandler; no local @ExceptionHandler; no raw-bytes body; no Map response. */
    static List<ArchRule> web() {
        String advice = "org.springframework.web.bind.annotation.RestControllerAdvice";
        String controllerAdvice = "org.springframework.web.bind.annotation.ControllerAdvice";
        DescribedPredicate<JavaClass> isAdvice = DescribedPredicate.describe("are controller advice classes",
            c -> c.isAnnotatedWith(advice) || c.isAnnotatedWith(controllerAdvice));
        ArchCondition<JavaCodeUnit> rawBytesBody = new ArchCondition<>("not take a @RequestBody byte[]") {
            @Override
            public void check(JavaCodeUnit unit, ConditionEvents events) {
                for (JavaParameter parameter : unit.getParameters()) {
                    if (parameter.isAnnotatedWith("org.springframework.web.bind.annotation.RequestBody") && parameter.getRawType().isEquivalentTo(byte[].class)) {
                        events.add(SimpleConditionEvent.violated(unit, unit.getFullName() + " takes the request body as byte[]"));
                    }
                }
            }
        };
        ArchCondition<JavaMethod> looseResponse = new ArchCondition<>("not answer with a Map, a JSON tree or byte[]") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                boolean mapped = method.isMetaAnnotatedWith("org.springframework.web.bind.annotation.RequestMapping")
                    || method.isAnnotatedWith("org.springframework.web.bind.annotation.RequestMapping");
                if (!mapped) {
                    return;
                }
                JavaClass type = method.getRawReturnType();
                if (isLooseResponseType(type)) {
                    events.add(SimpleConditionEvent.violated(method, method.getFullName() + " answers with " + type.getName() + " instead of a record"));
                    return;
                }
                if (type.isAssignableTo("org.springframework.http.ResponseEntity")
                    && method.getReturnType() instanceof JavaParameterizedType paramType) {
                    for (JavaType arg : paramType.getActualTypeArguments()) {
                        JavaClass rawArg = arg.toErasure();
                        if (isLooseResponseType(rawArg)) {
                            events.add(SimpleConditionEvent.violated(method, method.getFullName() + " wraps " + rawArg.getName() + " in ResponseEntity instead of a record"));
                        }
                    }
                }
            }

            private boolean isLooseResponseType(JavaClass candidate) {
                return candidate.isAssignableTo(java.util.Map.class)
                    || candidate.isEquivalentTo(byte[].class)
                    || candidate.isAssignableTo("tools.jackson.databind.JsonNode")
                    || candidate.isAssignableTo("com.fasterxml.jackson.databind.JsonNode");
            }
        };
        return List.of(
            ArchRuleDefinition.classes().that(isAdvice).should().beAssignableTo("org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler")
                .allowEmptyShould(true).as("A-WEB: a controller advice extends ResponseEntityExceptionHandler (Principles 3.8)"),
            ArchRuleDefinition.methods().that().areAnnotatedWith("org.springframework.web.bind.annotation.ExceptionHandler")
                .should().beDeclaredInClassesThat(isAdvice).allowEmptyShould(true).as("A-WEB: @ExceptionHandler only in the controller advice (Principles 3.8)"),
            ArchRuleDefinition.codeUnits().should(rawBytesBody).allowEmptyShould(true).as("A-WEB: no @RequestBody byte[] (Principles 3.8)"),
            ArchRuleDefinition.methods().that().areDeclaredInClassesThat().areAnnotatedWith("org.springframework.web.bind.annotation.RestController")
                .should(looseResponse).allowEmptyShould(true).as("A-WEB: a controller answers with a record, not a Map, a JSON tree or byte[] (Principles 3.8)"));
    }

    /**
     * A-UTIL, Principles 3.0 (check 32): a class whose methods are all static is a business helper that judges data-only types from outside. State and its behaviour
     * belong in the same type. The entry point ({@code main}) is not a helper.
     */
    static List<ArchRule> util() {
        return util(UTILITY_ALLOWED);
    }

    /**
     * The same rule with an allow list. Only a constant holder or a pure value calculation (no state, no collaborator, a result that depends on its arguments alone)
     * may be listed, each with its reason documented on {@link #UTILITY_ALLOWED} (which lists {@code OAuthTokens} and {@code OAuthOwnerIdFormat}).
     */
    static List<ArchRule> util(Set<String> allowedClasses) {
        ArchCondition<JavaClass> notStaticOnly = new ArchCondition<>("not have only static methods") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (allowedClasses.contains(javaClass.getName())) {
                    return;
                }
                List<JavaMethod> methods = javaClass.getMethods().stream().filter(m -> !m.getModifiers().contains(JavaModifier.SYNTHETIC)).toList();
                boolean helper = !javaClass.isInterface() && !javaClass.isEnum() && !javaClass.isRecord() && !javaClass.isAnnotation()
                    && !methods.isEmpty() && methods.stream().allMatch(m -> m.getModifiers().contains(JavaModifier.STATIC))
                    && methods.stream().anyMatch(m -> !"main".equals(m.getName()));
                if (helper) {
                    events.add(SimpleConditionEvent.violated(javaClass, javaClass.getName() + " has only static methods"));
                }
            }
        };
        return List.of(ArchRuleDefinition.classes().should(notStaticOnly).as("A-UTIL: no class with only static methods (Principles 3.0 encapsulation)"));
    }

    /** A-DIP, Principles 3.0 (check 34): a collaborator arrives through the constructor; no lookup in the container by hand. */
    static List<ArchRule> dependencyInjection() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("looks a bean up by hand", c -> "getBean".equals(c.getTarget().getName())
                && c.getTargetOwner().isAssignableTo("org.springframework.beans.factory.BeanFactory")))
            .as("A-DIP: no class calls getBean (Principles 3.0 dependency inversion)"));
    }

    /** A-ENCAP, Principles 3.0 (check 32): state is private; a public field is allowed only when it is final. */
    static List<ArchRule> encapsulation() {
        return List.of(ArchRuleDefinition.fields().that().arePublic().should().beFinal().as("A-ENCAP: no public mutable field (Principles 3.0 encapsulation)"));
    }

    /** A-LSP, Principles 3.0 (check 34): what a subtype does not support is a result the contract names, not an UnsupportedOperationException. */
    static List<ArchRule> unsupported() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("creates an UnsupportedOperationException",
                c -> "java.lang.UnsupportedOperationException".equals(c.getTargetOwner().getName()) && "<init>".equals(c.getTarget().getName())))
            .as("A-LSP: no class throws UnsupportedOperationException (Principles 3.0 substitutability)"));
    }

    /** A-LOMBOK, Principles 8.2. */
    static List<ArchRule> lombok() {
        return List.of(ArchRuleDefinition.noClasses().should().dependOnClassesThat().resideInAnyPackage("lombok..")
            .as("A-LOMBOK: no class depends on Lombok (Principles 8.2)"));
    }

    /** A-REFLECT, Principles 8.2: no setAccessible. */
    static List<ArchRule> reflect() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("makes a member accessible",
                c -> Set.of("setAccessible", "trySetAccessible").contains(c.getTarget().getName()) && c.getTargetOwner().isAssignableTo(AccessibleObject.class)))
            .as("A-REFLECT: no class calls setAccessible (Principles 8.2)"));
    }

    /**
     * A-OPTIONAL-SLOT, Principles 3.3 and check 35 (anti-patterns O1): Optional is a return type for "no result" and nothing else. A field, a method or constructor
     * parameter and a record component are all excluded; ArchUnit has no record-component model, but the compiler makes every component a private field and a
     * canonical constructor parameter, so the field and parameter rules cover it. Collection elements ({@code List<Optional<T>>}) are not covered.
     */
    static List<ArchRule> optionalSlot() {
        ArchCondition<JavaCodeUnit> optionalParameter = new ArchCondition<>("not have a parameter of type Optional") {
            @Override
            public void check(JavaCodeUnit unit, ConditionEvents events) {
                for (JavaParameter parameter : unit.getParameters()) {
                    if (parameter.getRawType().isEquivalentTo(Optional.class)) {
                        events.add(SimpleConditionEvent.violated(unit, unit.getFullName() + " has a parameter of type Optional"));
                    }
                }
            }
        };
        return List.of(
            ArchRuleDefinition.noFields().should().haveRawType(Optional.class)
                .as("A-OPTIONAL-SLOT: no field or record component has type Optional (Principles 3.3, check 35; anti-patterns O1)"),
            ArchRuleDefinition.codeUnits().should(optionalParameter)
                .as("A-OPTIONAL-SLOT: no method or constructor parameter has type Optional (Principles 3.3, check 35; anti-patterns O1)"));
    }

    /**
     * A-OPTIONAL-GET, Principles 3.3 (anti-patterns O2): JDK API Note of Optional.get(): "The preferred alternative to this method is orElseThrow()." The pairs the
     * bytecode cannot tell apart from legitimate code (isPresent() followed by get(), orElse(null)) are a review item, not a rule.
     */
    static List<ArchRule> optionalGet() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("calls Optional.get()", c -> "java.util.Optional".equals(c.getTargetOwner().getName())
                && "get".equals(c.getTarget().getName()) && c.getTarget().getRawParameterTypes().isEmpty()))
            .as("A-OPTIONAL-GET: no class calls Optional.get(); use orElseThrow() (Principles 3.3, check 35; JDK Optional.get() API Note; anti-patterns O2)"));
    }

    /**
     * A-CHARSET, anti-patterns Z2 (checklist 15): the default character set depends on the host. Flagged: {@code String.getBytes()} without an argument,
     * {@code new String(byte[]...)} without a charset, and {@code InputStreamReader} / {@code OutputStreamWriter} constructors without a charset. The ones that
     * name a charset (String name, Charset, CharsetDecoder, CharsetEncoder) pass.
     */
    static List<ArchRule> charset() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("uses the default character set", c -> {
                String owner = c.getTargetOwner().getName(), name = c.getTarget().getName();
                List<JavaClass> parameters = c.getTarget().getRawParameterTypes();
                boolean namesCharset = parameters.stream().anyMatch(type -> CHARSET_PARAMETER_TYPES.contains(type.getName()));
                return "java.lang.String".equals(owner) && "getBytes".equals(name) && parameters.isEmpty()
                    || "java.lang.String".equals(owner) && "<init>".equals(name) && !parameters.isEmpty() && parameters.getFirst().isEquivalentTo(byte[].class) && !namesCharset
                    || Set.of("java.io.InputStreamReader", "java.io.OutputStreamWriter").contains(owner) && "<init>".equals(name) && !namesCharset;
            }))
            .as("A-CHARSET: no String.getBytes(), new String(byte[]...), new InputStreamReader or new OutputStreamWriter without a Charset (anti-patterns Z2)"));
    }

    /** A-SLEEP, anti-patterns D3 (checklist 14): wait for the event (onExit, waitFor(timeout), CountDownLatch, Future.get(timeout)), do not poll with Thread.sleep. */
    static List<ArchRule> sleep() {
        return List.of(ArchRuleDefinition.noClasses()
            .should().callCodeUnitWhere(call("calls Thread.sleep", c -> "java.lang.Thread".equals(c.getTargetOwner().getName()) && "sleep".equals(c.getTarget().getName())))
            .as("A-SLEEP: no class calls Thread.sleep (anti-patterns D3)"));
    }

    /**
     * A-TX-BOUNDARY, Principles 4.4: transaction boundaries belong to the service layer ({@code app}), never to {@code store}, {@code web},
     * {@code domain}, {@code ssh}, {@code desktop}, or {@code client}; {@code @Transactional} is also excluded from {@code server} and {@code migrate}, and no
     * {@code @Transactional} class or method may perform direct file I/O inside a DB transaction.
     */
    static List<ArchRule> transactionBoundary(ModuleTable table) {
        String springTx = "org.springframework.transaction.annotation.Transactional";
        String jakartaTx = "jakarta.transaction.Transactional";
        Set<String> txBoundaryTypes = Set.of(
            "org.springframework.transaction.support.TransactionTemplate",
            "org.springframework.transaction.support.TransactionOperations",
            "org.springframework.transaction.PlatformTransactionManager",
            "org.springframework.transaction.TransactionManager");
        Set<String> fileIoOwners = Set.of(
            "java.nio.file.Files",
            "java.io.FileInputStream",
            "java.io.FileOutputStream",
            "java.io.FileReader",
            "java.io.FileWriter",
            "java.nio.channels.FileChannel",
            "java.io.RandomAccessFile");
        DescribedPredicate<JavaClass> isTxBoundaryType = DescribedPredicate.describe("are Spring transaction boundary types",
            type -> txBoundaryTypes.contains(type.getName()));

        List<String> noTransactionalPackages = table.mayUse().keySet().stream()
            .filter(module -> !"app".equals(module))
            .map(module -> table.packageOf(module) + "..")
            .toList();
        List<String> noTxTypePackages = Stream.of("domain", "store", "ssh", "desktop", "web", "client")
            .filter(module -> table.mayUse().containsKey(module))
            .map(module -> table.packageOf(module) + "..")
            .toList();

        List<ArchRule> rules = new ArrayList<>();
        if (!noTransactionalPackages.isEmpty()) {
            String[] pkgArray = noTransactionalPackages.toArray(String[]::new);
            rules.add(ArchRuleDefinition.noClasses().that().resideInAnyPackage(pkgArray)
                .should().beAnnotatedWith(springTx)
                .allowEmptyShould(true)
                .as("A-TX-BOUNDARY: no class outside opermand-app is annotated with Spring @Transactional (Principles 4.4)"));
            rules.add(ArchRuleDefinition.noClasses().that().resideInAnyPackage(pkgArray)
                .should().beAnnotatedWith(jakartaTx)
                .allowEmptyShould(true)
                .as("A-TX-BOUNDARY: no class outside opermand-app is annotated with Jakarta @Transactional (Principles 4.4)"));
            rules.add(ArchRuleDefinition.noMethods().that().areDeclaredInClassesThat().resideInAnyPackage(pkgArray)
                .should().beAnnotatedWith(springTx)
                .allowEmptyShould(true)
                .as("A-TX-BOUNDARY: no method outside opermand-app is annotated with Spring @Transactional (Principles 4.4)"));
            rules.add(ArchRuleDefinition.noMethods().that().areDeclaredInClassesThat().resideInAnyPackage(pkgArray)
                .should().beAnnotatedWith(jakartaTx)
                .allowEmptyShould(true)
                .as("A-TX-BOUNDARY: no method outside opermand-app is annotated with Jakarta @Transactional (Principles 4.4)"));
        }
        if (!noTxTypePackages.isEmpty()) {
            String[] pkgArray = noTxTypePackages.toArray(String[]::new);
            rules.add(ArchRuleDefinition.noClasses().that().resideInAnyPackage(pkgArray)
                .should().dependOnClassesThat(isTxBoundaryType)
                .allowEmptyShould(true)
                .as("A-TX-BOUNDARY: no non-service layer depends on TransactionTemplate, TransactionOperations, or PlatformTransactionManager (Principles 4.4)"));
        }
        DescribedPredicate<JavaCall<?>> callsFileIo = call("performs direct file I/O", c -> fileIoOwners.contains(c.getTargetOwner().getName()));
        ArchCondition<JavaMethod> noFileIoCall = new ArchCondition<>("not perform direct file I/O inside a DB transaction") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                for (JavaCall<?> call : method.getCallsFromSelf()) {
                    if (callsFileIo.test(call)) {
                        events.add(SimpleConditionEvent.violated(method,
                            method.getFullName() + " calls " + call.getTargetOwner().getSimpleName() + "." + call.getTarget().getName() + " inside @Transactional"));
                    }
                }
            }
        };
        rules.add(ArchRuleDefinition.noClasses().that().areAnnotatedWith(springTx).or().areAnnotatedWith(jakartaTx)
            .should().callCodeUnitWhere(callsFileIo)
            .allowEmptyShould(true)
            .as("A-TX-NO-FILE-IO: no @Transactional class performs direct file I/O inside a DB transaction (Principles 4.4)"));
        rules.add(ArchRuleDefinition.methods().that().areAnnotatedWith(springTx).or().areAnnotatedWith(jakartaTx)
            .should(noFileIoCall)
            .allowEmptyShould(true)
            .as("A-TX-NO-FILE-IO: no @Transactional method performs direct file I/O inside a DB transaction (Principles 4.4)"));
        Set<String> txCallbacks = Set.of(
            "org.springframework.transaction.support.TransactionOperations",
            "org.springframework.transaction.support.TransactionTemplate");
        rules.add(ArchRuleDefinition.classes()
            .should(new ArchCondition<>("not perform direct file I/O inside a programmatic transaction callback") {
                @Override
                public void check(JavaClass javaClass, ConditionEvents events) {
                    for (JavaMethod method : javaClass.getMethods()) {
                        boolean takesTxStatus = method.getRawParameterTypes().stream()
                            .anyMatch(p -> "org.springframework.transaction.TransactionStatus".equals(p.getName()));
                        boolean invokesTxTemplate = method.getCallsFromSelf().stream()
                            .anyMatch(c -> txCallbacks.contains(c.getTargetOwner().getName())
                                && ("execute".equals(c.getTarget().getName()) || "executeWithoutResult".equals(c.getTarget().getName())));
                        if (!takesTxStatus && !invokesTxTemplate) {
                            continue;
                        }
                        for (JavaCall<?> call : method.getCallsFromSelf()) {
                            if (callsFileIo.test(call) && (takesTxStatus || call.isDeclaredInLambda())) {
                                events.add(SimpleConditionEvent.violated(javaClass,
                                    method.getFullName() + " calls " + call.getTargetOwner().getSimpleName() + "." + call.getTarget().getName() + " inside programmatic transaction callback"));
                            }
                        }
                    }
                }
            })
            .allowEmptyShould(true)
            .as("A-TX-NO-FILE-IO: no programmatic transaction callback performs direct file I/O inside a DB transaction (Principles 4.4)"));
        return List.copyOf(rules);
    }

    /**
     * A-MCP-TOOL: every {@code McpTool} implementation lives in {@code web.mcp.tool}, is {@code final}, and ends with {@code McpTool};
     * only {@code PublicToolDefinitions} and {@code UiToolDefinitions} may construct or build {@code SyncToolSpecification} or {@code AsyncToolSpecification}
     * (stateful or stateless) so no MCP tool can bypass the per-tool SHA-256 description gate.
     */
    static List<ArchRule> mcpTools(ModuleTable table) {
        String mcpPkg = table.packageOf("web") + ".mcp";
        String mcpToolInterface = mcpPkg + ".McpTool";
        String mcpToolImplPkg = mcpPkg + ".tool";
        Set<String> specRegistrars = Set.of(mcpPkg + ".PublicToolDefinitions", mcpPkg + ".UiToolDefinitions");
        Set<String> toolSpecOwners = Set.of(
            "io.modelcontextprotocol.server.McpServerFeatures$SyncToolSpecification",
            "io.modelcontextprotocol.server.McpServerFeatures$SyncToolSpecification$Builder",
            "io.modelcontextprotocol.server.McpServerFeatures$AsyncToolSpecification",
            "io.modelcontextprotocol.server.McpServerFeatures$AsyncToolSpecification$Builder",
            "io.modelcontextprotocol.server.McpStatelessServerFeatures$SyncToolSpecification",
            "io.modelcontextprotocol.server.McpStatelessServerFeatures$SyncToolSpecification$Builder",
            "io.modelcontextprotocol.server.McpStatelessServerFeatures$AsyncToolSpecification",
            "io.modelcontextprotocol.server.McpStatelessServerFeatures$AsyncToolSpecification$Builder"
        );
        String springAiToolAnnotation = "org.springframework.ai.tool.annotation.Tool";
        DescribedPredicate<JavaClass> mcpToolUtilsType = DescribedPredicate.describe("org.springframework.ai.mcp.McpToolUtils",
            c -> "org.springframework.ai.mcp.McpToolUtils".equals(c.getName()));
        return List.of(
            ArchRuleDefinition.classes()
                .that().implement(mcpToolInterface)
                .should().resideInAPackage(mcpToolImplPkg)
                .andShould().haveSimpleNameEndingWith("McpTool")
                .andShould().haveModifier(JavaModifier.FINAL)
                .allowEmptyShould(true)
                .as("A-MCP-TOOL: every McpTool implementation is final, named *McpTool, and resides in web.mcp.tool"),
            ArchRuleDefinition.noClasses()
                .that(notIn(specRegistrars))
                .should().callCodeUnitWhere(call("constructs or builds an MCP tool specification outside tool definitions", c -> {
                    String owner = c.getTargetOwner().getName();
                    if (!toolSpecOwners.contains(owner)) {
                        return false;
                    }
                    String name = c.getTarget().getName();
                    return "<init>".equals(name) || "builder".equals(name)
                        || c.getTarget().resolveMember().map(m -> m.getModifiers().contains(JavaModifier.STATIC)).orElse(false);
                }))
                .allowEmptyShould(true)
                .as("A-MCP-TOOL: only PublicToolDefinitions and UiToolDefinitions construct or build MCP tool specifications"),
            ArchRuleDefinition.noMethods()
                .should().beAnnotatedWith(springAiToolAnnotation)
                .allowEmptyShould(true)
                .as("A-MCP-TOOL: no method is annotated with Spring AI @Tool outside governed tool definitions"),
            ArchRuleDefinition.noClasses()
                .that(notIn(specRegistrars))
                .should().dependOnClassesThat(mcpToolUtilsType)
                .allowEmptyShould(true)
                .as("A-MCP-TOOL: only PublicToolDefinitions and UiToolDefinitions may reference org.springframework.ai.mcp.McpToolUtils"));
    }

    /**
     * A-OAUTH-APP-ISOLATION: OAuth application services and ports are isolated inside {@code opermand-app}'s
     * {@code app.oauth} package; no other package in {@code opermand-app} may depend on {@code app.oauth..}.
     */
    static List<ArchRule> oauthAppIsolation(ModuleTable table) {
        String appPkg = table.packageOf("app") + "..";
        String oauthPkg = table.packageOf("app") + ".oauth..";
        return List.of(ArchRuleDefinition.noClasses()
            .that().resideInAPackage(appPkg)
            .and().resideOutsideOfPackage(oauthPkg)
            .should().dependOnClassesThat().resideInAPackage(oauthPkg)
            .allowEmptyShould(true)
            .as("A-OAUTH-APP-ISOLATION: no class in opermand-app outside app.oauth depends on app.oauth"));
    }

    /**
     * A-WEB-PORT-ISOLATION: MCP port adapters ({@code web.mcp..}) and Admin port adapters ({@code web.admin..})
     * serve isolated servlet child contexts and must never depend on each other in either direction.
     */
    static List<ArchRule> webPortIsolation(ModuleTable table) {
        String mcpPkg = table.packageOf("web") + ".mcp..";
        String adminPkg = table.packageOf("web") + ".admin..";
        return List.of(
            ArchRuleDefinition.noClasses()
                .that().resideInAPackage(mcpPkg)
                .should().dependOnClassesThat().resideInAPackage(adminPkg)
                .allowEmptyShould(true)
                .as("A-WEB-PORT-ISOLATION: no class in web.mcp depends on web.admin"),
            ArchRuleDefinition.noClasses()
                .that().resideInAPackage(adminPkg)
                .should().dependOnClassesThat().resideInAPackage(mcpPkg)
                .allowEmptyShould(true)
                .as("A-WEB-PORT-ISOLATION: no class in web.admin depends on web.mcp"));
    }

    /**
     * A-EXPLICIT-WIRING: domain, app, ssh, desktop, and migrate never use Spring stereotypes, JSR-330/Jakarta injection
     * stereotypes, {@code @ComponentScan}, {@code @ImportResource}, or injection annotations (directly, via meta-annotations,
     * or via inherited members); store never uses class stereotypes/scans/imports on concrete classes (keeping Spring Data
     * JDBC repository interfaces) and never uses injection annotations on members (declared or inherited).
     */
    static List<ArchRule> explicitWiring(ModuleTable table) {
        String[] pureModules = {
            table.packageOf("domain") + "..",
            table.packageOf("app") + "..",
            table.packageOf("ssh") + "..",
            table.packageOf("desktop") + "..",
            table.packageOf("migrate") + ".."
        };
        String storePkg = table.packageOf("store") + "..";
        List<String> forbiddenClassAnnotations = List.of(
            "org.springframework.stereotype.Component",
            "org.springframework.stereotype.Service",
            "org.springframework.stereotype.Repository",
            "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController",
            "org.springframework.context.annotation.ComponentScan",
            "org.springframework.context.annotation.ComponentScans",
            "org.springframework.context.annotation.ImportResource",
            "jakarta.inject.Named",
            "javax.inject.Named",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource"
        );
        List<String> forbiddenInjectionAnnotations = List.of(
            "org.springframework.beans.factory.annotation.Autowired",
            "jakarta.inject.Inject",
            "javax.inject.Inject",
            "jakarta.annotation.Resource",
            "javax.annotation.Resource"
        );
        List<ArchRule> rules = new ArrayList<>();
        String springComponent = "org.springframework.stereotype.Component";
        String springConfiguration = "org.springframework.context.annotation.Configuration";
        ArchCondition<JavaClass> noDirectOrNonConfigMetaComponent = new ArchCondition<>(
            "not be annotated with @Component directly or via non-@Configuration meta-annotations"
        ) {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (JavaAnnotation<JavaClass> annotation : javaClass.getAnnotations()) {
                    String annName = annotation.getRawType().getName();
                    if (springConfiguration.equals(annName)) {
                        continue;
                    }
                    if (springComponent.equals(annName) || hasMetaAnnotation(annotation.getRawType(), springComponent, new HashSet<>())) {
                        events.add(SimpleConditionEvent.violated(javaClass,
                            javaClass.getName() + " is annotated with @Component directly or via @" + annotation.getRawType().getSimpleName()));
                    }
                }
            }
        };
        for (String ann : forbiddenClassAnnotations) {
            String simple = ann.substring(ann.lastIndexOf('.') + 1);
            if (springComponent.equals(ann)) {
                rules.add(ArchRuleDefinition.classes()
                    .that().resideInAnyPackage(pureModules)
                    .should(noDirectOrNonConfigMetaComponent)
                    .allowEmptyShould(true)
                    .as("A-EXPLICIT-WIRING: no @" + simple + " (direct or non-@Configuration meta) in domain/app/ssh/desktop/migrate"));
                rules.add(ArchRuleDefinition.classes()
                    .that().resideInAPackage(storePkg).and().areNotInterfaces()
                    .should(noDirectOrNonConfigMetaComponent)
                    .allowEmptyShould(true)
                    .as("A-EXPLICIT-WIRING: no @" + simple + " (direct or non-@Configuration meta) on concrete classes in store"));
                continue;
            }
            rules.add(ArchRuleDefinition.noClasses()
                .that().resideInAnyPackage(pureModules)
                .should().beAnnotatedWith(ann)
                .orShould().beMetaAnnotatedWith(ann)
                .allowEmptyShould(true)
                .as("A-EXPLICIT-WIRING: no @" + simple + " (direct or meta) in domain/app/ssh/desktop/migrate"));
            rules.add(ArchRuleDefinition.noClasses()
                .that().resideInAPackage(storePkg).and().areNotInterfaces()
                .should().beAnnotatedWith(ann)
                .orShould().beMetaAnnotatedWith(ann)
                .allowEmptyShould(true)
                .as("A-EXPLICIT-WIRING: no @" + simple + " (direct or meta) on concrete classes in store"));
        }
        ArchCondition<JavaClass> noInjectionMembers = new ArchCondition<>("have no declared or inherited @Autowired/@Inject/@Resource members") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (JavaField field : javaClass.getAllFields()) {
                    if ("java.lang.Object".equals(field.getOwner().getName())) {
                        continue;
                    }
                    String matched = firstMatchingAnnotation(field, forbiddenInjectionAnnotations);
                    if (matched != null) {
                        events.add(SimpleConditionEvent.violated(javaClass,
                            javaClass.getName() + " has field " + field.getFullName() + " annotated with @" + matched));
                    }
                }
                for (JavaMethod method : javaClass.getAllMethods()) {
                    if ("java.lang.Object".equals(method.getOwner().getName())) {
                        continue;
                    }
                    String matched = firstMatchingAnnotation(method, forbiddenInjectionAnnotations);
                    if (matched != null) {
                        events.add(SimpleConditionEvent.violated(javaClass,
                            javaClass.getName() + " has method " + method.getFullName() + " annotated with @" + matched));
                    }
                }
            }
        };
        rules.add(ArchRuleDefinition.classes()
            .that().resideInAnyPackage(pureModules)
            .should(noInjectionMembers)
            .allowEmptyShould(true)
            .as("A-EXPLICIT-WIRING: no declared or inherited @Autowired/@Inject/@Resource fields or methods in domain/app/ssh/desktop/migrate"));
        rules.add(ArchRuleDefinition.classes()
            .that().resideInAPackage(storePkg)
            .should(noInjectionMembers)
            .allowEmptyShould(true)
            .as("A-EXPLICIT-WIRING: no declared or inherited @Autowired/@Inject/@Resource fields or methods in store"));
        for (String ann : forbiddenInjectionAnnotations) {
            String simple = ann.substring(ann.lastIndexOf('.') + 1);
            rules.add(ArchRuleDefinition.noConstructors()
                .that().areDeclaredInClassesThat().resideInAnyPackage(pureModules)
                .should().beAnnotatedWith(ann)
                .orShould().beMetaAnnotatedWith(ann)
                .allowEmptyShould(true)
                .as("A-EXPLICIT-WIRING: no @" + simple + " constructors in domain/app/ssh/desktop/migrate"));
            rules.add(ArchRuleDefinition.noConstructors()
                .that().areDeclaredInClassesThat().resideInAPackage(storePkg)
                .should().beAnnotatedWith(ann)
                .orShould().beMetaAnnotatedWith(ann)
                .allowEmptyShould(true)
                .as("A-EXPLICIT-WIRING: no @" + simple + " constructors in store"));
        }
        return rules;
    }

    /**
     * Verified transitive leaf edges in the server parent-context bridge where a pure value record or static
     * filesystem-safety helper happens to reside in {@code opermand-store}. Direct edges from web child
     * configurations and all other transitive edges into {@code opermand-store} remain forbidden.
     */
    private static final Map<String, Set<String>> ALLOWED_LEGACY_TRANSITIVE_STORE_EDGES = Map.of(
        "io.github.jaeseongs95.opermand.server.assembly.StorageSettings",
        Set.of("io.github.jaeseongs95.opermand.store.artifact.ArtifactLimits"),
        "io.github.jaeseongs95.opermand.server.lifecycle.StartupFailureGuard",
        Set.of("io.github.jaeseongs95.opermand.store.storage.PrivateFileVault"),
        "io.github.jaeseongs95.opermand.server.lifecycle.PortalReleaseUpdater",
        Set.of("io.github.jaeseongs95.opermand.store.storage.PrivateFileVault")
    );

    /**
     * A-WEB-NO-STORE: web child configurations ({@code McpWebConfiguration}, {@code AdminWebConfiguration}) must never
     * depend directly or transitively on {@code opermand-store} configurations or adapters.
     */
    static List<ArchRule> noStoreInWebChildContexts(ModuleTable table) {
        String serverPkg = table.packageOf("server");
        String storePkg = table.packageOf("store");
        List<String> projectPackages = table.mayUse().keySet().stream().map(table::packageOf).toList();
        DescribedPredicate<JavaClass> isWebChildConfig = DescribedPredicate.describe(
            "are McpWebConfiguration or AdminWebConfiguration in " + serverPkg,
            c -> isInPackageOrSubpackage(c.getPackageName(), serverPkg)
                && ("McpWebConfiguration".equals(c.getSimpleName()) || "AdminWebConfiguration".equals(c.getSimpleName())));
        ArchCondition<JavaClass> noDirectOrTransitiveStore = new ArchCondition<>("not depend directly or transitively on " + storePkg) {
            @Override
            public void check(JavaClass root, ConditionEvents events) {
                Deque<JavaClass> queue = new ArrayDeque<>();
                Set<String> visited = new HashSet<>();
                Map<String, String> parent = new HashMap<>();
                queue.add(root);
                visited.add(root.getName());
                while (!queue.isEmpty()) {
                    JavaClass current = queue.poll();
                    for (Dependency dep : current.getDirectDependenciesFromSelf()) {
                        JavaClass target = dep.getTargetClass();
                        if (target.getName().equals(current.getName())) {
                            continue;
                        }
                        if (isInPackageOrSubpackage(target.getPackageName(), storePkg)) {
                            boolean isDirect = current.getName().equals(root.getName());
                            if (isDirect || !isAllowedLegacyTransitiveStoreEdge(current.getName(), target.getName())) {
                                events.add(SimpleConditionEvent.violated(root,
                                    formatDependencyChain(root.getName(), current.getName(), target.getName(), parent)));
                            }
                            continue;
                        }
                        if (isInAnyPackage(target.getPackageName(), projectPackages) && visited.add(target.getName())) {
                            parent.put(target.getName(), current.getName());
                            queue.add(target);
                        }
                    }
                }
            }
        };
        return List.of(
            ArchRuleDefinition.classes()
                .that(isWebChildConfig)
                .should(noDirectOrTransitiveStore)
                .allowEmptyShould(true)
                .as("A-WEB-NO-STORE: McpWebConfiguration and AdminWebConfiguration never depend directly or transitively on opermand-store"));
    }

    private static boolean hasAnnotationOrMeta(CanBeAnnotated target, String annotationType) {
        return target.isAnnotatedWith(annotationType) || target.isMetaAnnotatedWith(annotationType);
    }

    private static boolean hasMetaAnnotation(JavaClass annotationType, String targetName, Set<String> visited) {
        if (!visited.add(annotationType.getName())) {
            return false;
        }
        for (JavaAnnotation<JavaClass> meta : annotationType.getAnnotations()) {
            String metaName = meta.getRawType().getName();
            if (targetName.equals(metaName) || hasMetaAnnotation(meta.getRawType(), targetName, visited)) {
                return true;
            }
        }
        return false;
    }

    private static String firstMatchingAnnotation(CanBeAnnotated target, List<String> annotationTypes) {
        for (String ann : annotationTypes) {
            if (hasAnnotationOrMeta(target, ann)) {
                return ann;
            }
        }
        return null;
    }

    private static boolean isInPackageOrSubpackage(String packageName, String basePackage) {
        return packageName.equals(basePackage) || packageName.startsWith(basePackage + ".");
    }

    private static boolean isInAnyPackage(String packageName, List<String> basePackages) {
        for (String base : basePackages) {
            if (isInPackageOrSubpackage(packageName, base)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllowedLegacyTransitiveStoreEdge(String fromClass, String toStoreClass) {
        Set<String> allowed = ALLOWED_LEGACY_TRANSITIVE_STORE_EDGES.get(fromClass);
        return allowed != null && allowed.contains(toStoreClass);
    }

    private static String formatDependencyChain(String rootName, String lastFrom, String storeTarget, Map<String, String> parent) {
        Deque<String> chain = new ArrayDeque<>();
        chain.push(storeTarget);
        String cursor = lastFrom;
        while (cursor != null) {
            chain.push(cursor);
            if (cursor.equals(rootName)) {
                break;
            }
            cursor = parent.get(cursor);
        }
        return "web child configuration reaches opermand-store via " + String.join(" -> ", chain);
    }

    private static DescribedPredicate<JavaCall<?>> call(String description, Predicate<JavaCall<?>> predicate) {
        return DescribedPredicate.describe(description, predicate);
    }

    private static DescribedPredicate<JavaClass> notIn(Set<String> classNames) {
        return DescribedPredicate.describe("are not in " + classNames, javaClass -> !classNames.contains(javaClass.getName()));
    }
}
