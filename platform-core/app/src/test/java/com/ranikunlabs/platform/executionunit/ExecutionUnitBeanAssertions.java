package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** Shared checks for "this unit does not contain X" on a started execution-unit context. */
final class ExecutionUnitBeanAssertions {

    private static final List<String> FORBIDDEN_CLASS_FRAGMENTS = List.of(
            "com.ranikunlabs.platform.identity",
            "DataSource",
            "EntityManagerFactory",
            "Flyway",
            "Hibernate",
            "BCryptPasswordEncoder",
            "OpenAi",
            "ChatModel",
            "ChatClient",
            "ModelGateway",
            "Redis",
            "Lettuce");

    private static final List<String> FORBIDDEN_BEAN_NAME_FRAGMENTS = List.of(
            "identity", "devai", "financereference", "carelog", "flyway", "entitymanager", "datasource",
            "redis", "lettuce");

    private ExecutionUnitBeanAssertions() {
    }

    static void assertNoIdentityDataSourceRedisOrModelProvider(ApplicationContext context) {
        for (String name : context.getBeanDefinitionNames()) {
            String className = context.getBean(name).getClass().getName();
            String lowerName = name.toLowerCase(Locale.ROOT);
            assertThat(FORBIDDEN_BEAN_NAME_FRAGMENTS.stream().filter(lowerName::contains).toList())
                    .as("bean name %s", name).isEmpty();
            assertThat(FORBIDDEN_CLASS_FRAGMENTS.stream().filter(className::contains).toList())
                    .as("bean %s of class %s", name, className).isEmpty();
        }
    }

    static void assertNoProductHttpMapping(ApplicationContext context) {
        for (RequestMappingHandlerMapping mapping : context.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
            // "/error" is Spring Boot's own error page controller, not a product route.
            assertThat(mapping.getHandlerMethods().keySet().stream()
                    .filter(info -> info.getPatternValues().stream().noneMatch("/error"::equals))
                    .toList())
                    .as("product HTTP mappings").isEmpty();
        }
    }
}
