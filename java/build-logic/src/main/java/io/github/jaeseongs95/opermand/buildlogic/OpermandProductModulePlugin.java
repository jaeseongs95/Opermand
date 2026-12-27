package io.github.jaeseongs95.opermand.buildlogic;

import java.io.File;
import java.util.Set;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.Usage;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.api.tasks.testing.Test;

/**
 * Convention plugin for product Java modules: applies {@code opermand.java-conventions}, registers
 * {@code scaleTest} / {@code stressTest}, and exposes consumable JaCoCo source/class/exec variants
 * so the root {@code jacocoRootReport} aggregates coverage without cross-project traversal.
 */
public final class OpermandProductModulePlugin implements Plugin<Project> {

    public static final String JACOCO_SOURCES_USAGE = "opermand-jacoco-sources";
    public static final String JACOCO_USAGE = "opermand-jacoco";
    public static final String JACOCO_EXEC_USAGE = "opermand-jacoco-exec";

    @Override
    public void apply(Project project) {
        project.getPluginManager().apply("opermand.java-conventions");

        JavaPluginExtension javaExt = project.getExtensions().getByType(JavaPluginExtension.class);
        SourceSet mainSourceSet = javaExt.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        SourceSet testSourceSet = javaExt.getSourceSets().getByName(SourceSet.TEST_SOURCE_SET_NAME);

        Set<String> requiredAbilities = parseRequiredAbilities(project);
        Set<String> excludedFsTags = project.getProviders().of(FsAbilitiesValueSource.class, spec -> {
            spec.getParameters().getProbeBasePath().set(
                project.getRootProject().getLayout().getBuildDirectory().getAsFile().get().getAbsolutePath()
            );
            spec.getParameters().getRequiredAbilities().set(requiredAbilities);
        }).get();

        registerTaggedTestTask(project, "scaleTest", "scale", testSourceSet, excludedFsTags);
        registerTaggedTestTask(project, "stressTest", "stress", testSourceSet, excludedFsTags);

        Configuration jacocoSourcesElements = project.getConfigurations().create("jacocoSourcesElements", cfg -> {
            cfg.setCanBeConsumed(true);
            cfg.setCanBeResolved(false);
            cfg.getAttributes().attribute(
                Usage.USAGE_ATTRIBUTE,
                project.getObjects().named(Usage.class, JACOCO_SOURCES_USAGE)
            );
        });
        for (File srcDir : mainSourceSet.getAllSource().getSrcDirs()) {
            if (srcDir.isDirectory()) {
                jacocoSourcesElements.getOutgoing().artifact(srcDir);
            }
        }

        TaskProvider<JavaCompile> compileJava = project.getTasks().named("compileJava", JavaCompile.class);
        Configuration jacocoClassesElements = project.getConfigurations().create("jacocoClassesElements", cfg -> {
            cfg.setCanBeConsumed(true);
            cfg.setCanBeResolved(false);
            cfg.getAttributes().attribute(
                Usage.USAGE_ATTRIBUTE,
                project.getObjects().named(Usage.class, JACOCO_USAGE)
            );
            cfg.getAttributes().attribute(
                LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE,
                project.getObjects().named(LibraryElements.class, LibraryElements.CLASSES)
            );
        });
        jacocoClassesElements.getOutgoing().artifact(compileJava.flatMap(JavaCompile::getDestinationDirectory));

        Configuration jacocoExecElements = project.getConfigurations().create("jacocoExecElements", cfg -> {
            cfg.setCanBeConsumed(true);
            cfg.setCanBeResolved(false);
            cfg.getAttributes().attribute(
                Usage.USAGE_ATTRIBUTE,
                project.getObjects().named(Usage.class, JACOCO_EXEC_USAGE)
            );
        });
        jacocoExecElements.getOutgoing().artifact(project.getLayout().getBuildDirectory().dir("jacoco"));
    }

    private static void registerTaggedTestTask(
        Project project,
        String taskName,
        String tag,
        SourceSet testSourceSet,
        Set<String> excludedFsTags
    ) {
        project.getTasks().register(taskName, Test.class, task -> {
            task.setDescription("Runs tests tagged @Tag(\"" + tag + "\") (excluded from default test).");
            task.setGroup("verification");
            task.setTestClassesDirs(testSourceSet.getOutput().getClassesDirs());
            task.setClasspath(testSourceSet.getRuntimeClasspath());
            task.getFailOnNoDiscoveredTests().set(false);
            task.useJUnitPlatform(junit -> {
                junit.includeTags(tag);
                if (!excludedFsTags.isEmpty()) {
                    junit.excludeTags(excludedFsTags.toArray(String[]::new));
                }
            });
        });
    }

    private static Set<String> parseRequiredAbilities(Project project) {
        String value = project.getProviders().gradleProperty("portal.test.require").getOrNull();
        if (value == null || value.isEmpty()) {
            return Set.of();
        }
        return Set.copyOf(java.util.Arrays.asList(value.split(",", -1)));
    }
}
