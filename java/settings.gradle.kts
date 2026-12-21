pluginManagement {
    includeBuild("build-logic")
    // The one place that states the BOM versions (gradle/bom-versions.properties); build files read the same properties for BOM imports.
    val bomVersions = java.util.Properties().apply {
        settings.settingsDir.resolve("gradle/bom-versions.properties").bufferedReader(Charsets.UTF_8).use { load(it) }
    }
    val springBootVersion = requireNotNull(bomVersions.getProperty("springBootVersion")?.trim()?.takeIf { it.isNotEmpty() }) {
        "Missing springBootVersion in gradle/bom-versions.properties"
    }
    plugins {
        id("org.springframework.boot") version springBootVersion
    }
}

val bomVersions = java.util.Properties().apply {
    settingsDir.resolve("gradle/bom-versions.properties").bufferedReader(Charsets.UTF_8).use { load(it) }
}
val bomSpringBootVersion = requireNotNull(bomVersions.getProperty("springBootVersion")?.trim()?.takeIf { it.isNotEmpty() }) {
    "Missing springBootVersion in gradle/bom-versions.properties"
}
val bomSpringAiVersion = requireNotNull(bomVersions.getProperty("springAiVersion")?.trim()?.takeIf { it.isNotEmpty() }) {
    "Missing springAiVersion in gradle/bom-versions.properties"
}

gradle.beforeProject {
    project.extensions.extraProperties.set("springBootVersion", bomSpringBootVersion)
    project.extensions.extraProperties.set("springAiVersion", bomSpringAiVersion)
    buildscript.configurations.configureEach {
        resolutionStrategy.eachDependency {
            if (requested.group == "org.apache.commons" && requested.name == "commons-lang3") {
                useVersion("3.20.0")
                because("Require non-vulnerable commons-lang3 in build and plugin classpaths")
            }
            if (requested.group == "org.bouncycastle" && requested.name == "bcprov-jdk18on") {
                useVersion("1.87")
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
