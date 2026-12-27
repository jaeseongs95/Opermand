package io.github.jaeseongs95.opermand.buildlogic;

import java.util.List;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ConfigurationContainer;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.api.attributes.Usage;
import org.gradle.api.tasks.TaskProvider;

/**
 * Registers {@code collectDependencyLicenses} on a Java subproject and exposes its output via a
 * consumable configuration so the root {@code opermand.license-check} plugin avoids cross-project traversal.
 */
public final class LicenseCollectorPlugin implements Plugin<Project> {

    @Override
    public void apply(Project project) {
        project.getPlugins().withId("java", _ -> {
            TaskProvider<LicenseCheckPlugin.CollectSubprojectLicensesTask> collectTask = project.getTasks().register(
                "collectDependencyLicenses",
                LicenseCheckPlugin.CollectSubprojectLicensesTask.class,
                task -> {
                    task.setGroup("verification");
                    task.setDescription("Collects POM license metadata for this subproject's runtimeClasspath.");
                    task.getOutputFile().set(
                        project.getLayout().getBuildDirectory().file("reports/licenses/runtime-licenses.tsv")
                    );
                    ConfigurationContainer configs = project.getConfigurations();
                    DependencyHandler deps = project.getDependencies();
                    List<String> entries = LicenseCheckPlugin.collectSubprojectLicenseEntries(configs, deps);
                    task.getArtifactLicenseEntries().set(entries);
                }
            );
            Configuration licenseReportElements = project.getConfigurations().create("licenseReportElements", cfg -> {
                cfg.setCanBeConsumed(true);
                cfg.setCanBeResolved(false);
                cfg.getAttributes().attribute(
                    Usage.USAGE_ATTRIBUTE,
                    project.getObjects().named(Usage.class, LicenseCheckPlugin.LICENSE_REPORT_USAGE)
                );
            });
            licenseReportElements.getOutgoing().artifact(
                collectTask.flatMap(LicenseCheckPlugin.CollectSubprojectLicensesTask::getOutputFile)
            );
        });
    }
}
