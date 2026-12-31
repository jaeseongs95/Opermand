package io.github.jaeseongs95.opermand.buildlogic;

import java.io.File;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.inject.Inject;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.DependencyResolveDetails;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.file.Directory;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;
import org.gradle.api.tasks.testing.logging.TestExceptionFormat;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension;
import org.gradle.testing.jacoco.tasks.JacocoReport;

/**
 * Shared Java 25, dependency alignment, compiler strictness, JaCoCo, and isolated test execution
 * convention plugin applied directly by each subproject.
 */
public final class OpermandJavaConventionsPlugin implements Plugin<Project> {

    public interface InjectedFileSystem {
        @Inject
        FileSystemOperations getFileSystem();
    }

    private static final Pattern POSITIVE_INT_REGEX = Pattern.compile("[1-9][0-9]*");
    private static final Pattern HEAP_SIZE_REGEX = Pattern.compile("[1-9][0-9]*[kKmMgG]?");
    private static final Set<String> ALLOWED_FS_ABILITIES = Set.of("posix", "links", "acl");
    private static final Pattern HOST_SESSION_VARIABLE = Pattern.compile(
        "(CLAUDE|CODEX|GEMINI|ANTHROPIC|OPENAI|BRIDGE_|PORTAL_|OPERMAND_|JEV_).*",
        Pattern.CASE_INSENSITIVE
    );
    private static final Set<String> TOMCAT_MODULES = Set.of(
        "tomcat-embed-core", "tomcat-embed-el", "tomcat-embed-websocket"
    );
    private static final Set<String> LOGBACK_MODULES = Set.of("logback-classic", "logback-core");
    private static final Set<String> JACKSON3_CORE_MODULES = Set.of("jackson-core", "jackson-databind");
    private static final Set<String> JACKSON3_DATAFORMAT_MODULES = Set.of(
        "jackson-dataformat-yaml", "jackson-dataformat-toml"
    );

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply("java-library");
        project.getPluginManager().apply("jacoco");
        project.getPluginManager().apply("opermand.license-collector");

        project.setGroup("io.github.jaeseongs95.opermand");

        OpermandBomVersions versions = OpermandBomVersions.load(project);
        project.getExtensions().getExtraProperties().set("springBootVersion", versions.springBootVersion());
        project.getExtensions().getExtraProperties().set("springAiVersion", versions.springAiVersion());

        project.getBuildscript().getConfigurations().configureEach(cfg -> {
            cfg.getResolutionStrategy().cacheDynamicVersionsFor(30, TimeUnit.DAYS);
            cfg.getResolutionStrategy().cacheChangingModulesFor(30, TimeUnit.DAYS);
            cfg.getResolutionStrategy().eachDependency(OpermandJavaConventionsPlugin::alignBuildscriptDependency);
        });

        project.getExtensions().configure(JavaPluginExtension.class, javaExt ->
            javaExt.getToolchain().getLanguageVersion().set(JavaLanguageVersion.of(25))
        );

        project.getConfigurations().configureEach(cfg -> {
            Map<String, String> exclusion = new LinkedHashMap<>();
            exclusion.put("group", "com.vaadin.external.google");
            exclusion.put("module", "android-json");
            cfg.exclude(exclusion);
            cfg.getResolutionStrategy().cacheDynamicVersionsFor(30, TimeUnit.DAYS);
            cfg.getResolutionStrategy().cacheChangingModulesFor(30, TimeUnit.DAYS);
            cfg.getResolutionStrategy().eachDependency(OpermandJavaConventionsPlugin::alignRuntimeDependency);
        });

        DependencyHandler deps = project.getDependencies();
        String bootPlatform = "org.springframework.boot:spring-boot-dependencies:" + versions.springBootVersion();
        deps.add("implementation", deps.platform(bootPlatform));
        deps.add("testImplementation", deps.platform(bootPlatform));
        if (!"opermand-domain".equals(project.getName())) {
            deps.add("testImplementation", deps.testFixtures(deps.project(Map.of("path", ":opermand-domain"))));
        }
        deps.add("testImplementation", "org.junit.jupiter:junit-jupiter");
        deps.add("testImplementation", "org.assertj:assertj-core");
        deps.add("testImplementation", "org.veridger:ledger-test-adapter:18.3.0");
        deps.add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher");

        project.getTasks().withType(JavaCompile.class).configureEach(compile -> {
            compile.getOptions().setEncoding("UTF-8");
            compile.getOptions().getCompilerArgs().addAll(List.of("-Xlint:all", "-Werror", "-parameters"));
        });

        String testCpus = statedTestSize(
            project,
            "cpus",
            POSITIVE_INT_REGEX,
            "a positive whole number that fits an int (the processors a test JVM sees)",
            true
        );
        String testHeap = statedTestSize(
            project,
            "heap",
            HEAP_SIZE_REGEX,
            "a positive whole number with an optional k, m or g, such as 512m (the heap of a test JVM)",
            false
        );
        String testForks = statedTestSize(
            project,
            "forks",
            POSITIVE_INT_REGEX,
            "a positive whole number that fits an int (the test JVMs Gradle runs at the same time)",
            true
        );
        String testRequire = parseRequiredAbilitiesProperty(project);
        Set<String> requiredAbilities = testRequire == null
            ? Set.of()
            : Set.copyOf(Arrays.asList(testRequire.split(",")));

        Set<String> excludedFsTags = project.getProviders().of(FsAbilitiesValueSource.class, spec -> {
            spec.getParameters().getProbeBasePath().set(
                project.getRootProject().getLayout().getBuildDirectory().getAsFile().get().getAbsolutePath()
            );
            spec.getParameters().getRequiredAbilities().set(requiredAbilities);
        }).get();

        boolean coverageEnabled = isCoverageEnabled(project);
        Provider<Directory> isolatedFolders = project.getLayout().getBuildDirectory().dir("isolated");
        FileSystemOperations fileSystem = project.getObjects().newInstance(InjectedFileSystem.class).getFileSystem();

        project.getTasks().withType(Test.class).configureEach(test -> {
            test.useJUnitPlatform(junit -> {
                if (!excludedFsTags.isEmpty()) {
                    junit.excludeTags(excludedFsTags.toArray(String[]::new));
                }
            });
            test.getExtensions().configure(JacocoTaskExtension.class, jacoco -> jacoco.setEnabled(coverageEnabled));
            isolateFromHost(test, isolatedFolders, fileSystem);
            test.getOutputs().doNotCacheIf(
                "a test run is run, not replayed: it starts processes and reads the machine",
                _ -> true
            );
            test.jvmArgs("-Xshare:off");
            if (testCpus != null) {
                test.jvmArgs("-XX:ActiveProcessorCount=" + testCpus);
                test.systemProperty("portal.test.stated.cpus", testCpus);
            }
            if (testHeap != null) {
                test.setMaxHeapSize(testHeap);
                test.systemProperty("portal.test.stated.heap", testHeap);
            }
            if (testForks != null) {
                test.setMaxParallelForks(Integer.parseInt(testForks));
                test.systemProperty("portal.test.stated.forks", testForks);
            }
            if (testRequire != null) {
                test.systemProperty("portal.test.require", testRequire);
            }
            test.testLogging(logging -> {
                logging.events("failed");
                logging.setExceptionFormat(TestExceptionFormat.FULL);
            });
        });

        project.getTasks().named("test", Test.class, test ->
            test.useJUnitPlatform(junit -> junit.excludeTags("scale", "stress"))
        );

        project.getTasks().named("jacocoTestReport", JacocoReport.class, report -> {
            report.dependsOn(project.getTasks().named("test"));
            report.reports(reports -> {
                reports.getXml().getRequired().set(true);
                reports.getHtml().getRequired().set(false);
            });
        });
    }

    private static void alignBuildscriptDependency(DependencyResolveDetails details) {
        String group = details.getRequested().getGroup();
        String name = details.getRequested().getName();
        if ("org.apache.commons".equals(group) && "commons-lang3".equals(name)) {
            details.useVersion("3.20.0");
            details.because("Require non-vulnerable commons-lang3 in build and plugin classpaths");
        } else if ("org.bouncycastle".equals(group) && "bcprov-jdk18on".equals(name)) {
            details.useVersion("1.87");
            details.because("Require non-vulnerable BouncyCastle provider in build and plugin classpaths");
        }
    }

    private static void alignRuntimeDependency(DependencyResolveDetails details) {
        String group = details.getRequested().getGroup();
        String name = details.getRequested().getName();
        switch (group) {
            case "org.apache.tomcat.embed" -> {
                if (TOMCAT_MODULES.contains(name)) {
                    details.useVersion("11.0.30");
                    details.because("align patched Tomcat across all configurations including testFixtures");
                }
            }
            case "ch.qos.logback" -> {
                if (LOGBACK_MODULES.contains(name)) {
                    details.useVersion("1.6.8");
                    details.because("align patched Logback across all configurations including testFixtures");
                }
            }
            case "net.minidev" -> {
                if ("json-smart".equals(name)) {
                    details.useVersion("2.6.1");
                    details.because("align patched json-smart across all configurations including testFixtures");
                }
            }
            case "org.apache.commons" -> {
                if ("commons-lang3".equals(name)) {
                    details.useVersion("3.20.0");
                    details.because("align patched commons-lang3 across all configurations including testFixtures");
                }
            }
            case "org.bouncycastle" -> {
                if ("bcprov-jdk18on".equals(name)) {
                    details.useVersion("1.87");
                    details.because("align patched Bouncy Castle across all configurations including testFixtures");
                }
            }
            case "com.h2database" -> {
                if ("h2".equals(name)) {
                    details.useVersion("2.6.260");
                    details.because("align patched H2 across all configurations including testFixtures");
                }
            }
            case "com.fasterxml.jackson.core" -> {
                if ("jackson-annotations".equals(name)) {
                    details.useVersion("2.23");
                    details.because("align Jackson 2 annotations across all configurations including testFixtures");
                } else if (JACKSON3_CORE_MODULES.contains(name)) {
                    details.useVersion("2.23.1");
                    details.because("align patched Jackson 2 across all configurations including testFixtures");
                }
            }
            case "tools.jackson.core" -> {
                if (JACKSON3_CORE_MODULES.contains(name)) {
                    details.useVersion("3.3.1");
                    details.because("align patched Jackson 3 across all configurations including testFixtures");
                }
            }
            case "tools.jackson.dataformat" -> {
                if (JACKSON3_DATAFORMAT_MODULES.contains(name)) {
                    details.useVersion("3.3.1");
                    details.because("align patched Jackson 3 dataformats across all configurations including testFixtures");
                }
            }
            case "org.objenesis" -> {
                if ("objenesis".equals(name)) {
                    details.useVersion("3.6");
                    details.because("align patched Objenesis across all configurations including testFixtures");
                }
            }
            default -> {
            }
        }
    }

    private static String statedTestSize(
        Project project,
        String name,
        Pattern valid,
        String expected,
        boolean isCount
    ) {
        String value = project.getProviders().gradleProperty("portal.test." + name).getOrNull();
        if (value == null) {
            return null;
        }
        if (!valid.matcher(value).matches() || (isCount && !fitsPositiveInt(value))) {
            throw new GradleException("-Pportal.test." + name + " must be " + expected + ", but is '" + value + "'");
        }
        return value;
    }

    private static boolean fitsPositiveInt(String value) {
        try {
            return Integer.parseInt(value) > 0;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private static String parseRequiredAbilitiesProperty(Project project) {
        String value = project.getProviders().gradleProperty("portal.test.require").getOrNull();
        if (value == null) {
            return null;
        }
        String[] names = value.split(",", -1);
        for (String name : names) {
            if (!ALLOWED_FS_ABILITIES.contains(name)) {
                throw new GradleException(
                    "-Pportal.test.require must be a comma separated list of [acl, links, posix] without blanks, but is '" + value + "'"
                );
            }
        }
        return value;
    }

    private static boolean isCoverageEnabled(Project project) {
        Boolean prop = project.getProviders()
            .gradleProperty("portal.test.coverage")
            .map(v -> v.equalsIgnoreCase("true"))
            .getOrElse(false);
        if (Boolean.TRUE.equals(prop)) {
            return true;
        }
        return project.getGradle().getStartParameter().getTaskNames().stream().anyMatch(taskName -> {
            String lower = taskName.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("jacoco") || lower.equals("sonar") || lower.endsWith(":sonar");
        });
    }

    private static void isolateFromHost(
        Test test,
        Provider<Directory> isolatedFolders,
        FileSystemOperations fileSystem
    ) {
        Map<String, Object> env = test.getEnvironment();
        env.keySet().removeIf(key -> HOST_SESSION_VARIABLE.matcher(key).matches());
        env.keySet().removeIf(key ->
            key.equalsIgnoreCase("JAVA_TOOL_OPTIONS") || key.equalsIgnoreCase("JDK_JAVA_OPTIONS")
        );
        Directory rootDir = isolatedFolders.get();
        File home = rootDir.dir(test.getName() + "/home").getAsFile();
        File temporary = rootDir.dir(test.getName() + "/tmp").getAsFile();
        Map<String, File> folders = new LinkedHashMap<>();
        folders.put("HOME", home);
        folders.put("USERPROFILE", home);
        folders.put("APPDATA", new File(home, "AppData/Roaming"));
        folders.put("LOCALAPPDATA", new File(home, "AppData/Local"));
        folders.put("TEMP", temporary);
        folders.put("TMP", temporary);
        folders.put("TMPDIR", temporary);
        folders.forEach((variable, folder) -> {
            env.keySet().removeIf(key -> key.equalsIgnoreCase(variable));
            test.environment(variable, folder.getAbsolutePath());
        });
        env.keySet().removeIf(key -> key.equalsIgnoreCase("GIT_CEILING_DIRECTORIES"));
        test.environment("GIT_CEILING_DIRECTORIES", rootDir.getAsFile().getAbsolutePath());
        env.keySet().removeIf(key -> key.equalsIgnoreCase("GIT_CONFIG_NOSYSTEM"));
        test.environment("GIT_CONFIG_NOSYSTEM", "1");
        test.systemProperty("user.home", home.getAbsolutePath());
        test.systemProperty("java.io.tmpdir", temporary.getAbsolutePath());

        List<File> ownFolders = List.of(home, temporary);
        List<File> allFolders = List.copyOf(folders.values());
        test.doFirst(_ -> {
            fileSystem.delete(spec -> spec.delete(ownFolders));
            for (File folder : allFolders) {
                if (!folder.mkdirs() && !folder.isDirectory()) {
                    throw new GradleException("Failed to create isolated test folder: " + folder);
                }
            }
        });
    }
}
