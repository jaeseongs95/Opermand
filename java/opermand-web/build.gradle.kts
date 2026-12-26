// Web adapter: the MCP server (Spring AI, Streamable HTTP), the admin MVC API, Spring Security/OAuth 2.1, and the MCP Apps card resources.
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

plugins {
    id("opermand.product-module")
}

val springAiVersion = property("springAiVersion")

dependencies {
    api(project(":opermand-app"))
    implementation(platform("org.springframework.ai:spring-ai-bom:$springAiVersion"))
    api("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("org.springframework.boot:spring-boot-starter-validation")
    api("org.springframework.boot:spring-boot-starter-security")
    api("org.springframework.boot:spring-boot-starter-oauth2-client")
    // No mock is used (Principles 7.1: real paths only). Mockito on the classpath makes Boot's test listeners self-attach its inline agent, which prints
    // "Mockito is currently self-attaching" and the JVM's "Sharing is only supported for boot loader classes" warning; without the library there is no attach.
    testImplementation("org.springframework.boot:spring-boot-starter-test") {
        exclude(group = "org.mockito")
    }
}

tasks.register<JavaExec>("inspectMcpToolDescription") {
    group = "verification"
    description = "Inspects a single MCP tool's description, input schema, and recursive DTO contract tree (-Ptool=<name>)."
    val toolNameProvider = providers.gradleProperty("tool")
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("io.github.jaeseongs95.opermand.web.mcp.McpToolDescriptionInspector")
    workingDir = projectDir
    doFirst {
        val toolName = toolNameProvider.orNull?.trim().orEmpty()
        if (toolName.isEmpty()) {
            throw GradleException("Specify a single MCP tool via -Ptool=<name> (for example: :opermand-web:inspectMcpToolDescription -Ptool=submit).")
        }
        args("--tool=$toolName")
    }
}

val jsLcovFile = rootProject.layout.buildDirectory.file("reports/js/lcov.info").get().asFile
val webProjectDir = projectDir

extensions.configure<org.sonarqube.gradle.SonarExtension> {
    properties {
        property("sonar.javascript.lcov.reportPaths", jsLcovFile.absolutePath)
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.projectDirectory.file("../build/reports/jacoco/root/jacocoRootReport.xml").asFile.absolutePath
        )
    }
}

val cardAppFile = layout.projectDirectory.file("src/main/js/card-app.mjs").asFile
tasks.named<ProcessResources>("processResources") {
    inputs.file(cardAppFile)
    doLast {
        val cardHtmlOut = destinationDir.resolve("mcp/card.html")
        if (!cardHtmlOut.isFile) {
            throw GradleException("Missing processed resource mcp/card.html")
        }
        fun readUtf8Strict(file: File): String =
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(file.readBytes()))
                .toString()
        val moduleSource = readUtf8Strict(cardAppFile).replace("\r\n", "\n")
        if (Regex("</script", RegexOption.IGNORE_CASE).containsMatchIn(moduleSource)) {
            throw GradleException("src/main/js/card-app.mjs must not contain a closing script tag sequence")
        }
        val marker = "export function initCard("
        if (!moduleSource.startsWith(marker)) {
            throw GradleException("src/main/js/card-app.mjs must start with '$marker'")
        }
        val body = "function initCard(" + moduleSource.removePrefix(marker).trimEnd()
        val inlineScript = "(() => {\n$body\ninitCard(globalThis);\n})();"
        val html = readUtf8Strict(cardHtmlOut).replace("\r\n", "\n")
        val openTag = "<script>"
        val closeTag = "</script>"
        val openIdx = html.indexOf(openTag)
        val closeIdx = if (openIdx >= 0) html.indexOf(closeTag, openIdx + openTag.length) else -1
        if (openIdx < 0 || closeIdx < 0) {
            throw GradleException("mcp/card.html must contain a <script>...</script> block")
        }
        val updated = html.substring(0, openIdx + openTag.length) + "\n" + inlineScript + "\n  " + html.substring(closeIdx)
        cardHtmlOut.writeText(updated, Charsets.UTF_8)
    }
}

val jsTest = tasks.register<Exec>("jsTest") {
    group = "verification"
    description = "Runs Admin UI JavaScript unit tests (including oauth-view.test.mjs) via node --test and emits LCOV on Node 20+."
    workingDir = webProjectDir
    val jsConcurrency = providers.gradleProperty("portal.test.cpus").orNull ?: "2"
    inputs.files(fileTree("src/main/resources/static/assets") { include("*.js") })
    inputs.file("src/main/resources/static/app.js")
    inputs.file("src/main/resources/static/index.html")
    inputs.file("src/main/resources/static/assets/styles.css")
    inputs.files(fileTree("src/main/js") { include("*.mjs") })
    inputs.file("src/main/resources/mcp/card.html")
    inputs.files(fileTree("src/test/js") { include("*.mjs") })
    inputs.files(fileTree("src/test/js/helpers") { include("*.mjs") })
    outputs.file(jsLcovFile)
    val testFiles = fileTree("src/test/js") { include("*.mjs") }.files.sortedBy { it.name }
    doFirst {
        val nodeCheck = ProcessBuilder("node", "-v").redirectErrorStream(true).start()
        val outBuf = ByteArrayOutputStream(64)
        val drainer = Thread({
            try {
                nodeCheck.inputStream.use { stream ->
                    val chunk = ByteArray(256)
                    var total = 0
                    while (true) {
                        val n = stream.read(chunk)
                        if (n < 0) break
                        val keep = minOf(n, 1024 - total)
                        if (keep > 0) {
                            outBuf.write(chunk, 0, keep)
                            total += keep
                        }
                    }
                }
            } catch (_: IOException) {
                // Process termination closes the stream while draining.
            }
        }, "node-version-drain").apply {
            isDaemon = true
            start()
        }
        val finished = nodeCheck.waitFor(10, TimeUnit.SECONDS)
        if (!finished) {
            nodeCheck.destroyForcibly()
            drainer.interrupt()
            drainer.join(1000)
            throw GradleException("Timed out checking Node.js version via 'node -v'")
        }
        drainer.join(1000)
        val versionOut = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(outBuf.toByteArray()))
                .toString()
                .trim()
        } catch (ex: CharacterCodingException) {
            throw GradleException("Invalid UTF-8 output from 'node -v'", ex)
        }
        val exitCode = nodeCheck.exitValue()
        if (exitCode != 0) {
            throw GradleException("Failed to check Node.js version via 'node -v' (exit=$exitCode): $versionOut")
        }
        val major = Regex("^v(\\d+)").find(versionOut)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (major >= 20) {
            jsLcovFile.parentFile.mkdirs()
            commandLine(
                listOf(
                    "node",
                    "--test",
                    "--test-concurrency=$jsConcurrency",
                    "--experimental-test-coverage",
                    "--test-reporter=spec",
                    "--test-reporter-destination=stdout",
                    "--test-reporter=lcov",
                    "--test-reporter-destination=${jsLcovFile.absolutePath}"
                ) + testFiles.map { it.absolutePath }
            )
        } else {
            commandLine(listOf("node", "--test", "--test-concurrency=$jsConcurrency") + testFiles.map { it.absolutePath })
        }
    }
    doLast {
        if (jsLcovFile.isFile) {
            val normalized = jsLcovFile.readLines(Charsets.UTF_8).joinToString("\n", postfix = "\n") { line ->
                if (line.startsWith("SF:")) {
                    val raw = line.removePrefix("SF:").trim()
                    val f = File(raw)
                    val resolved = (if (f.isAbsolute) f else webProjectDir.resolve(raw)).canonicalFile.absolutePath
                    "SF:$resolved"
                } else {
                    line
                }
            }
            jsLcovFile.writeText(normalized, Charsets.UTF_8)
        }
    }
}

tasks.named("check") {
    dependsOn(jsTest)
}
