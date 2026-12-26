// The PC client: hook entry per host, autostart registration, staged UUID upload, completion inbox & CLI.
// Depends only on opermand-domain; never depends on server modules (rule A-DIR).
plugins {
    id("opermand.product-module")
    id("org.springframework.boot")
}

dependencies {
    api(project(":opermand-domain"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-json")
}

tasks.named<Jar>("jar") {
    enabled = true
}

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "opermand-client.jar"
    mainClass = "io.github.jaeseongs95.opermand.client.cli.ClientMain"
    manifest {
        attributes("Implementation-Version" to project.version)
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