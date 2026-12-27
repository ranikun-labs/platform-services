package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ranikunlabs.platform.executionunit.sharedai.SharedAiExecutionUnitConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/** Starts the Shared AI unit with no Identity, DB, Redis, or OpenAI environment values at all. */
@SpringBootTest(classes = SharedAiExecutionUnitConfiguration.class, webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        // A closed port: a Redis that happens to run on the developer machine must not hide a Redis dependency.
        properties = {"spring.data.redis.host=127.0.0.1", "spring.data.redis.port=9"})
@AutoConfigureMockMvc
@ActiveProfiles("lambda-shared-ai")
class SharedAiExecutionUnitStartupTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void reportsHealthUpWithoutRedis() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"status\":\"UP\"}"));
    }

    @Test
    void startsWithoutIdentityDataSourceRedisOrModelProvider() {
        ExecutionUnitBeanAssertions.assertNoIdentityDataSourceRedisOrModelProvider(context);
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
