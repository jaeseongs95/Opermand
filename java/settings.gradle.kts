pluginManagement {
    // The one place that states the Spring Boot version (gradle.properties: springBootVersion); build.gradle.kts reads the same property for the BOM.
    // gradle.properties values are extra properties of the settings object ('val x: T by settings' is deprecated since Gradle 9.6, removal in 10).
    val springBootVersion = settings.extra["springBootVersion"] as String
    plugins {
        id("org.springframework.boot") version springBootVersion
    }
}

gradle.beforeProject {
    buildscript.configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.apache.commons" && requested.name == "commons-lang3") {
                useVersion("3.20.0")
                because("Require non-vulnerable commons-lang3 in build and plugin classpaths")
            }
            if (requested.group == "org.bouncycastle" && requested.name == "bcprov-jdk18on") {
                useVersion("1.86")
                because("Require non-vulnerable BouncyCastle provider in build and plugin classpaths")
            }
        }
    }
}

rootProject.name = "opermand"

// Module order is the dependency order: domain <- app <- (store, ssh, desktop, web) <- server;
// client needs only domain; migrate needs only store and domain.
include(
    "opermand-domain", "opermand-app", "opermand-store", "opermand-ssh", "opermand-desktop", "opermand-web",
    "opermand-server", "opermand-client", "opermand-migrate", "opermand-arch-checks",
)
