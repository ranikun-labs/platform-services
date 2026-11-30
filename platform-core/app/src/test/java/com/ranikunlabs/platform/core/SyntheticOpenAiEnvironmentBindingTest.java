package com.ranikunlabs.platform.core;

import com.ranikunlabs.platform.sharedai.adapters.fixture.InMemoryProductToolAdapter;
import com.ranikunlabs.platform.sharedai.adapters.fixture.InMemoryRetrieverAdapter;
import com.ranikunlabs.platform.sharedai.adapters.model.OpenAiProviderProperties;
import com.ranikunlabs.platform.sharedai.ports.ProductToolPort;
import com.ranikunlabs.platform.sharedai.ports.RetrieverPort;
import java.time.Duration;
import java.util.Map;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.ContextConfiguration;
import static org.assertj.core.api.Assertions.assertThat;

@Import(SyntheticOpenAiEnvironmentBindingTest.Ports.class)
@ContextConfiguration(initializers = SyntheticOpenAiEnvironmentBindingTest.SyntheticEnvironment.class)
@SpringBootTest(classes = PlatformCoreApplication.class, properties = {
    "server.port=0", "management.server.port=0",
    "platform.identity.datasource.url=jdbc:postgresql://postgres:5432/platform",
    "platform.identity.datasource.username=identity",
    "platform.identity.datasource.password=provided-at-runtime",
    "platform.identity.redis-host=redis", "platform.identity.redis-port=6379",
    "platform.identity.redis-key-prefix=platform:identity:",
    "platform.identity.auth.enabled=false", "platform.identity.persistence.enabled=false",
    "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration"
})
class SyntheticOpenAiEnvironmentBindingTest {
    static class SyntheticEnvironment implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override public void initialize(ConfigurableApplicationContext context) {
            Map<String, Object> safeSystemProperties = new HashMap<>();
            System.getProperties().forEach((key, value) -> {
                String name = key.toString();
                if (!name.equals("OPENAI_API_KEY") && !name.startsWith("SHARED_AI_")
                        && !name.startsWith("platform.shared-ai.")) {
                    safeSystemProperties.put(name, value);
                }
            });
            context.getEnvironment().getPropertySources().replace(
                StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                new MapPropertySource(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, safeSystemProperties)
            );
            context.getEnvironment().getPropertySources().replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                    "OPENAI_API_KEY", "synthetic-fixture-key",
                    "SHARED_AI_OPENAI_MODEL", "synthetic-fixture-model",
                    "SHARED_AI_SPRING_AI_ENABLED", "true"
                ))
            );
        }
    }
    static class Ports {
        @Bean ProductToolPort productToolPort() { return new InMemoryProductToolAdapter(); }
        @Bean RetrieverPort retrieverPort() { return new InMemoryRetrieverAdapter(); }
    }
    @Autowired OpenAiProviderProperties properties;
    @Autowired ApplicationContext context;

    @Test void actualCoreYamlBindsSyntheticEnvironmentAndDefaultsWithoutProviderCall() {
        assertThat("synthetic-fixture-key".equals(properties.getApiKey())).isTrue();
        assertThat(properties.getModel()).isEqualTo("synthetic-fixture-model");
        assertThat(properties.getMaxOutputTokens()).isEqualTo(128);
        assertThat(properties.getTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(context.containsBean("openAiChatModel")).isTrue();
        assertThat(properties.toString()).doesNotContain("synthetic-fixture-key");
    }
}
