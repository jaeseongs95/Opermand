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
        register("licenseCollector") {
            id = "opermand.license-collector"
            implementationClass = "io.github.jaeseongs95.opermand.buildlogic.LicenseCollectorPlugin"
        }
        register("javaConventions") {
            id = "opermand.java-conventions"
            implementationClass = "io.github.jaeseongs95.opermand.buildlogic.OpermandJavaConventionsPlugin"
        }
        register("productModule") {
            id = "opermand.product-module"
            implementationClass = "io.github.jaeseongs95.opermand.buildlogic.OpermandProductModulePlugin"
        }
    }
}
