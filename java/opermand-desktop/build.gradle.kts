// Desktop adapter: RFB protocol and PNG frames (javax.imageio), managed Linux X11 sessions, RDP input wire. The classes that start xfreerdp3 and Xvnc are the
// only ones the process rule (ArchitectureRulesTest, rule A-PROCESS) will list; Java has no replacement for them.
dependencies {
    api(project(":opermand-app"))
    // Approved RFB (VNC) client library (stage 4 design C.1, D.1; MIT license).
    implementation("io.xpipe:vernacular:1.21")
    implementation("org.slf4j:slf4j-api")

    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        exclude(group = "org.mockito")
    }
    testImplementation("ch.qos.logback:logback-classic")
}
