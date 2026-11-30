// The PC client: hook entry per host, autostart registration, staged UUID upload, completion state checks.
// Depends only on opermand-domain; never depends on server modules (rule A-DIR).
dependencies {
    api(project(":opermand-domain"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-json")
    runtimeOnly("com.h2database:h2")
}
