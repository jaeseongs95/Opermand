// Assembly: the executable jar. Two web servers (MCP 39124, admin 39125) run as two child contexts of one parent context.
plugins {
    id("opermand.product-module")
    id("org.springframework.boot")
}

val springAiVersion = property("springAiVersion")

dependencies {
    implementation(project(":opermand-domain"))
    implementation(project(":opermand-app"))
    implementation(project(":opermand-store"))
    implementation(project(":opermand-ssh"))
    implementation(project(":opermand-desktop"))
    implementation(project(":opermand-web"))
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation(platform("org.springframework.ai:spring-ai-bom:$springAiVersion"))
    // No mock is used (Principles 7.1); see opermand-web/build.gradle.kts for the Mockito self-attach warning this avoids.
    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        exclude(group = "org.mockito")
    }
    // The use case tests (package server.usecase: dispatcher, intake, operations, read commands, recovery) run the real use cases of opermand-app on the real storage adapters of
    // opermand-store over the embedded H2 database, not on a fake store; they live here because this is the module that sees both (rule A-DIR keeps opermand-app from depending
    // on opermand-store, tests included). @DataJdbcTest is in the test module org.springframework.boot.data.jdbc.test.autoconfigure (as in opermand-store); the version is the BOM's.
    testImplementation("org.springframework.boot:spring-boot-data-jdbc-test")
    // The assembly tests (package server.assembly) run the whole product against the embedded SSH server of opermand-ssh (EmbeddedSshServer, ScriptedCommand), the test
    // fixtures of that project, used as they are and not copied (a copy of a 400 line server would drift). The fixtures bring MINA as their API. No class of this module's
    // tests imports MINA itself (rule A-MINA); the EdDSA provider comes with opermand-ssh at run time.
    testImplementation(testFixtures(project(":opermand-ssh")))
}

val javaSourceSets = extensions.getByType<SourceSetContainer>()
val uiPlaywrightSourceSet = javaSourceSets.create("uiPlaywright") {
    compileClasspath += javaSourceSets.getByName("main").output
    runtimeClasspath += javaSourceSets.getByName("main").output
}

configurations.named("uiPlaywrightImplementation") { extendsFrom(configurations.getByName("testImplementation")) }
configurations.named("uiPlaywrightRuntimeOnly") { extendsFrom(configurations.getByName("testRuntimeOnly")) }

dependencies {
    "uiPlaywrightImplementation"("com.microsoft.playwright:playwright:1.65.1")
}

val playwrightBrowsersDir: String? = System.getenv("PLAYWRIGHT_BROWSERS_PATH")?.takeIf { it.isNotBlank() }
    ?: listOfNotNull(
        System.getenv("LOCALAPPDATA")?.let { "$it/ms-playwright" },
        System.getenv("HOME")?.let { "$it/.cache/ms-playwright" },
        System.getenv("USERPROFILE")?.let { "$it/AppData/Local/ms-playwright" }
    ).map { file(it) }.firstOrNull { it.isDirectory }?.absolutePath

val uiPlaywrightTest = tasks.register<Test>("uiPlaywrightTest") {
    description = "Runs real headless Chromium Playwright UI tests against an embedded TLS reverse proxy; not part of check."
    group = "verification"
    testClassesDirs = uiPlaywrightSourceSet.output.classesDirs
    classpath = uiPlaywrightSourceSet.runtimeClasspath
    maxParallelForks = 1
    failOnNoDiscoveredTests = true
    doNotTrackState("Real browser UI verification depends on local Chromium runtime")
    playwrightBrowsersDir?.let {
        systemProperty("portal.test.playwright.browsers", it)
        environment("PLAYWRIGHT_BROWSERS_PATH", it)
        environment("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")
    }
    providers.gradleProperty("portal.test.playwright.executable").orNull?.let {
        systemProperty("portal.test.playwright.executable", it)
    }
    providers.gradleProperty("portal.test.ui.screenshotDir").orNull?.let {
        systemProperty("portal.test.ui.screenshotDir", it)
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "opermand-server.jar"
    manifest {
        attributes(
            "Implementation-Version" to project.version,
            "Enable-Native-Access" to "ALL-UNNAMED"
        )
    }
}

extensions.configure<org.sonarqube.gradle.SonarExtension> {
    properties {
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.projectDirectory.file("../build/reports/jacoco/root/jacocoRootReport.xml").asFile.absolutePath
        )
    }
}