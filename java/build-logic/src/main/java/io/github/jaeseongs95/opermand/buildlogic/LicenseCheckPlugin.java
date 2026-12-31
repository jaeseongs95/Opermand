package io.github.jaeseongs95.opermand.buildlogic;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.Dependency;
import org.gradle.api.artifacts.ResolveException;
import org.gradle.api.artifacts.ResolvedArtifact;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.attributes.Usage;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.TaskProvider;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Registers {@code checkDependencyLicenses} and the resolvable {@code licenseReports} configuration
 * on the root project to verify all runtime classpath dependencies declare an allowlisted
 * AGPL-3.0-compatible license.
 */
public final class LicenseCheckPlugin implements Plugin<Project> {

    static final String LICENSE_REPORT_USAGE = "opermand-license-report";

    private static final int MAX_PARENT_DEPTH = 6;
    // Process-scoped POM license cache to avoid repeating detachedConfiguration().resolve() for the same
    // Maven coordinates and parent POMs across all 10 subprojects within a Gradle invocation.
    private static final ConcurrentMap<String, List<PomLicense>> POM_LICENSE_CACHE = new ConcurrentHashMap<>();
    private static final Pattern WHITESPACE_RUN = Pattern.compile("\\s+");
    private static final Pattern APACHE_2_NAME_REGEX = Pattern.compile(
        "^(?:(?:the )?apache(?: software)? license(?:, ?| - | )(?:version |v\\.? ?)?2\\.0|apache[- ]2\\.0|apache 2|asl(?:, version 2(?:\\.0)?| 2\\.0|-2\\.0)|apache license,? v\\.? ?2)$"
    );
    private static final Pattern MIT_ZERO_REGEX = Pattern.compile("^(?:mit-0|mit no attribution(?: license)?)$");
    private static final Pattern MIT_WORD_REGEX = Pattern.compile("^(?:the )?\\bmit\\b(?: \\(expat\\)| \\(mit\\))?(?: license)?(?: \\(mit\\))?$");
    private static final Pattern BOUNCY_CASTLE_REGEX = Pattern.compile("^bouncy castle licen[cs]e$");
    private static final Pattern ISC_NAME_REGEX = Pattern.compile("^(?:the )?isc(?: license)?$");
    private static final Pattern BSD_3_NAME_REGEX = Pattern.compile(
        "^(?:bsd-3-clause|(?:the )?(?:new )?bsd[- ]3-clause(?: license)?|(?:the )?new bsd(?: license)?|3-clause bsd(?: license)?|bsd 3-clause \"new\" or \"revised\" license|eclipse distribution license(?: - |, ?| )(?:v(?:ersion)?\\.? ?)?1\\.0|edl(?: - |[- ])?(?:v\\.? ?|version )?1\\.0)$"
    );
    private static final Pattern BSD_2_NAME_REGEX = Pattern.compile(
        "^(?:bsd-2-clause|(?:the )?bsd[- ]2-clause(?: license)?|2-clause bsd(?: license)?|simplified bsd(?: license)?|the bsd 2-clause simplified license)$"
    );
    private static final Pattern EPL_2_NAME_REGEX = Pattern.compile(
        "^(?:epl[- ]?(?:v\\.? ?)?2(?:\\.0)?|eclipse-2\\.0|eclipse public license(?:, ?| - | )(?:version |v\\.? ?)?2\\.0)$"
    );
    private static final Pattern EPL_1_NAME_REGEX = Pattern.compile(
        "^(?:epl[- ]?(?:v\\.? ?)?1(?:\\.0)?|eclipse-1\\.0|eclipse public license(?:, ?| - | )(?:version |v\\.? ?)?1\\.0)$"
    );
    private static final Pattern LGPL_3_NAME_REGEX = Pattern.compile(
        "^(?:lgpl[- ]?v?3(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?|gnu lesser general public license(?:, ?| - | )(?:version |v\\.? ?)?3(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?|lesser general public license(?:, ?| - | )(?:version |v\\.? ?)?3(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?)$"
    );
    private static final Pattern LGPL_2_1_NAME_REGEX = Pattern.compile(
        "^(?:lgpl[- ]?v?2\\.1(?:\\+|[- ]only|[- ]or[- ]later)?|gnu (?:lesser|library) general public license(?:, ?| - | )(?:version |v\\.? ?)?2\\.1(?:\\+|[- ]only|[- ]or[- ]later)?|lesser general public license(?:, ?| - | )(?:version |v\\.? ?)?2\\.1(?:\\+|[- ]only|[- ]or[- ]later)?)$"
    );
    private static final Pattern LGPL_2_0_NAME_REGEX = Pattern.compile(
        "^(?:lgpl[- ]?v?2(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?|gnu (?:lesser|library) general public license(?:, ?| - | )(?:version |v\\.? ?)?2(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?|lesser general public license(?:, ?| - | )(?:version |v\\.? ?)?2(?:\\.0)?(?:\\+|[- ]only|[- ]or[- ]later)?)$"
    );
    private static final Pattern GPL_2_CPE_NAME_REGEX = Pattern.compile(
        "^(?:gpl-2\\.0-with-classpath-exception|gpl-?2(?:\\.0)?\\+?(?: with | w/ |-with-)(?:the )?classpath[- ]exception|gnu general public license(?: \\(gpl\\))?(?:, ?| - | )(?:version |v\\.? ?)?2(?:\\.0)?\\+?,?(?: with| w/)(?: the)? classpath exception|gpl2 w/ cpe|gpl v2\\+ce|gpl2\\+cpe)$"
    );
    private static final Pattern CDDL_NAME_REGEX = Pattern.compile(
        "^(?:cddl[- ]?(?:v\\.?)?1\\.[01]|common development and distribution license.*)$"
    );
    private static final Pattern MPL_2_NAME_REGEX = Pattern.compile(
        "^(?:mpl[- /]2\\.0|mozilla public license(?:, ?| - | )(?:version |v\\.? ?)?2\\.0)$"
    );
    private static final Set<String> UNVERSIONED_FAMILY_NAMES = Set.of(
        "gnu lesser general public license",
        "gnu library general public license",
        "lesser general public license",
        "lgpl",
        "bsd",
        "bsd license",
        "bsd licence",
        "the bsd license",
        "the bsd licence",
        "eclipse distribution license",
        "edl"
    );
    private static final Map<String, String> CANONICAL_URLS = buildCanonicalUrlMap();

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

    /** Subproject task that writes pre-collected {@code runtimeClasspath} license entries with no {@link Project} capture. */
    public abstract static class CollectSubprojectLicensesTask extends DefaultTask {

        @Input
        public abstract ListProperty<String> getArtifactLicenseEntries();

        @OutputFile
        public abstract RegularFileProperty getOutputFile();

        @TaskAction
        public void writeReport() throws IOException {
            Path output = getOutputFile().get().getAsFile().toPath();
            Path parent = output.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(output, getArtifactLicenseEntries().get(), StandardCharsets.UTF_8);
        }
    }

    /** Configuration-cache-safe and parallel-safe verification task consuming per-subproject license metadata reports. */
    public abstract static class CheckDependencyLicensesTask extends DefaultTask {

        @InputFiles
        @PathSensitive(PathSensitivity.RELATIVE)
        public abstract ConfigurableFileCollection getReportFiles();

        @TaskAction
        public void executeCheck() throws IOException {
            verifyLicensePolicyRules();
            List<File> sortedReports = new ArrayList<>(getReportFiles().getFiles());
            sortedReports.sort(Comparator.comparing(File::getAbsolutePath));
            List<String> allLines = new ArrayList<>();
            for (File report : sortedReports) {
                if (report.isFile()) {
                    allLines.addAll(Files.readAllLines(report.toPath(), StandardCharsets.UTF_8));
                }
            }
            Map<String, List<PomLicense>> inspected = decodeEntries(allLines);
            List<String> failures = new ArrayList<>();
            for (Map.Entry<String, List<PomLicense>> entry : inspected.entrySet()) {
                List<PomLicense> licenses = entry.getValue();
                if (!isArtifactLicenseCompatible(licenses)) {
                    String rawDesc = licenses.isEmpty()
                        ? "NONE declared in POM"
                        : String.join("; ", licenses.stream().map(l -> l.name() + " (" + l.url() + ")").toList());
                    failures.add(entry.getKey() + " -> rejected license(s): " + rawDesc);
                }
            }
            getLogger().lifecycle("checkDependencyLicenses: verified {} external runtime artifacts.", inspected.size());
            if (!failures.isEmpty()) {
                throw new GradleException(
                    "Disallowed or unknown dependency license(s) found:\n - " + String.join("\n - ", failures)
                );
            }
        }
    }

    @Override
    public void apply(Project target) {
        Configuration licenseReports = target.getConfigurations().create("licenseReports", cfg -> {
            cfg.setCanBeResolved(true);
            cfg.setCanBeConsumed(false);
            cfg.getAttributes().attribute(
                Usage.USAGE_ATTRIBUTE,
                target.getObjects().named(Usage.class, LICENSE_REPORT_USAGE)
            );
        });
        TaskProvider<CheckDependencyLicensesTask> checkTask = target.getTasks().register(
            "checkDependencyLicenses",
            CheckDependencyLicensesTask.class,
            task -> {
                task.setGroup("verification");
                task.setDescription("Verifies all runtime classpath dependencies declare an allowlisted AGPL-3.0-compatible license.");
                task.getReportFiles().from(licenseReports);
            }
        );
        TaskProvider<org.gradle.api.Task> rootCheckTask = target.getTasks().getNames().contains("check")
            ? target.getTasks().named("check")
            : target.getTasks().register("check");
        rootCheckTask.configure(check -> check.dependsOn(checkTask));
    }

    static List<String> collectSubprojectLicenseEntries(ConfigurationContainer configs, DependencyHandler deps) {
        Configuration runtimeCfg = configs.findByName("runtimeClasspath");
        if (runtimeCfg == null) {
            return List.of();
        }
        Map<String, List<PomLicense>> inspected = new LinkedHashMap<>();
        for (ResolvedArtifact artifact : runtimeCfg.getResolvedConfiguration().getResolvedArtifacts()) {
            ComponentIdentifier id = artifact.getId().getComponentIdentifier();
            if (id instanceof ProjectComponentIdentifier) {
                continue;
            }
            if (id instanceof ModuleComponentIdentifier mci) {
                String coord = mci.getGroup() + ":" + mci.getModule() + ":" + mci.getVersion();
                if (!inspected.containsKey(coord)) {
                    List<PomLicense> licenses = extractLicenses(configs, deps, mci.getGroup(), mci.getModule(), mci.getVersion(), 0);
                    inspected.put(coord, licenses);
                }
            } else {
                String localKey = "LOCAL_FILE:" + artifact.getFile().getName();
                inspected.putIfAbsent(localKey, List.of());
            }
        }
        return encodeEntries(inspected);
    }

    private static List<String> encodeEntries(Map<String, List<PomLicense>> inspected) {
        Base64.Encoder encoder = Base64.getEncoder();
        List<String> encoded = new ArrayList<>();
        for (Map.Entry<String, List<PomLicense>> entry : inspected.entrySet()) {
            List<PomLicense> licenses = entry.getValue();
            if (licenses.isEmpty()) {
                encoded.add(entry.getKey() + "\t");
            } else {
                for (PomLicense license : licenses) {
                    String nameB64 = encoder.encodeToString(license.name().getBytes(StandardCharsets.UTF_8));
                    String urlB64 = encoder.encodeToString(license.url().getBytes(StandardCharsets.UTF_8));
                    encoded.add(entry.getKey() + "\t" + nameB64 + "\t" + urlB64);
                }
            }
        }
        return List.copyOf(encoded);
    }

    private static Map<String, List<PomLicense>> decodeEntries(List<String> encoded) {
        Base64.Decoder decoder = Base64.getDecoder();
        Map<String, List<PomLicense>> decoded = new LinkedHashMap<>();
        for (String line : encoded) {
            String[] parts = line.split("\t", -1);
            String coord = parts[0];
            List<PomLicense> list = decoded.computeIfAbsent(coord, _ -> new ArrayList<>());
            if (parts.length == 3) {
                String name = new String(decoder.decode(parts[1]), StandardCharsets.UTF_8);
                String url = new String(decoder.decode(parts[2]), StandardCharsets.UTF_8);
                PomLicense license = new PomLicense(name, url);
                if (!list.contains(license)) {
                    list.add(license);
                }
            }
        }
        return decoded;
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

    private static Optional<File> resolvePomFile(
        ConfigurationContainer configs,
        DependencyHandler deps,
        String group,
        String name,
        String version
    ) {
        Dependency pomDep = deps.create(group + ":" + name + ":" + version + "@pom");
        Configuration cfg = configs.detachedConfiguration(pomDep);
        cfg.setTransitive(false);
        cfg.getResolutionStrategy().cacheDynamicVersionsFor(30, TimeUnit.DAYS);
        cfg.getResolutionStrategy().cacheChangingModulesFor(30, TimeUnit.DAYS);
        try {
            Set<File> files = cfg.resolve();
            return files.isEmpty() ? Optional.empty() : Optional.of(files.iterator().next());
        } catch (ResolveException ex) {
            return Optional.empty();
        }
    }

    private static List<PomLicense> extractLicenses(
        ConfigurationContainer configs,
        DependencyHandler deps,
        String group,
        String name,
        String version,
        int depth
    ) {
        if (depth > MAX_PARENT_DEPTH) {
            return List.of();
        }
        String cacheKey = group + ":" + name + ":" + version;
        List<PomLicense> cached = POM_LICENSE_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        Optional<File> pomFileOpt = resolvePomFile(configs, deps, group, name, version);
        if (pomFileOpt.isEmpty()) {
            return List.of();
        }
        File pomFile = pomFileOpt.orElseThrow();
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
                List<PomLicense> resolved = List.copyOf(list);
                POM_LICENSE_CACHE.putIfAbsent(cacheKey, resolved);
                return resolved;
            }
        }
        Element parentEl = childElement(root, "parent");
        if (parentEl == null) {
            POM_LICENSE_CACHE.putIfAbsent(cacheKey, List.of());
            return List.of();
        }
        String pGroup = childText(parentEl, "groupId");
        String pName = childText(parentEl, "artifactId");
        String pVersion = childText(parentEl, "version");
        if (pGroup.isEmpty() || pName.isEmpty() || pVersion.isEmpty()) {
            POM_LICENSE_CACHE.putIfAbsent(cacheKey, List.of());
            return List.of();
        }
        List<PomLicense> inherited = extractLicenses(configs, deps, pGroup, pName, pVersion, depth + 1);
        if (!inherited.isEmpty()) {
            POM_LICENSE_CACHE.putIfAbsent(cacheKey, inherited);
        }
        return inherited;
    }

    static String normalizeLicense(PomLicense raw) {
        String nameKey = canonicalizeName(raw.name());
        String nameNorm = nameKey.isEmpty() ? null : normalizeName(nameKey);
        boolean hasUrl = raw.url() != null && !raw.url().isBlank();
        String urlNorm = normalizeUrl(raw.url());
        if (nameNorm != null) {
            if (!ALLOWED_LICENSES.contains(nameNorm)) {
                return nameNorm;
            }
            if (hasUrl && !nameNorm.equals(urlNorm)) {
                return null;
            }
            return nameNorm;
        }
        if (nameKey.isEmpty() || UNVERSIONED_FAMILY_NAMES.contains(nameKey)) {
            return urlNorm;
        }
        return null;
    }

    private static String canonicalizeName(String rawName) {
        if (rawName == null) {
            return "";
        }
        String normalized = WHITESPACE_RUN.matcher(rawName.trim()).replaceAll(" ").toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1).trim();
        }
        return normalized;
    }

    private static String normalizeName(String name) {
        if (APACHE_2_NAME_REGEX.matcher(name).matches()) {
            return "Apache-2.0";
        }
        if (MIT_ZERO_REGEX.matcher(name).matches()) {
            return "MIT-0";
        }
        if (MIT_WORD_REGEX.matcher(name).matches() || BOUNCY_CASTLE_REGEX.matcher(name).matches()) {
            return "MIT";
        }
        if (ISC_NAME_REGEX.matcher(name).matches()) {
            return "ISC";
        }
        if (BSD_3_NAME_REGEX.matcher(name).matches()) {
            return "BSD-3-Clause";
        }
        if (BSD_2_NAME_REGEX.matcher(name).matches()) {
            return "BSD-2-Clause";
        }
        if (EPL_2_NAME_REGEX.matcher(name).matches()) {
            return "EPL-2.0";
        }
        if (EPL_1_NAME_REGEX.matcher(name).matches()) {
            return "EPL-1.0";
        }
        if (LGPL_3_NAME_REGEX.matcher(name).matches()) {
            return "LGPL-3.0";
        }
        if (LGPL_2_1_NAME_REGEX.matcher(name).matches()) {
            return "LGPL-2.1";
        }
        if (LGPL_2_0_NAME_REGEX.matcher(name).matches()) {
            return "LGPL-2.0";
        }
        if (GPL_2_CPE_NAME_REGEX.matcher(name).matches()) {
            return "GPL-2.0-with-classpath-exception";
        }
        if (CDDL_NAME_REGEX.matcher(name).matches()) {
            return "CDDL-1.0";
        }
        if (MPL_2_NAME_REGEX.matcher(name).matches()) {
            return "MPL-2.0";
        }
        return null;
    }

    private static Optional<URI> parseUri(String rawUrl) {
        try {
            return Optional.of(URI.create(rawUrl));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private static String normalizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        Optional<URI> parsed = parseUri(rawUrl.trim());
        if (parsed.isEmpty()) {
            return null;
        }
        URI uri = parsed.orElseThrow();
        String scheme = uri.getScheme();
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (scheme == null || host == null || path == null) {
            return null;
        }
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            return null;
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            return null;
        }
        if (uri.getPort() != -1 || path.contains("..")) {
            return null;
        }
        String key = host.toLowerCase(Locale.ROOT) + path.toLowerCase(Locale.ROOT);
        return CANONICAL_URLS.get(key);
    }

    private static Map<String, String> buildCanonicalUrlMap() {
        Map<String, String> urls = new LinkedHashMap<>();
        urls.put("www.apache.org/licenses/license-2.0", "Apache-2.0");
        urls.put("www.apache.org/licenses/license-2.0.txt", "Apache-2.0");
        urls.put("www.apache.org/licenses/license-2.0.html", "Apache-2.0");
        urls.put("apache.org/licenses/license-2.0", "Apache-2.0");
        urls.put("apache.org/licenses/license-2.0.txt", "Apache-2.0");
        urls.put("apache.org/licenses/license-2.0.html", "Apache-2.0");
        urls.put("repository.jboss.org/licenses/apache-2.0.txt", "Apache-2.0");
        urls.put("opensource.org/licenses/apache-2.0", "Apache-2.0");
        urls.put("spdx.org/licenses/apache-2.0", "Apache-2.0");
        urls.put("spdx.org/licenses/apache-2.0.html", "Apache-2.0");
        urls.put("spdx.org/licenses/mit-0", "MIT-0");
        urls.put("spdx.org/licenses/mit-0.html", "MIT-0");
        urls.put("opensource.org/licenses/mit-0", "MIT-0");
        urls.put("opensource.org/license/mit", "MIT");
        urls.put("opensource.org/licenses/mit", "MIT");
        urls.put("www.opensource.org/licenses/mit", "MIT");
        urls.put("opensource.org/licenses/mit.php", "MIT");
        urls.put("www.opensource.org/licenses/mit.php", "MIT");
        urls.put("opensource.org/licenses/mit-license.php", "MIT");
        urls.put("www.opensource.org/licenses/mit-license.php", "MIT");
        urls.put("spdx.org/licenses/mit", "MIT");
        urls.put("spdx.org/licenses/mit.html", "MIT");
        urls.put("www.bouncycastle.org/licence.html", "MIT");
        urls.put("www.bouncycastle.org/license.html", "MIT");
        urls.put("opensource.org/licenses/isc", "ISC");
        urls.put("spdx.org/licenses/isc", "ISC");
        urls.put("spdx.org/licenses/isc.html", "ISC");
        urls.put("opensource.org/licenses/bsd-3-clause", "BSD-3-Clause");
        urls.put("opensource.org/licenses/bsd-3-clause.php", "BSD-3-Clause");
        urls.put("spdx.org/licenses/bsd-3-clause", "BSD-3-Clause");
        urls.put("spdx.org/licenses/bsd-3-clause.html", "BSD-3-Clause");
        urls.put("asm.ow2.io/license.html", "BSD-3-Clause");
        urls.put("www.antlr.org/license.html", "BSD-3-Clause");
        urls.put("antlr.org/license.html", "BSD-3-Clause");
        urls.put("www.eclipse.org/org/documents/edl-v10.php", "BSD-3-Clause");
        urls.put("www.eclipse.org/org/documents/edl-v10.html", "BSD-3-Clause");
        urls.put("opensource.org/licenses/bsd-2-clause", "BSD-2-Clause");
        urls.put("opensource.org/licenses/bsd-2-clause.php", "BSD-2-Clause");
        urls.put("spdx.org/licenses/bsd-2-clause", "BSD-2-Clause");
        urls.put("spdx.org/licenses/bsd-2-clause.html", "BSD-2-Clause");
        urls.put("www.gnu.org/licenses/lgpl-3.0.html", "LGPL-3.0");
        urls.put("www.gnu.org/licenses/lgpl-3.0.en.html", "LGPL-3.0");
        urls.put("www.gnu.org/licenses/lgpl-3.0", "LGPL-3.0");
        urls.put("opensource.org/licenses/lgpl-3.0", "LGPL-3.0");
        urls.put("opensource.org/licenses/lgpl-3.0.html", "LGPL-3.0");
        urls.put("spdx.org/licenses/lgpl-3.0-only", "LGPL-3.0");
        urls.put("spdx.org/licenses/lgpl-3.0-only.html", "LGPL-3.0");
        urls.put("spdx.org/licenses/lgpl-3.0-or-later", "LGPL-3.0");
        urls.put("spdx.org/licenses/lgpl-3.0-or-later.html", "LGPL-3.0");
        urls.put("www.gnu.org/licenses/old-licenses/lgpl-2.1.html", "LGPL-2.1");
        urls.put("www.gnu.org/licenses/old-licenses/lgpl-2.1.en.html", "LGPL-2.1");
        urls.put("www.gnu.org/licenses/lgpl-2.1.html", "LGPL-2.1");
        urls.put("opensource.org/licenses/lgpl-2.1", "LGPL-2.1");
        urls.put("opensource.org/licenses/lgpl-2.1.php", "LGPL-2.1");
        urls.put("spdx.org/licenses/lgpl-2.1-only", "LGPL-2.1");
        urls.put("spdx.org/licenses/lgpl-2.1-only.html", "LGPL-2.1");
        urls.put("spdx.org/licenses/lgpl-2.1-or-later", "LGPL-2.1");
        urls.put("spdx.org/licenses/lgpl-2.1-or-later.html", "LGPL-2.1");
        urls.put("www.gnu.org/licenses/old-licenses/lgpl-2.0.html", "LGPL-2.0");
        urls.put("www.gnu.org/licenses/old-licenses/lgpl-2.0.en.html", "LGPL-2.0");
        urls.put("www.gnu.org/licenses/lgpl-2.0.html", "LGPL-2.0");
        urls.put("www.gnu.org/software/classpath/license.html", "GPL-2.0-with-classpath-exception");
        urls.put("spdx.org/licenses/gpl-2.0-with-classpath-exception", "GPL-2.0-with-classpath-exception");
        urls.put("spdx.org/licenses/gpl-2.0-with-classpath-exception.html", "GPL-2.0-with-classpath-exception");
        urls.put("openjdk.org/legal/gplv2+ce.html", "GPL-2.0-with-classpath-exception");
        urls.put("openjdk.java.net/legal/gplv2+ce.html", "GPL-2.0-with-classpath-exception");
        urls.put("www.mozilla.org/mpl/2.0/", "MPL-2.0");
        urls.put("www.mozilla.org/mpl/2.0", "MPL-2.0");
        urls.put("www.mozilla.org/en-us/mpl/2.0/", "MPL-2.0");
        urls.put("www.mozilla.org/en-us/mpl/2.0", "MPL-2.0");
        urls.put("mozilla.org/mpl/2.0/", "MPL-2.0");
        urls.put("mozilla.org/mpl/2.0", "MPL-2.0");
        urls.put("opensource.org/licenses/mpl-2.0", "MPL-2.0");
        urls.put("spdx.org/licenses/mpl-2.0", "MPL-2.0");
        urls.put("spdx.org/licenses/mpl-2.0.html", "MPL-2.0");
        urls.put("www.eclipse.org/legal/epl-v10.html", "EPL-1.0");
        urls.put("opensource.org/licenses/eclipse-1.0.php", "EPL-1.0");
        urls.put("www.eclipse.org/legal/epl-2.0", "EPL-2.0");
        urls.put("www.eclipse.org/legal/epl-2.0/", "EPL-2.0");
        urls.put("www.eclipse.org/legal/epl-v20.html", "EPL-2.0");
        return Map.copyOf(urls);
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
            List.of(new PomLicense("All Rights Reserved", "https://example.invalid/proprietary")),
            List.of(new PomLicense("GNU Lesser General Public License v2.0", "https://www.gnu.org/licenses/old-licenses/lgpl-2.0.html#sec3.0")),
            List.of(new PomLicense("GNU Lesser General Public License v2.0", "https://example.com/migrated-from-2.0-to-2.1")),
            List.of(new PomLicense("Apache 2.0 Incompatible Proprietary License", "")),
            List.of(new PomLicense("MIT-style custom proprietary", "")),
            List.of(new PomLicense("GPL v3.0 without classpath (see FAQ on classpath)", "")),
            List.of(new PomLicense("MIT (https://example.com/not-really-apache-2.0)", "")),
            List.of(new PomLicense("LGPL-2.0-only", "https://www.gnu.org/licenses/old-licenses/lgpl-2.0.html")),
            List.of(new PomLicense("BSD licence", "https://example.com/custom-bsd")),
            List.of(new PomLicense("Apache-2.0", "https://evil.example/proprietary-only")),
            List.of(new PomLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0?custom=1")),
            List.of(new PomLicense("Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0#sec9")),
            List.of(new PomLicense("MIT", "http://user:pass@opensource.org/licenses/MIT")),
            List.of(new PomLicense("MIT License", "file:///etc/passwd")),
            List.of(new PomLicense("Apache-2.0", "https://www.apache.org:8443/licenses/LICENSE-2.0")),
            List.of(new PomLicense("Apache-2.0", "https://www.apache.org/licenses/../licenses/LICENSE-2.0"))
        );
        for (List<PomLicense> sample : rejectedSamples) {
            requirePolicy(!isArtifactLicenseCompatible(sample), "Expected license sample to be rejected: " + sample);
        }
        List<List<PomLicense>> acceptedSamples = List.of(
            List.of(new PomLicense("The MIT License (MIT)", "https://opensource.org/licenses/MIT")),
            List.of(new PomLicense("MIT", "https://opensource.org/license/mit")),
            List.of(new PomLicense("MIT License", "http://www.opensource.org/licenses/mit-license.php")),
            List.of(new PomLicense("Apache License 2.0", "https://repository.jboss.org/licenses/apache-2.0.txt")),
            List.of(new PomLicense("BSD-3-Clause", "https://asm.ow2.io/license.html")),
            List.of(new PomLicense("LGPL-2.1-only", "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html")),
            List.of(new PomLicense("GNU Lesser General Public License v2.1 or later", "")),
            List.of(new PomLicense("GNU Lesser General Public License v2.1 or later", "https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html")),
            List.of(new PomLicense("GNU Lesser General Public License v3.0 or later", "")),
            List.of(new PomLicense("BSD licence", "http://antlr.org/license.html")),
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
