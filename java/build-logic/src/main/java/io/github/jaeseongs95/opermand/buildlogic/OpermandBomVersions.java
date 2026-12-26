package io.github.jaeseongs95.opermand.buildlogic;

import java.io.IOException;
import java.io.StringReader;
import java.util.Properties;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.file.RegularFile;

/**
 * Reads centralized BOM versions from {@code gradle/bom-versions.properties} at the root project.
 */
final class OpermandBomVersions {

    record Versions(String springBootVersion, String springAiVersion) {
    }

    private OpermandBomVersions() {
    }

    static Versions load(Project project) {
        RegularFile propsFile = project.getRootProject()
            .getLayout()
            .getProjectDirectory()
            .file("gradle/bom-versions.properties");
        String content = project.getProviders().fileContents(propsFile).getAsText().get();
        Properties properties = new Properties();
        try {
            properties.load(new StringReader(content));
        } catch (IOException ex) {
            throw new GradleException("Failed to parse gradle/bom-versions.properties", ex);
        }
        String springBoot = requireProperty(properties, "springBootVersion");
        String springAi = requireProperty(properties, "springAiVersion");
        return new Versions(springBoot, springAi);
    }

    private static String requireProperty(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new GradleException("Missing " + key + " in gradle/bom-versions.properties");
        }
        return value.trim();
    }
}
