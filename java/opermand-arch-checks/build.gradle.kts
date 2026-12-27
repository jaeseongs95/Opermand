// The machine checks of the design rules. Test sources only: nothing depends on this module and it ships
// nothing. It is its own module because the checks read every product module's compiled classes, sources and build files.
// Run one check class alone: ./gradlew :opermand-arch-checks:test --tests '*ArchitectureRulesTest'
plugins {
    id("opermand.java-conventions")
}

val productModules = listOf(
    "opermand-app",
    "opermand-client",
    "opermand-desktop",
    "opermand-domain",
    "opermand-migrate",
    "opermand-server",
    "opermand-ssh",
    "opermand-store",
    "opermand-web",
)

// The one source of the MINA SSHD version is opermand-ssh/build.gradle.kts. The A-MINA fixture imports a MINA class, so this module needs the same artifact on its test
// classpath; the version is read from that file (tracked as a build input) so the two can never differ, and the build fails if the line cannot be found.
val sshdCoreVersion: String = Regex("""org\.apache\.sshd:sshd-core:([\w.\-]+)""")
    .find(providers.fileContents(rootProject.layout.projectDirectory.file("opermand-ssh/build.gradle.kts")).asText.get())
    ?.groupValues?.get(1)
    ?: error("opermand-ssh/build.gradle.kts has no org.apache.sshd:sshd-core:<version> line to take the MINA SSHD version from")

val vernacularVersion: String = Regex("""io\.xpipe:vernacular:([\w.\-]+)""")
    .find(providers.fileContents(rootProject.layout.projectDirectory.file("opermand-desktop/build.gradle.kts")).asText.get())
    ?.groupValues?.get(1)
    ?: error("opermand-desktop/build.gradle.kts has no io.xpipe:vernacular:<version> line to take the Vernacular version from")

val springAiVersion = property("springAiVersion")

dependencies {
    // Bytecode rules. Not in the Spring Boot BOM (spring-boot-dependencies-4.1.4.pom has no com.tngtech entry), so the version is pinned here: 1.5.1 is the
    // newest release on Maven Central (maven-metadata.xml, 2026-11-12) and lists Java 25 class files as supported since 1.4.1 (ArchUnit release notes, 1.4.1).
    testImplementation("com.tngtech.archunit:archunit:1.5.1")
    // The rule fixtures are classes that break a rule on purpose; they need the types the rules name (@Value, the two Jackson generations).
    testImplementation("org.springframework:spring-beans")
    testImplementation("org.springframework:spring-jdbc")
    testImplementation("org.springframework:spring-webmvc")
    testImplementation("jakarta.servlet:jakarta.servlet-api")
    testImplementation("tools.jackson.core:jackson-databind")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    testImplementation("org.slf4j:slf4j-api")
    // The stage 3 fixtures: the retry and concurrency-limit types of A-NO-RETRY-EXEC (spring-context, spring-core) and a MINA class for A-MINA.
    testImplementation("org.springframework:spring-context")
    testImplementation("org.springframework:spring-core")
    testImplementation("org.apache.sshd:sshd-core:$sshdCoreVersion")
    testImplementation("io.xpipe:vernacular:$vernacularVersion")
    testImplementation(platform("org.springframework.ai:spring-ai-bom:$springAiVersion"))
    testImplementation("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")
}

tasks.named<Test>("test") {
    val nonMainSourceSets = listOf("test", "testFixtures", "uiPlaywright", "realOpenSsh", "externalDbmsTest")
    // Compiled classes of the product modules (main and non-main source sets) are read by ArchUnit; sources and build files are read as text.
    productModules.forEach { mod ->
        dependsOn(":$mod:classes")
        dependsOn(":$mod:testClasses")
    }
    dependsOn(
        ":opermand-domain:testFixturesClasses",
        ":opermand-ssh:testFixturesClasses",
        ":opermand-ssh:realOpenSshClasses",
        ":opermand-server:uiPlaywrightClasses",
        ":opermand-store:externalDbmsTestClasses"
    )
    inputs.files(fileTree(rootDir) {
        include(
            "opermand-*/src/main/**",
            "opermand-*/src/test/**",
            "opermand-*/src/testFixtures/**",
            "opermand-*/src/uiPlaywright/**",
            "opermand-*/src/realOpenSsh/**",
            "opermand-*/src/externalDbmsTest/**",
            "opermand-*/build.gradle.kts",
            "build-logic/*.gradle.kts",
            "build-logic/src/main/**",
            "build.gradle.kts",
            "settings.gradle.kts"
        )
        exclude("opermand-arch-checks/**", "**/build/**")
    }).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("portal.arch.root", rootDir.absolutePath)
    systemProperty("portal.arch.modules", productModules.joinToString(","))
    systemProperty(
        "portal.arch.classes",
        (productModules.map { rootDir.resolve("$it/build/classes/java/main").absolutePath }
            + rootDir.resolve("build-logic/build/classes/java/main").absolutePath)
            .joinToString(",")
    )
    systemProperty(
        "portal.arch.nonMainClasses",
        productModules.flatMap { mod ->
            nonMainSourceSets.map { ss -> rootDir.resolve("$mod/build/classes/java/$ss").absolutePath }
        }.joinToString(",")
    )
}
