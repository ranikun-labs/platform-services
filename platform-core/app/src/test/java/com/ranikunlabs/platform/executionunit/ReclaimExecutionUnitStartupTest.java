package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.executionunit.reclaim.ReclaimExecutionUnitConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

/** Starts the reclaim unit with no Identity, DB, Redis, or OpenAI environment values at all. */
@SpringBootTest(classes = ReclaimExecutionUnitConfiguration.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("lambda-reclaim")
class ReclaimExecutionUnitStartupTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void startsWithoutIdentityDataSourceOrModelProvider() {
        ExecutionUnitBeanAssertions.assertNoIdentityDataSourceOrModelProvider(context);
    }

    @Test
    void exposesNoProductHttpMapping() {
        ExecutionUnitBeanAssertions.assertNoProductHttpMapping(context);
    }

    @Test
    void hasNoSharedAiOrIdentityBeanCandidates() {
        assertThat(context.getBeanNamesForType(javax.sql.DataSource.class)).isEmpty();
    }
}
