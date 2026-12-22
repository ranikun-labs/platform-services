package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.core.PlatformCoreApplication;
import com.ranikunlabs.platform.executionunit.common.ExecutionUnitProfileGuard;
import com.ranikunlabs.platform.executionunit.reclaim.ReclaimExecutionUnitConfiguration;
import com.ranikunlabs.platform.executionunit.sharedai.SharedAiExecutionUnitConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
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
}
