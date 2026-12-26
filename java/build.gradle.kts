// Root build of the Java product. Shared Java, dependency alignment, test isolation, and license
// collection live in build-logic convention plugins applied by each subproject.

import io.github.jaeseongs95.opermand.buildlogic.OpermandProductModulePlugin
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.testing.jacoco.tasks.JacocoReport

buildscript {
    configurations.configureEach {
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

plugins {
    jacoco
    id("org.sonarqube") version "7.5.0.8588"
    id("opermand.license-check")
}

group = "io.github.jaeseongs95.opermand"

val jacocoRootXml = layout.buildDirectory.file("reports/jacoco/root/jacocoRootReport.xml").get().asFile.absolutePath

sonar {
    properties {
        property("sonar.projectKey", "opermand")
        property("sonar.projectName", "Opermand")
        property("sonar.sourceEncoding", "UTF-8")
        property("sonar.verbose", "false")
        property("sonar.log.level", "INFO")
        property(
            "sonar.javascript.lcov.reportPaths",
            layout.buildDirectory.file("reports/js/lcov.info").get().asFile.absolutePath
        )
        property("sonar.coverage.jacoco.xmlReportPaths", jacocoRootXml)
    }
}

val productModules = listOf(
    ":opermand-domain",
    ":opermand-app",
    ":opermand-store",
    ":opermand-ssh",
    ":opermand-desktop",
    ":opermand-web",
    ":opermand-server",
    ":opermand-client",
    ":opermand-migrate",
)
val allModules = productModules + ":opermand-arch-checks"

val jacocoSources = configurations.create("jacocoSources") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(OpermandProductModulePlugin.JACOCO_SOURCES_USAGE))
    }
}

val jacocoClasses = configurations.create("jacocoClasses") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(OpermandProductModulePlugin.JACOCO_USAGE))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.CLASSES))
    }
}

dependencies {
    allModules.forEach { mod ->
        "licenseReports"(project(mod))
    }
    productModules.forEach { mod ->
        jacocoSources(project(mod))
        jacocoClasses(project(mod))
    }
}

val jacocoRootReport = tasks.register<JacocoReport>("jacocoRootReport") {
    description = "Aggregates JaCoCo coverage across all modules from every executed test task."
    group = "verification"
    dependsOn(jacocoClasses)
    mustRunAfter(
        productModules.map { "$it:test" } + listOf(
            ":opermand-store:zoneTest",
            ":opermand-store:externalDbmsTest",
            ":opermand-ssh:realOpenSshTest",
            ":opermand-server:uiPlaywrightTest",
        )
    )
    additionalSourceDirs.from(jacocoSources)
    sourceDirectories.from(jacocoSources)
    classDirectories.from(jacocoClasses)
    executionData.from(
        productModules.map { mod ->
            fileTree(layout.projectDirectory.dir("${mod.removePrefix(":")}/build/jacoco")) {
                include("*.exec")
            }
        }
    )
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/root/jacocoRootReport.xml"))
        html.required.set(false)
    }
}

tasks.named("sonar") {
    dependsOn(allModules.map { "$it:classes" })
    dependsOn(allModules.map { "$it:testClasses" })
    mustRunAfter(jacocoRootReport)
}
