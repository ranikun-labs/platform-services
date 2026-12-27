package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.core.PlatformCoreApplication;
import com.ranikunlabs.platform.executionunit.common.ExecutionUnitProfileGuard;
import com.ranikunlabs.platform.executionunit.reclaim.ReclaimExecutionUnitConfiguration;
import com.ranikunlabs.platform.executionunit.sharedai.SharedAiExecutionUnitConfiguration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

class ExecutionUnitProfileGuardTest {

    @Test
    void allowsASingleRuntimeProfile() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("lambda-shared-ai");

        assertThatCode(() -> new ExecutionUnitProfileGuard().postProcessEnvironment(env, null))
                .doesNotThrowAnyException();
    }

    @Test
    void allowsNoRuntimeProfile() {
        MockEnvironment env = new MockEnvironment();

        assertThatCode(() -> new ExecutionUnitProfileGuard().postProcessEnvironment(env, null))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesLambdaCombinedWithSharedAiAtStartup() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(SharedAiExecutionUnitConfiguration.class)
                .web(WebApplicationType.NONE)
                .profiles("lambda", "lambda-shared-ai")
                .run())
                .hasMessageContaining("Mutually exclusive");
    }

    @Test
    void refusesLambdaCombinedWithReclaimAtStartup() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(PlatformCoreApplication.class)
                .web(WebApplicationType.NONE)
                .profiles("lambda", "lambda-reclaim")
                .run())
                .hasMessageContaining("lambda-reclaim");
    }

    @Test
    void refusesSharedAiCombinedWithReclaimAtStartup() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(ReclaimExecutionUnitConfiguration.class)
                .web(WebApplicationType.NONE)
                .profiles("lambda-shared-ai", "lambda-reclaim")
                .run())
                .hasMessageContaining("Mutually exclusive");
    }

    @ParameterizedTest(name = "{0} with profiles {2}")
    @MethodSource("mismatchedUnits")
    void refusesAUnitStartedWithoutItsOwnProfile(Class<?> unit, String required, List<String> profiles) {
        assertThatThrownBy(() -> new SpringApplicationBuilder(unit)
                .web(WebApplicationType.NONE)
                .profiles(profiles.toArray(String[]::new))
                .run())
                .hasStackTraceContaining(unit.getSimpleName() + " requires the active profile '" + required + "'");
    }

    static Stream<Arguments> mismatchedUnits() {
        Class<?> sharedAi = SharedAiExecutionUnitConfiguration.class;
        Class<?> reclaim = ReclaimExecutionUnitConfiguration.class;
        return Stream.of(
                Arguments.of(sharedAi, "lambda-shared-ai", List.of()),
                Arguments.of(sharedAi, "lambda-shared-ai", List.of("lambda")),
                Arguments.of(sharedAi, "lambda-shared-ai", List.of("lambda-reclaim")),
                Arguments.of(reclaim, "lambda-reclaim", List.of()),
                Arguments.of(reclaim, "lambda-reclaim", List.of("lambda")),
                Arguments.of(reclaim, "lambda-reclaim", List.of("lambda-shared-ai")));
    }

    @Test
    void isRegisteredUnderTheCurrentEnvironmentPostProcessorKey() {
        assertThat(SpringFactoriesLoader.forDefaultResourceLocation(getClass().getClassLoader())
                // Spring Boot's own processors need constructor arguments; skip them, only ours matters here.
                .load(EnvironmentPostProcessor.class, (type, name, failure) -> { }))
                .hasAtLeastOneElementOfType(ExecutionUnitProfileGuard.class);
    }
}
