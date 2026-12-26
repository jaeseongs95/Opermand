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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "opermand"

// Module order is the dependency order: domain <- app <- (store, ssh, desktop, web) <- server;
// client needs only domain; migrate needs only store and domain.
include(
    "opermand-domain", "opermand-app", "opermand-store", "opermand-ssh", "opermand-desktop", "opermand-web",
    "opermand-server", "opermand-client", "opermand-migrate", "opermand-arch-checks",
)
