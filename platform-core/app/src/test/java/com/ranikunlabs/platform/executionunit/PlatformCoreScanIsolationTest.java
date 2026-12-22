package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;

/**
 * The ECS path (no profile) must not see the execution-unit start classes. PlatformCoreApplication scans
 * com.ranikunlabs.platform.core, so the units must live outside that package to stay out of its context.
 */
class PlatformCoreScanIsolationTest {

    @Test
    void platformCoreScanFindsNoExecutionUnitConfiguration() {
        ClassPathScanningCandidateComponentProvider provider = new ClassPathScanningCandidateComponentProvider(false);
        provider.addIncludeFilter(new AnnotationTypeFilter(org.springframework.context.annotation.Configuration.class));

        var names = provider.findCandidateComponents("com.ranikunlabs.platform.core").stream()
                .map(BeanDefinition::getBeanClassName)
                .toList();

        assertThat(names).contains("com.ranikunlabs.platform.core.PlatformCoreApplication");
        assertThat(names).noneMatch(name -> name.startsWith("com.ranikunlabs.platform.executionunit"));
    }
}
