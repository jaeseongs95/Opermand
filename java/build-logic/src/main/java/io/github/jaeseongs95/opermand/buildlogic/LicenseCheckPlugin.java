package io.github.jaeseongs95.opermand.buildlogic;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ResolveException;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.tasks.TaskProvider;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Registers {@code checkDependencyLicenses} on the root project to verify all runtime classpath
 * dependencies declare an allowlisted AGPL-3.0-compatible license.
 */
public final class LicenseCheckPlugin implements Plugin<Project> {

    private static final int MAX_PARENT_DEPTH = 6;
    private static final Pattern MIT_ZERO_REGEX = Pattern.compile("\\bmit-0\\b|mit no attribution");
    private static final Pattern MIT_WORD_REGEX = Pattern.compile("\\bmit\\b");
    private static final Pattern MIT_URL_REGEX = Pattern.compile("(?:opensource|spdx)\\.org/licenses/mit(?:\\.html)?(?:[?#\\s]|$)");

    static final Set<String> ALLOWED_LICENSES = Set.of(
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
    );

    record PomLicense(String name, String url) {
    }

    @Override
    public void apply(Project target) {
        TaskProvider<Task> checkTask = target.getTasks().register("checkDependencyLicenses", task -> {
            task.setGroup("verification");
            task.setDescription("Verifies all runtime classpath dependencies declare an allowlisted AGPL-3.0-compatible license.");
            task.doLast(_ -> runLicenseCheck(target));
        });
        TaskProvider<Task> rootCheckTask = target.getTasks().getNames().contains("check")
            ? target.getTasks().named("check")
            : target.getTasks().register("check");
        rootCheckTask.configure(check -> check.dependsOn(checkTask));
    }

    private static void runLicenseCheck(Project root) {
        verifyLicensePolicyRules();
        Map<String, List<PomLicense>> inspected = new LinkedHashMap<>();
        List<String> failures = new ArrayList<>();

        for (Project sub : root.getSubprojects()) {
            Configuration runtimeCfg = sub.getConfigurations().findByName("runtimeClasspath");
            if (runtimeCfg == null) {
                continue;
            }
            for (ResolvedArtifact artifact : runtimeCfg.getResolvedConfiguration().getResolvedArtifacts()) {
                ComponentIdentifier id = artifact.getId().getComponentIdentifier();
                if (id instanceof ModuleComponentIdentifier mci) {
                    String coord = mci.getGroup() + ":" + mci.getModule() + ":" + mci.getVersion();
                    if (!inspected.containsKey(coord)) {
                        List<PomLicense> licenses = extractLicenses(sub, mci.getGroup(), mci.getModule(), mci.getVersion(), 0);
                        inspected.put(coord, licenses);
                        if (!isArtifactLicenseCompatible(licenses)) {
                            String rawDesc = licenses.isEmpty()
                                ? "NONE declared in POM"
                                : String.join("; ", licenses.stream().map(l -> l.name() + " (" + l.url() + ")").toList());
                            failures.add(coord + " -> rejected license(s): " + rawDesc);
                        }
                    }
                }
            }
        }

        root.getLogger().lifecycle("checkDependencyLicenses: verified {} external runtime artifacts.", inspected.size());
        if (!failures.isEmpty()) {
            throw new GradleException(
                "Disallowed or unknown dependency license(s) found:\n - " + String.join("\n - ", failures)
            );
        }
    }

    private static DocumentBuilder secureDocumentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    private static String childText(Element parent, String tagName) {
        Element el = childElement(parent, tagName);
        return el == null ? "" : el.getTextContent().trim();
    }

    private static Element childElement(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node instanceof Element el && el.getTagName().equals(tagName)) {
                return el;
            }
        }
        return null;
    }

    private static File resolvePomFile(Project projectRef, String group, String name, String version) {
        Dependency pomDep = projectRef.getDependencies().create(group + ":" + name + ":" + version + "@pom");
        Configuration cfg = projectRef.getConfigurations().detachedConfiguration(pomDep);
        cfg.setTransitive(false);
        try {
            Set<File> files = cfg.resolve();
            return files.isEmpty() ? null : files.iterator().next();
        } catch (ResolveException ex) {
            return null;
        }
    }

    private static List<PomLicense> extractLicenses(Project projectRef, String group, String name, String version, int depth) {
        if (depth > MAX_PARENT_DEPTH) {
            return List.of();
        }
        File pomFile = resolvePomFile(projectRef, group, name, version);
        if (pomFile == null) {
            return List.of();
        }
        Document doc;
        try {
            doc = secureDocumentBuilder().parse(pomFile);
        } catch (ParserConfigurationException | SAXException | IOException ex) {
            throw new GradleException("Failed parsing POM for " + group + ":" + name + ":" + version, ex);
        }
        Element root = doc.getDocumentElement();
        Element licensesEl = childElement(root, "licenses");
        if (licensesEl != null) {
            List<PomLicense> list = new ArrayList<>();
            NodeList children = licensesEl.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (node instanceof Element el && el.getTagName().equals("license")) {
                    list.add(new PomLicense(childText(el, "name"), childText(el, "url")));
                }
            }
            if (!list.isEmpty()) {
                return list;
            }
        }
        Element parentEl = childElement(root, "parent");
        if (parentEl == null) {
            return List.of();
        }
        String pGroup = childText(parentEl, "groupId");
        String pName = childText(parentEl, "artifactId");
        String pVersion = childText(parentEl, "version");
        if (pGroup.isEmpty() || pName.isEmpty() || pVersion.isEmpty()) {
            return List.of();
        }
        return extractLicenses(projectRef, pGroup, pName, pVersion, depth + 1);
    }

    static String normalizeLicense(PomLicense raw) {
        String combined = (raw.name() + " " + raw.url()).toLowerCase(Locale.ROOT);
        if ((combined.contains("apache") && combined.contains("2.0")) || combined.contains("apache-2.0")) {
            return "Apache-2.0";
        }
        if (MIT_ZERO_REGEX.matcher(combined).find() || combined.contains("spdx.org/licenses/mit-0")) {
            return "MIT-0";
        }
        if (MIT_WORD_REGEX.matcher(combined).find() || MIT_URL_REGEX.matcher(combined).find()) {
            return "MIT";
        }
        if (combined.contains("bouncy castle")) {
            return "MIT";
        }
        if (combined.contains("isc license") || combined.contains("opensource.org/licenses/isc")) {
            return "ISC";
        }
        if ((combined.contains("bsd") && combined.contains("3-clause"))
            || combined.contains("3-clause bsd")
            || combined.contains("new bsd")
            || combined.contains("bsd-3-clause")
            || combined.contains("antlr.org/license.html")) {
            return "BSD-3-Clause";
        }
        if ((combined.contains("bsd") && combined.contains("2-clause"))
            || combined.contains("simplified bsd")
            || combined.contains("bsd-2-clause")) {
            return "BSD-2-Clause";
        }
        if ((combined.contains("eclipse distribution license") && combined.contains("1.0"))
            || (combined.contains("edl") && combined.contains("1.0"))) {
            return "BSD-3-Clause";
        }
        if ((combined.contains("eclipse public license") && combined.contains("2.0"))
            || combined.contains("epl-2.0") || combined.contains("epl 2.0")
            || combined.contains("epl-v20") || combined.contains("eclipse-2.0")) {
            return "EPL-2.0";
        }
        if ((combined.contains("eclipse public license") && combined.contains("1.0"))
            || combined.contains("epl-1.0") || combined.contains("epl 1.0")
            || combined.contains("epl-v10") || combined.contains("eclipse-1.0")) {
            return "EPL-1.0";
        }
        if (combined.contains("lesser general public") || combined.contains("lgpl")) {
            if (combined.contains("3.0") || combined.contains("lgpl-3") || combined.contains("lgplv3") || combined.contains("version 3")) {
                return "LGPL-3.0";
            }
            if (combined.contains("2.1") || combined.contains("lgpl-2.1") || combined.contains("lgplv2.1") || combined.contains("version 2.1")) {
                return "LGPL-2.1";
            }
            if (combined.contains("2.0") || combined.contains("lgpl-2.0") || combined.contains("lgplv2.0") || combined.contains("version 2.0")) {
                return "LGPL-2.0";
            }
            return null;
        }
        if ((combined.contains("classpath exception") && combined.contains("general public license"))
            || (combined.contains("gpl") && combined.contains("classpath"))) {
            return "GPL-2.0-with-classpath-exception";
        }
        if (combined.contains("common development and distribution") || combined.contains("cddl")) {
            return "CDDL-1.0";
        }
        if ((combined.contains("mozilla public license") && combined.contains("2.0"))
            || combined.contains("mpl-2.0") || combined.contains("mpl 2.0") || combined.contains("mpl/2.0")) {
            return "MPL-2.0";
        }
        return null;
    }

    static boolean isArtifactLicenseCompatible(List<PomLicense> licenses) {
        return licenses.stream()
            .map(LicenseCheckPlugin::normalizeLicense)
            .anyMatch(norm -> norm != null && ALLOWED_LICENSES.contains(norm));
    }

    static void verifyLicensePolicyRules() {
        requirePolicy(
            !ALLOWED_LICENSES.contains("EPL-1.0") && !ALLOWED_LICENSES.contains("EPL-2.0") && !ALLOWED_LICENSES.contains("CDDL-1.0"),
            "AGPL-3.0-incompatible licenses must not be globally allowlisted"
        );
        requirePolicy(
            "MIT-0".equals(normalizeLicense(new PomLicense("MIT-0", "https://spdx.org/licenses/MIT-0.html"))),
            "MIT-0 must normalize distinctly from MIT"
        );
        requirePolicy(
            "LGPL-2.0".equals(normalizeLicense(new PomLicense("GNU Library General Public License v2.0", "https://www.gnu.org/licenses/old-licenses/lgpl-2.0.html"))),
            "LGPL-2.0 must not normalize to LGPL-2.1"
        );
        requirePolicy(
            "LGPL-2.1".equals(normalizeLicense(new PomLicense("GNU Lesser General Public License v2.1", "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html"))),
            "LGPL-2.1 must normalize accurately"
        );
        requirePolicy(
            "LGPL-3.0".equals(normalizeLicense(new PomLicense("GNU Lesser General Public License v3.0", "https://www.gnu.org/licenses/lgpl-3.0.html"))),
            "LGPL-3.0 must normalize accurately"
        );
        List<List<PomLicense>> rejectedSamples = List.of(
            List.of(new PomLicense("Eclipse Public License 1.0", "https://www.eclipse.org/legal/epl-v10.html")),
            List.of(new PomLicense("Eclipse Public License v. 2.0", "https://www.eclipse.org/legal/epl-2.0")),
            List.of(new PomLicense("COMMON DEVELOPMENT AND DISTRIBUTION LICENSE (CDDL) Version 1.0", "https://oss.oracle.com/licenses/CDDL")),
            List.of(new PomLicense("Limited Proprietary License", "https://example.invalid/limited")),
            List.of(new PomLicense("Permitted Distribution Terms", "https://example.invalid/permitted")),
            List.of(new PomLicense("Submitted Contributor Agreement", "https://example.invalid/submitted")),
            List.of(new PomLicense("All Rights Reserved", "https://example.invalid/proprietary"))
        );
        for (List<PomLicense> sample : rejectedSamples) {
            requirePolicy(!isArtifactLicenseCompatible(sample), "Expected license sample to be rejected: " + sample);
        }
        List<List<PomLicense>> acceptedSamples = List.of(
            List.of(new PomLicense("The MIT License (MIT)", "https://opensource.org/licenses/MIT")),
            List.of(
                new PomLicense("Eclipse Public License - v 1.0", "https://www.eclipse.org/legal/epl-v10.html"),
                new PomLicense("GNU Lesser General Public License", "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html")
            ),
            List.of(
                new PomLicense("EPL 2.0", "http://www.eclipse.org/legal/epl-2.0"),
                new PomLicense("GPL2 w/ CPE", "https://www.gnu.org/software/classpath/license.html")
            ),
            List.of(
                new PomLicense("MPL 2.0", "https://www.mozilla.org/en-US/MPL/2.0/"),
                new PomLicense("EPL 1.0", "https://opensource.org/licenses/eclipse-1.0.php")
            )
        );
        for (List<PomLicense> sample : acceptedSamples) {
            requirePolicy(isArtifactLicenseCompatible(sample), "Expected dual-licensed/compatible sample to be accepted: " + sample);
        }
    }

    private static void requirePolicy(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
