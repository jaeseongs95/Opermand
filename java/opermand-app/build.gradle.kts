// Use cases: @Service and @Transactional classes, the port interfaces the adapters implement, the Clock / SecureRandom / digest beans, the events published
// after commit, the scheduled work. It knows no MCP, no HTTP, no SSH library and no operating system.
plugins {
    id("opermand.product-module")
}

dependencies {
    api(project(":opermand-domain"))
    api("org.springframework:spring-context")
    api("org.springframework:spring-tx")
    // Jackson 3 JsonMapper bean is injected into CommandOutputWriter and OpenOutput (Principles 2.2 categories 1 and 2). Jackson 3 is the
    // tools.jackson.core group; the version is the Boot BOM's.
    api("tools.jackson.core:jackson-databind")

    // ApplicationContextRunner (S2-AP-01, S2-AP-02) is Spring Boot's test class org.springframework.boot.test.context.runner.ApplicationContextRunner;
    // spring-boot-starter-test brings it with spring-boot-test (https://docs.spring.io/spring-boot/reference/testing/test-scope-dependencies.html).
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // testImplementation, not testRuntimeOnly: DownloadServiceFailureTest attaches a logback ListAppender (the same reason as in opermand-ssh), so the logback classes are on the
    // test compile class path; the version is the Boot BOM's.
    testImplementation("ch.qos.logback:logback-classic")

    // The use cases log through SLF4J like opermand-store and opermand-ssh (Principles 6); the version is the Boot BOM's. It is not an api dependency: no type of this module
    // exposes a Logger.
    implementation("org.slf4j:slf4j-api")
}

extensions.configure<org.sonarqube.gradle.SonarExtension> {
    properties {
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.projectDirectory.file("../build/reports/jacoco/root/jacocoRootReport.xml").asFile.absolutePath
        )
    }
}