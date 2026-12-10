// Web adapter: the MCP server (Spring AI, Streamable HTTP), the admin MVC API, the MCP Apps card resources. spring-security, the device tokens and the
// static admin UI arrive with the web module's own step (plan step 4); a security starter on the classpath now would lock /mcp behind a generated password
// before any authentication design exists.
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

val jsTest = tasks.register<Exec>("jsTest") {
    group = "verification"
    description = "Runs Admin UI JavaScript unit tests (including oauth-view.test.mjs) via node --test."
    workingDir = projectDir
    inputs.files(fileTree("src/main/resources/static/assets") { include("*.js") })
    inputs.files(fileTree("src/test/js") { include("*.mjs") })
    outputs.upToDateWhen { false }
    val testFiles = fileTree("src/test/js") { include("*.mjs") }.files.sortedBy { it.name }
    doFirst {
        val nodeCheck = ProcessBuilder("node", "-v").redirectErrorStream(true).start()
        val versionOut = nodeCheck.inputStream.bufferedReader().readText().trim()
        val major = Regex("^v(\\d+)").find(versionOut)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val selected = if (major >= 20) {
            testFiles
        } else {
            // card-html.test.mjs uses import.meta.dirname (Node 20.11+); run all other ESM tests including oauth-view.test.mjs.
            testFiles.filter { it.name != "card-html.test.mjs" }
        }
        commandLine(listOf("node", "--test") + selected.map { it.absolutePath })
    }
}

tasks.named("check") {
    dependsOn(jsTest)
}
