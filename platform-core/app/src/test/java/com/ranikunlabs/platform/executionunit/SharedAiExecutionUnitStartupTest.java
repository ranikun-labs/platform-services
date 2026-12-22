package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.executionunit.sharedai.SharedAiExecutionUnitConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

/** Starts the Shared AI unit with no Identity, DB, Redis, or OpenAI environment values at all. */
@SpringBootTest(classes = SharedAiExecutionUnitConfiguration.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("lambda-shared-ai")
class SharedAiExecutionUnitStartupTest {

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
    void doesNotLoadTheRelationalAutoConfigurationOrContainIdentityStore() {
        assertThat(context.getBeanNamesForType(javax.sql.DataSource.class)).isEmpty();
        assertThat(context.getBeanNamesForType(jakarta.persistence.EntityManagerFactory.class)).isEmpty();
    }
}
