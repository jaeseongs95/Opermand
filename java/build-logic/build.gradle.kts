plugins {
    `java-gradle-plugin`
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

gradlePlugin {
    plugins {
        register("licenseCheck") {
            id = "opermand.license-check"
            implementationClass = "io.github.jaeseongs95.opermand.buildlogic.LicenseCheckPlugin"
        }
    }
}
