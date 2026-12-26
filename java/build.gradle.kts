// Shared build of the Java product. Module-specific dependencies live in each module's build.gradle.kts;
// versions come from the Spring Boot BOM and the Spring AI BOM, and a build file names a version only for a library that neither BOM manages.

import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

plugins {
    jacoco
    id("org.sonarqube") version "7.5.0.8588"
    id("opermand.license-check")
}

// A Gradle service a build script takes by injection, for the work a task does when it runs (FileSystemOperations: the isolated test folders are emptied before a test run).
interface InjectedFileSystem {
    @get:Inject
    val fileSystem: FileSystemOperations
}

val springBootVersion = property("springBootVersion")

allprojects {
    group = "io.github.jaeseongs95.opermand"
    repositories {
        mavenCentral()
    }
}

sonar {
    properties {
        property("sonar.projectKey", "opermand")
        property("sonar.projectName", "Opermand")
        property("sonar.sourceEncoding", "UTF-8")
        property("sonar.verbose", "false")
        property("sonar.log.level", "INFO")
        property(
            "sonar.javascript.lcov.reportPaths",
            layout.buildDirectory.file("reports/js/lcov.info").get().asFile.absolutePath
        )
    }
}

// The sizes of the test JVMs are Gradle's own unless a run states them: this build fixes no heap, no processor count and no fork count. Development Principles 7.4: "the Gradle
// parallelism (--max-workers), the number of test forks, the heap and the CPUs per test JVM are values the project sets in the execution command of its own work (or in a
// setting dedicated to that work) only; they are not set globally in a setting or folder that several sessions or projects share." A computer states them for itself, on
// the command line or in the gradle.properties of the Gradle user home it dedicates to this project: -Pportal.test.cpus=<n> (-XX:ActiveProcessorCount), -Pportal.test.heap=<size>
// (maxHeapSize, for example 512m or 1g) and -Pportal.test.forks=<n> (maxParallelForks). Without them the JVM and Gradle defaults apply. A value that is not a positive
// whole number (or, for the heap, a whole number with an optional k, m or g) stops the build while it is configured. The modules that must not
// run their tests in parallel (the tasks realOpenSshTest of opermand-ssh and externalDbmsTest of opermand-store: a shared account on one server, a shared schema) say so in their own
// build file. A count (cpus, forks) that the pattern accepts but that is larger than an int is refused here too, with the property name and the value; the smallest heap is
// the JVM's to refuse, with its own message.
fun statedTestSize(name: String, valid: Regex, expected: String, isCount: Boolean = false): String? = providers.gradleProperty("portal.test.$name").orNull?.also {
    if (!valid.matches(it) || (isCount && it.toIntOrNull() == null)) {
        throw GradleException("-Pportal.test.$name must be $expected, but is '$it'")
    }
}

val testCpus: String? = statedTestSize("cpus", Regex("[1-9][0-9]*"), "a positive whole number that fits an int (the processors a test JVM sees)", isCount = true)
val testHeap: String? = statedTestSize("heap", Regex("[1-9][0-9]*[kKmMgG]?"), "a positive whole number with an optional k, m or g, such as 512m (the heap of a test JVM)")
val testForks: String? = statedTestSize("forks", Regex("[1-9][0-9]*"), "a positive whole number that fits an int (the test JVMs Gradle runs at the same time)", isCount = true)

// The file-system abilities a run requires of its machine: -Pportal.test.require=posix,links says that the run must be able to make permission bits (posix) and
// symbolic links (links), and -Pportal.test.require=acl that it must have access control lists. A test that needs such an ability and does not find it is skipped on a machine
// without the property (a Windows user token cannot make a symbolic link, an NTFS volume has no permission bits); with the property the same test fails, so a CI step that states what its
// runner offers can never pass by skipping. The build only checks the names and hands the list to the test JVM as the system property portal.test.require, which the test code reads.
val testRequire: String? = providers.gradleProperty("portal.test.require").orNull?.also { value ->
    val allowed = setOf("posix", "links", "acl")
    // The names are compared as they are given, not trimmed: the test code compares the same text, so a name with a blank around it (or an empty name) is refused here, as a size
    // property with a blank is.
    val names = value.split(',')
    if (names.any { it !in allowed }) {
        throw GradleException("-Pportal.test.require must be a comma separated list of ${allowed.sorted()} without blanks, but is '$value'")
    }
}
val requiredAbilities: Set<String> = testRequire?.split(',')?.toSet() ?: emptySet()

// Detect file-system abilities through a ValueSource so Configuration Cache stores the result instead of re-probing on every configuration.
// Any ability explicitly requested through -Pportal.test.require is never excluded, so a runner lacking a required ability fails the test.
abstract class FsAbilitiesValueSource : ValueSource<Set<String>, FsAbilitiesValueSource.Params> {
    interface Params : ValueSourceParameters {
        val probeBasePath: Property<String>
        val requiredAbilities: SetProperty<String>
    }

    override fun obtain(): Set<String> {
        val required = parameters.requiredAbilities.get()
        val tags = mutableSetOf<String>()
        val probeBase = java.nio.file.Path.of(parameters.probeBasePath.get())
        java.nio.file.Files.createDirectories(probeBase)
        val store = java.nio.file.Files.getFileStore(probeBase)
        val supportsPosix = store.supportsFileAttributeView("posix")
        val supportsAcl = store.supportsFileAttributeView("acl")
        val probeDir = java.nio.file.Files.createTempDirectory(probeBase, "fs-probe-")
        var supportsLinks: Boolean
        var supportsAclDeleteBlocked = false
        try {
            val target = probeDir.resolve("t")
            val link = probeDir.resolve("l")
            java.nio.file.Files.writeString(target, "x")
            supportsLinks = try {
                java.nio.file.Files.createSymbolicLink(link, target)
                true
            } catch (_: java.io.IOException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (supportsAcl) {
                val aclDir = java.nio.file.Files.createDirectory(probeDir.resolve("acl"))
                val view = java.nio.file.Files.getFileAttributeView(aclDir, java.nio.file.attribute.AclFileAttributeView::class.java)
                if (view != null) {
                    val owner = view.owner
                    val withoutDelete = java.util.EnumSet.complementOf(
                        java.util.EnumSet.of(
                            java.nio.file.attribute.AclEntryPermission.DELETE,
                            java.nio.file.attribute.AclEntryPermission.DELETE_CHILD
                        )
                    )
                    view.acl = listOf(
                        java.nio.file.attribute.AclEntry.newBuilder()
                            .setType(java.nio.file.attribute.AclEntryType.ALLOW)
                            .setPrincipal(owner)
                            .setPermissions(withoutDelete)
                            .setFlags(
                                java.nio.file.attribute.AclEntryFlag.FILE_INHERIT,
                                java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT
                            )
                            .build()
                    )
                    val probe = java.nio.file.Files.createFile(aclDir.resolve("p"))
                    supportsAclDeleteBlocked = try {
                        java.nio.file.Files.delete(probe)
                        false
                    } catch (_: java.nio.file.AccessDeniedException) {
                        true
                    } finally {
                        view.acl = listOf(
                            java.nio.file.attribute.AclEntry.newBuilder()
                                .setType(java.nio.file.attribute.AclEntryType.ALLOW)
                                .setPrincipal(owner)
                                .setPermissions(java.util.EnumSet.allOf(java.nio.file.attribute.AclEntryPermission::class.java))
                                .setFlags(
                                    java.nio.file.attribute.AclEntryFlag.FILE_INHERIT,
                                    java.nio.file.attribute.AclEntryFlag.DIRECTORY_INHERIT
                                )
                                .build()
                        )
                        java.nio.file.Files.deleteIfExists(probe)
                    }
                }
            }
        } finally {
            probeDir.toFile().deleteRecursively()
        }
        val supportsWindowsNtfs = supportsAcl && !supportsPosix
        if (!supportsPosix && "posix" !in required) tags.add("fs-posix")
        if (!supportsAcl && "acl" !in required) tags.add("fs-acl")
        if (!supportsLinks && "links" !in required) tags.add("fs-links")
        if (!supportsAclDeleteBlocked) tags.add("fs-acl-delete-blocked")
        if (!supportsWindowsNtfs && "acl" !in required) tags.add("windows-only")
        return tags.toSet()
    }
}

val excludedFsTags: Set<String> = providers.of(FsAbilitiesValueSource::class.java) {
    parameters.probeBasePath.set(layout.buildDirectory.asFile.get().absolutePath)
    parameters.requiredAbilities.set(requiredAbilities)
}.get()

// Enable JaCoCo bytecode instrumentation only when coverage or Sonar tasks are requested, or via -Pportal.test.coverage=true.
val coverageEnabled: Boolean =
    providers.gradleProperty("portal.test.coverage").map { it.equals("true", ignoreCase = true) }.getOrElse(false) ||
    gradle.startParameter.taskNames.any {
        it.contains("jacoco", ignoreCase = true) || it.equals("sonar", ignoreCase = true) || it.endsWith(":sonar", ignoreCase = true)
    }

/** The variables the host agents set in their session (a test must not see them): agent host variables and this product's BRIDGE_* / PORTAL_* / OPERMAND_* / legacy JEV_* settings. */
val hostSessionVariable = Regex("(CLAUDE|CODEX|GEMINI|ANTHROPIC|OPENAI|BRIDGE_|PORTAL_|OPERMAND_|JEV_).*", RegexOption.IGNORE_CASE)

subprojects {
    pluginManager.apply("java-library")
    pluginManager.apply("jacoco")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    configurations.configureEach {
        // Unmaintained 2013 repackage with uncontrolled-recursion DoS (unused by repository tests; excluded across all configurations).
        exclude(group = "com.vaadin.external.google", module = "android-json")
        resolutionStrategy.eachDependency {
            when (requested.group) {
                "org.apache.tomcat.embed" -> if (requested.name in setOf("tomcat-embed-core", "tomcat-embed-el", "tomcat-embed-websocket")) {
                    useVersion("11.0.30")
                    because("align patched Tomcat across all configurations including testFixtures")
                }
                "ch.qos.logback" -> if (requested.name in setOf("logback-classic", "logback-core")) {
                    useVersion("1.6.8")
                    because("align patched Logback across all configurations including testFixtures")
                }
                "net.minidev" -> if (requested.name == "json-smart") {
                    useVersion("2.6.1")
                    because("align patched json-smart across all configurations including testFixtures")
                }
                "org.apache.commons" -> if (requested.name == "commons-lang3") {
                    useVersion("3.20.0")
                    because("align patched commons-lang3 across all configurations including testFixtures")
                }
                "org.bouncycastle" -> if (requested.name == "bcprov-jdk18on") {
                    useVersion("1.87")
                    because("align patched Bouncy Castle across all configurations including testFixtures")
                }
                "com.h2database" -> if (requested.name == "h2") {
                    useVersion("2.6.260")
                    because("align patched H2 across all configurations including testFixtures")
                }
                "com.fasterxml.jackson.core" -> when (requested.name) {
                    "jackson-annotations" -> {
                        useVersion("2.23")
                        because("align Jackson 2 annotations across all configurations including testFixtures")
                    }
                    "jackson-core", "jackson-databind" -> {
                        useVersion("2.23.1")
                        because("align patched Jackson 2 across all configurations including testFixtures")
                    }
                }
                "tools.jackson.core" -> if (requested.name in setOf("jackson-core", "jackson-databind")) {
                    useVersion("3.3.1")
                    because("align patched Jackson 3 across all configurations including testFixtures")
                }
                "tools.jackson.dataformat" -> if (requested.name in setOf("jackson-dataformat-yaml", "jackson-dataformat-toml")) {
                    useVersion("3.3.1")
                    because("align patched Jackson 3 dataformats across all configurations including testFixtures")
                }
                "org.objenesis" -> if (requested.name == "objenesis") {
                    useVersion("3.6")
                    because("align patched Objenesis across all configurations including testFixtures")
                }
            }
        }
    }

    dependencies {
        "implementation"(platform("org.springframework.boot:spring-boot-dependencies:$springBootVersion"))
        "testImplementation"(platform("org.springframework.boot:spring-boot-dependencies:$springBootVersion"))
        if (project.name != "opermand-domain") {
            "testImplementation"(testFixtures(project(":opermand-domain")))
        }
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testImplementation"("org.assertj:assertj-core")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        // Every javac warning is a failure (Principles 7.4). -parameters: Spring (@ConfigurationProperties records, @McpTool) names parameters from the bytecode.
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror", "-parameters"))
    }

    // Isolation of a test run from the machine and the session that starts Gradle (Test.environment, Test.systemProperty:
    // https://docs.gradle.org/current/dsl/org.gradle.api.tasks.testing.Test.html). A forked JVM inherits the environment of the Gradle process, so without
    // this a test could reach the MCP server of the agent session that ran the build, this product's own BRIDGE_* settings and the real home folder.
    // The folders are per task under the module's build folder, so working copies and modules that run at the same time never share a file.
    // The block is the same as in the other products of the family.
    val isolatedFolders = layout.buildDirectory.dir("isolated")

    fun <T> T.isolateFromHost() where T : Task, T : JavaForkOptions {
        environment.keys.removeIf { hostSessionVariable.matches(it) }
        // The JVM reads these two on its own start and puts what they hold (-Xmx, -XX:ActiveProcessorCount ...) next to the test JVM's arguments; a host value must not size a test
        // JVM behind the run's back. Case-insensitive like the other removals: Windows names are.
        environment.keys.removeIf { it.equals("JAVA_TOOL_OPTIONS", ignoreCase = true) || it.equals("JDK_JAVA_OPTIONS", ignoreCase = true) }
        val home = isolatedFolders.get().dir("$name/home").asFile
        val temporary = isolatedFolders.get().dir("$name/tmp").asFile
        val folders = mapOf(
            "HOME" to home, "USERPROFILE" to home, "APPDATA" to home.resolve("AppData/Roaming"), "LOCALAPPDATA" to home.resolve("AppData/Local"),
            "TEMP" to temporary, "TMP" to temporary, "TMPDIR" to temporary,
        )
        folders.forEach { (variable, folder) ->
            environment.keys.removeIf { it.equals(variable, ignoreCase = true) } // Windows names are case-insensitive
            environment(variable, folder.absolutePath)
        }
        // The isolated folders lie inside this checkout, whose .git would make git see them as part of the repository. A git ceiling stops the search for a repository at the
        // isolated folders (https://git-scm.com/docs/git#Documentation/git.txt-codeGITCEILINGDIRECTORIEScode).
        environment.keys.removeIf { it.equals("GIT_CEILING_DIRECTORIES", ignoreCase = true) }
        environment("GIT_CEILING_DIRECTORIES", isolatedFolders.get().asFile.absolutePath)
        // HOME above hides the user's git configuration, but not the system one (Git for Windows keeps core.autocrlf there), which would reach every temporary repository a test makes.
        // GIT_CONFIG_NOSYSTEM stops git from reading it (https://git-scm.com/docs/git#Documentation/git.txt-codeGITCONFIGNOSYSTEMcode).
        environment.keys.removeIf { it.equals("GIT_CONFIG_NOSYSTEM", ignoreCase = true) }
        environment("GIT_CONFIG_NOSYSTEM", "1")
        // On Windows user.home and java.io.tmpdir come from the OS profile, not from the variables above.
        systemProperty("user.home", home.absolutePath)
        systemProperty("java.io.tmpdir", temporary.absolutePath)
        // The folders of an earlier run are emptied before this one starts: a test run that left its temporary files behind would otherwise add them to the next run's, and the folder
        // would grow by every run. The work is Gradle's injectable FileSystemOperations.delete (a file it cannot delete fails the task, it is not skipped; it also deletes the read-only
        // files git makes under .git/objects, which Kotlin's File.deleteRecursively does not on Windows). The lambda holds this service and local files, no project object, which the
        // configuration cache could not store
        // (https://docs.gradle.org/current/userguide/configuration_cache_requirements.html, "Requirements" > "Using the injected services").
        val fileSystem = objects.newInstance<InjectedFileSystem>().fileSystem
        val ownFolders = listOf(home, temporary)
        val allFolders = folders.values.toList()
        doFirst {
            fileSystem.delete { delete(ownFolders) }
            allFolders.forEach { it.mkdirs() }
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform {
            if (excludedFsTags.isNotEmpty()) {
                excludeTags(*excludedFsTags.toTypedArray())
            }
        }
        extensions.configure<JacocoTaskExtension> {
            isEnabled = coverageEnabled
        }
        isolateFromHost()
        // A test run is run again and not replayed from the build cache (org.gradle.caching): the tests start real processes and read the machine, and their point is that they ran
        // here and now. Task.outputs.doNotCacheIf: https://docs.gradle.org/current/javadoc/org/gradle/api/tasks/TaskOutputs.html
        outputs.doNotCacheIf("a test run is run, not replayed: it starts processes and reads the machine") { true }
        // Suppress JDK CDS bootstrap-classpath warnings caused by test/coverage agents;
        // scope JDK 25 restricted-native-access strictly to modules that require it (opermand-server sets it in its own build file).
        jvmArgs("-Xshare:off")
        if (project.name == "opermand-migrate") {
            jvmArgs("--enable-native-access=ALL-UNNAMED")
        }
        // The sizes are the run's to state (see the top of this file); without a statement the JVM and Gradle defaults apply.
        testCpus?.let { jvmArgs("-XX:ActiveProcessorCount=$it") }
        testHeap?.let { maxHeapSize = it }
        testForks?.let { maxParallelForks = it.toInt() }
        // What the run stated, handed to the tests that check the JVM they run in; left out when not stated.
        testCpus?.let { systemProperty("portal.test.stated.cpus", it) }
        testHeap?.let { systemProperty("portal.test.stated.heap", it) }
        testForks?.let { systemProperty("portal.test.stated.forks", it) }
        // The abilities the run requires (see testRequire above); left out when not stated, and the tests that need an ability then skip without it.
        testRequire?.let { systemProperty("portal.test.require", it) }
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }

    tasks.named<Test>("test") {
        useJUnitPlatform {
            excludeTags("scale", "stress")
        }
    }

    if (name != "opermand-arch-checks") {
        val unitSourceSet = extensions.getByType<JavaPluginExtension>().sourceSets.named("test")
        tasks.register<Test>("scaleTest") {
            description = "Runs tests tagged @Tag(\"scale\") (excluded from default test)."
            group = "verification"
            testClassesDirs = unitSourceSet.get().output.classesDirs
            classpath = unitSourceSet.get().runtimeClasspath
            failOnNoDiscoveredTests = false
            useJUnitPlatform {
                includeTags("scale")
                if (excludedFsTags.isNotEmpty()) {
                    excludeTags(*excludedFsTags.toTypedArray())
                }
            }
        }
        tasks.register<Test>("stressTest") {
            description = "Runs tests tagged @Tag(\"stress\") (excluded from default test)."
            group = "verification"
            testClassesDirs = unitSourceSet.get().output.classesDirs
            classpath = unitSourceSet.get().runtimeClasspath
            failOnNoDiscoveredTests = false
            useJUnitPlatform {
                includeTags("stress")
                if (excludedFsTags.isNotEmpty()) {
                    excludeTags(*excludedFsTags.toTypedArray())
                }
            }
        }
    }

    tasks.named<JacocoReport>("jacocoTestReport") {
        dependsOn(tasks.named("test"))
        reports {
            xml.required.set(true)
            html.required.set(false)
        }
    }

    if (name != "opermand-arch-checks") {
        extensions.configure<org.sonarqube.gradle.SonarExtension> {
            properties {
                property(
                    "sonar.coverage.jacoco.xmlReportPaths",
                    rootProject.layout.buildDirectory.file("reports/jacoco/root/jacocoRootReport.xml").get().asFile.absolutePath
                )
            }
        }
    }
}

val jacocoRootReport = tasks.register<JacocoReport>("jacocoRootReport") {
    description = "Aggregates JaCoCo coverage across all modules from every executed test task."
    group = "verification"
    val javaSubprojects = subprojects.filter { it.name != "opermand-arch-checks" }
    dependsOn(javaSubprojects.map { it.tasks.named("classes") })
    mustRunAfter(subprojects.map { it.tasks.withType<Test>() })
    additionalSourceDirs.from(javaSubprojects.map { it.extensions.getByType<JavaPluginExtension>().sourceSets.named("main").map { ss -> ss.allSource.srcDirs } })
    sourceDirectories.from(javaSubprojects.map { it.extensions.getByType<JavaPluginExtension>().sourceSets.named("main").map { ss -> ss.allSource.srcDirs } })
    classDirectories.from(javaSubprojects.map { it.extensions.getByType<JavaPluginExtension>().sourceSets.named("main").map { ss -> ss.output.classesDirs } })
    executionData.from(subprojects.map { sp -> sp.fileTree(sp.layout.buildDirectory.dir("jacoco")) { include("*.exec") } })
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/root/jacocoRootReport.xml"))
        html.required.set(false)
    }
}

tasks.named("sonar") {
    dependsOn(subprojects.map { it.tasks.named("classes") })
    dependsOn(subprojects.map { it.tasks.named("testClasses") })
    mustRunAfter(jacocoRootReport)
}
