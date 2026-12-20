package io.github.jaeseongs95.opermand.app.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.jaeseongs95.opermand.app.config.CoreAppConfiguration;
import io.github.jaeseongs95.opermand.domain.command.CommandRiskCatalog;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

class CommandRiskCatalogLoaderTest {

    // Boot's JsonMapper bean ignores unknown properties (the file has the keys schemaVersion, purpose, authorityEffect and argumentScope); the test mapper is set the same way.
    private final JsonMapper mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Test
    @DisplayName("S2-RE-01: the loader reads the catalog of the domain resource: default commands, the excluded sudo and the known commands")
    void catalogIsRead() {
        CommandRiskCatalog catalog = new CommandRiskCatalogLoader(mapper).catalog();
        assertThat(catalog.defaultCommands()).contains("pwd", "ls", "hostname");
        assertThat(catalog.excludedCommands()).containsExactly("sudo");
        assertThat(catalog.commands()).containsKeys("pwd", "ls", "stat");
    }

    @Test
    @DisplayName("CoreAppConfiguration explicitly registers CommandRiskCatalogLoader as a @Bean and fails startup on a corrupt catalog")
    void coreAppConfigurationRegistersLoaderAndFailsOnCorruptCatalog(@TempDir Path tempDir) throws Exception {
        Method beanMethod = CoreAppConfiguration.class.getDeclaredMethod("commandRiskCatalogLoader", JsonMapper.class);
        assertThat(beanMethod.isAnnotationPresent(Bean.class)).isTrue();

        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(RiskLoaderContextConfig.class);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(CommandRiskCatalogLoader.class);
            assertThat(context.getBean(CommandRiskCatalogLoader.class).catalog().excludedCommands()).containsExactly("sudo");
        });

        Path corruptResource = tempDir.resolve(CommandRiskCatalogLoader.RESOURCE);
        Files.createDirectories(corruptResource.getParent());
        Files.writeString(corruptResource, "{corrupt-json");
        URL corruptUrl = corruptResource.toUri().toURL();
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader corruptLoader = new URLClassLoader(new URL[0], original) {
            @Override
            public URL getResource(String name) {
                return CommandRiskCatalogLoader.RESOURCE.equals(name) ? corruptUrl : super.getResource(name);
            }
        }) {
            Thread.currentThread().setContextClassLoader(corruptLoader);
            runner.run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .isInstanceOf(BeanCreationException.class)
                    .hasRootCauseInstanceOf(JacksonException.class);
            });
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class RiskLoaderContextConfig {

        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        }

        @Bean
        CommandRiskCatalogLoader commandRiskCatalogLoader(JsonMapper jsonMapper) {
            return new CoreAppConfiguration().commandRiskCatalogLoader(jsonMapper);
        }
    }
}
