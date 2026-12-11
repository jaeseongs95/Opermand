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

private val MIT_ZERO_REGEX = Regex("\\bmit-0\\b|mit no attribution")
private val MIT_WORD_REGEX = Regex("\\bmit\\b")
private val MIT_URL_REGEX = Regex("(?:opensource|spdx)\\.org/licenses/mit(?:\\.html)?(?:[?#\\s]|$)")

fun normalizeLicense(raw: PomLicense): String? {
    val combined = "${raw.name} ${raw.url}".lowercase()
    return when {
        combined.contains("apache") && combined.contains("2.0") -> "Apache-2.0"
        combined.contains("apache-2.0") -> "Apache-2.0"
        MIT_ZERO_REGEX.containsMatchIn(combined) || combined.contains("spdx.org/licenses/mit-0") -> "MIT-0"
        MIT_WORD_REGEX.containsMatchIn(combined) || MIT_URL_REGEX.containsMatchIn(combined) -> "MIT"
        combined.contains("bouncy castle") -> "MIT"
        combined.contains("isc license") || combined.contains("opensource.org/licenses/isc") -> "ISC"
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
        combined.contains("classpath exception") && combined.contains("general public license") -> "GPL-2.0-with-classpath-exception"
        combined.contains("gpl") && combined.contains("classpath") -> "GPL-2.0-with-classpath-exception"
        combined.contains("common development and distribution") || combined.contains("cddl") -> "CDDL-1.0"
        combined.contains("mozilla public license") && combined.contains("2.0") -> "MPL-2.0"
        combined.contains("mpl-2.0") || combined.contains("mpl 2.0") || combined.contains("mpl/2.0") -> "MPL-2.0"
        else -> null
    }
}

val allowedLicenses = setOf(
    "Apache-2.0",
    "MIT",
    "MIT-0",
    "ISC",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "LGPL-2.1",
    "LGPL-3.0",
    "MPL-2.0",
    "GPL-2.0-with-classpath-exception"
)

fun isArtifactLicenseCompatible(licenses: List<PomLicense>): Boolean =
    licenses.mapNotNull(::normalizeLicense).any { it in allowedLicenses }

fun verifyLicensePolicyRules() {
    check("EPL-1.0" !in allowedLicenses && "EPL-2.0" !in allowedLicenses && "CDDL-1.0" !in allowedLicenses) {
        "AGPL-3.0-incompatible licenses must not be globally allowlisted"
    }
    check(normalizeLicense(PomLicense("MIT-0", "https://spdx.org/licenses/MIT-0.html")) == "MIT-0") {
        "MIT-0 must normalize distinctly from MIT"
    }
    val rejectedSamples = listOf(
        listOf(PomLicense("Eclipse Public License 1.0", "https://www.eclipse.org/legal/epl-v10.html")),
        listOf(PomLicense("Eclipse Public License v. 2.0", "https://www.eclipse.org/legal/epl-2.0")),
        listOf(PomLicense("COMMON DEVELOPMENT AND DISTRIBUTION LICENSE (CDDL) Version 1.0", "https://oss.oracle.com/licenses/CDDL")),
        listOf(PomLicense("Limited Proprietary License", "https://example.invalid/limited")),
        listOf(PomLicense("Permitted Distribution Terms", "https://example.invalid/permitted")),
        listOf(PomLicense("Submitted Contributor Agreement", "https://example.invalid/submitted")),
        listOf(PomLicense("All Rights Reserved", "https://example.invalid/proprietary"))
    )
    rejectedSamples.forEach { sample ->
        check(!isArtifactLicenseCompatible(sample)) {
            "Expected license sample to be rejected: $sample"
        }
    }
    val acceptedSamples = listOf(
        listOf(PomLicense("The MIT License (MIT)", "https://opensource.org/licenses/MIT")),
        listOf(
            PomLicense("Eclipse Public License - v 1.0", "https://www.eclipse.org/legal/epl-v10.html"),
            PomLicense("GNU Lesser General Public License", "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html")
        ),
        listOf(
            PomLicense("EPL 2.0", "http://www.eclipse.org/legal/epl-2.0"),
            PomLicense("GPL2 w/ CPE", "https://www.gnu.org/software/classpath/license.html")
        ),
        listOf(
            PomLicense("MPL 2.0", "https://www.mozilla.org/en-US/MPL/2.0/"),
            PomLicense("EPL 1.0", "https://opensource.org/licenses/eclipse-1.0.php")
        )
    )
    acceptedSamples.forEach { sample ->
        check(isArtifactLicenseCompatible(sample)) {
            "Expected dual-licensed/compatible sample to be accepted: $sample"
        }
    }
}

val checkDependencyLicenses = tasks.register("checkDependencyLicenses") {
    group = "verification"
    description = "Verifies all runtime classpath dependencies declare an allowlisted AGPL-3.0-compatible license."
    doLast {
        verifyLicensePolicyRules()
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
                        if (!isArtifactLicenseCompatible(licenses)) {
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
