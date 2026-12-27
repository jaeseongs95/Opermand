// Desktop adapter: pure-Java RFB 3.8 client, PNG frames (javax.imageio), and remote managed Linux Xvnc sessions over SSH.
plugins {
    id("opermand.product-module")
}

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

extensions.configure<org.sonarqube.gradle.SonarExtension> {
    properties {
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.projectDirectory.file("../build/reports/jacoco/root/jacocoRootReport.xml").asFile.absolutePath
        )
    }
}