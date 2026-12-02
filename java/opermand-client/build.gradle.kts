// The PC client: hook entry per host, autostart registration, staged UUID upload, completion inbox & CLI.
// Depends only on opermand-domain; never depends on server modules (rule A-DIR).
plugins {
    id("org.springframework.boot")
}

dependencies {
    api(project(":opermand-domain"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-json")
    runtimeOnly("com.h2database:h2")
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
