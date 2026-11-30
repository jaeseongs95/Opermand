import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.w3c.dom.Element

data class PomLicense(val name: String, val url: String)

fun secureDocumentBuilder() = DocumentBuilderFactory.newInstance().apply {
    setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    setFeature("http://xml.org/sax/features/external-general-entities", false)
    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    isXIncludeAware = false
    isExpandEntityReferences = false
}.newDocumentBuilder()

fun childText(parent: Element, tagName: String): String {
    val children = parent.childNodes
    for (i in 0 until children.length) {
        val node = children.item(i)
        if (node is Element && node.tagName == tagName) {
            return node.textContent.trim()
        }
    }
    return ""
}

fun childElement(parent: Element, tagName: String): Element? {
    val children = parent.childNodes
    for (i in 0 until children.length) {
        val node = children.item(i)
        if (node is Element && node.tagName == tagName) {
            return node
        }
    }
    return null
}

fun resolvePomFile(projectRef: org.gradle.api.Project, group: String, name: String, version: String): File? {
    val query = projectRef.dependencies.createArtifactResolutionQuery()
        .forModule(group, name, version)
        .withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
        .execute()
    for (component in query.resolvedComponents) {
        for (artifact in component.getArtifacts(MavenPomArtifact::class.java)) {
            if (artifact is org.gradle.api.artifacts.result.ResolvedArtifactResult) {
                return artifact.file
            }
        }
    }
    return null
}

fun extractLicenses(
    projectRef: org.gradle.api.Project,
    group: String,
    name: String,
    version: String,
    depth: Int = 0
): List<PomLicense> {
    if (depth > 6) {
        return emptyList()
    }
    val pomFile = resolvePomFile(projectRef, group, name, version) ?: return emptyList()
    val doc = secureDocumentBuilder().parse(pomFile)
    val root = doc.documentElement
    val licensesEl = childElement(root, "licenses")
    if (licensesEl != null) {
        val list = mutableListOf<PomLicense>()
        val children = licensesEl.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node is Element && node.tagName == "license") {
                list += PomLicense(childText(node, "name"), childText(node, "url"))
            }
        }
        if (list.isNotEmpty()) {
            return list
        }
    }
    val parentEl = childElement(root, "parent") ?: return emptyList()
    val pGroup = childText(parentEl, "groupId")
    val pName = childText(parentEl, "artifactId")
    val pVersion = childText(parentEl, "version")
    if (pGroup.isEmpty() || pName.isEmpty() || pVersion.isEmpty()) {
        return emptyList()
    }
    return extractLicenses(projectRef, pGroup, pName, pVersion, depth + 1)
}

fun normalizeLicense(raw: PomLicense): String? {
    val combined = "${raw.name} ${raw.url}".lowercase()
    return when {
        combined.contains("apache") && combined.contains("2.0") -> "Apache-2.0"
        combined.contains("apache-2.0") -> "Apache-2.0"
        combined.contains("mit") || combined.contains("opensource.org/licenses/mit") -> "MIT"
        combined.contains("bouncy castle") -> "MIT"
        combined.contains("bsd") && combined.contains("3-clause") -> "BSD-3-Clause"
        combined.contains("3-clause bsd") -> "BSD-3-Clause"
        combined.contains("new bsd") || combined.contains("bsd-3-clause") -> "BSD-3-Clause"
        combined.contains("antlr.org/license.html") -> "BSD-3-Clause"
        combined.contains("bsd") && combined.contains("2-clause") -> "BSD-2-Clause"
        combined.contains("simplified bsd") || combined.contains("bsd-2-clause") -> "BSD-2-Clause"
        combined.contains("eclipse distribution license") && combined.contains("1.0") -> "BSD-3-Clause"
        combined.contains("edl") && combined.contains("1.0") -> "BSD-3-Clause"
        combined.contains("eclipse public license") && combined.contains("2.0") -> "EPL-2.0"
        combined.contains("epl-2.0") || combined.contains("epl 2.0") || combined.contains("epl-v20") || combined.contains("eclipse-2.0") -> "EPL-2.0"
        combined.contains("eclipse public license") && combined.contains("1.0") -> "EPL-1.0"
        combined.contains("epl-1.0") || combined.contains("epl 1.0") || combined.contains("epl-v10") || combined.contains("eclipse-1.0") -> "EPL-1.0"
        combined.contains("lesser general public") || combined.contains("lgpl") -> when {
            combined.contains("3") -> "LGPL-3.0"
            combined.contains("2.1") || combined.contains("2") -> "LGPL-2.1"
            else -> null
        }
        combined.contains("common development and distribution") || combined.contains("cddl") -> "CDDL-1.0"
        combined.contains("mozilla public license") && combined.contains("2.0") -> "MPL-2.0"
        combined.contains("mpl-2.0") || combined.contains("mpl 2.0") || combined.contains("mpl/2.0") -> "MPL-2.0"
        else -> null
    }
}

val allowedLicenses = setOf(
    "Apache-2.0",
    "MIT",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "EPL-1.0",
    "EPL-2.0",
    "LGPL-2.1",
    "LGPL-3.0",
    "CDDL-1.0",
    "MPL-2.0"
)

val checkDependencyLicenses = tasks.register("checkDependencyLicenses") {
    group = "verification"
    description = "Verifies all runtime classpath dependencies declare an allowlisted AGPL-3.0-compatible license."
    doLast {
        val inspected = linkedMapOf<String, List<PomLicense>>()
        val failures = mutableListOf<String>()

        subprojects.forEach { sp ->
            val runtimeCfg = sp.configurations.findByName("runtimeClasspath") ?: return@forEach
            runtimeCfg.resolvedConfiguration.lenientConfiguration.allModuleDependencies
            val artifacts = runtimeCfg.resolvedConfiguration.resolvedArtifacts
            artifacts.forEach { artifact ->
                val id = artifact.id.componentIdentifier
                if (id is ModuleComponentIdentifier) {
                    val coord = "${id.group}:${id.module}:${id.version}"
                    if (!inspected.containsKey(coord)) {
                        val licenses = extractLicenses(sp, id.group, id.module, id.version)
                        inspected[coord] = licenses
                        val normalized = licenses.mapNotNull(::normalizeLicense).filter { it in allowedLicenses }
                        if (normalized.isEmpty()) {
                            val rawDesc = if (licenses.isEmpty()) {
                                "NONE declared in POM"
                            } else {
                                licenses.joinToString("; ") { "${it.name} (${it.url})" }
                            }
                            failures += "$coord -> rejected license(s): $rawDesc"
                        }
                    }
                }
            }
        }

        logger.lifecycle("checkDependencyLicenses: verified ${inspected.size} external runtime artifacts.")
        if (failures.isNotEmpty()) {
            throw GradleException(
                "Disallowed or unknown dependency license(s) found:\n - " + failures.joinToString("\n - ")
            )
        }
    }
}

val rootCheckTask = tasks.findByName("check") ?: tasks.register("check").get()
rootCheckTask.dependsOn(checkDependencyLicenses)
