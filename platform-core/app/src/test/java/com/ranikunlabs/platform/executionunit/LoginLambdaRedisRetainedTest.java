package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.core.PlatformCoreApplication;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.context.ActiveProfiles;

/**
 * The execution units drop Redis; the login {@code lambda} profile must not. Same settings as
 * PlatformCoreDynamoStoreLambdaProfileTest, no Redis or DynamoDB call is made.
 */
@SpringBootTest(
        classes = PlatformCoreApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff",
                "platform.identity.account-status.clock-skew-seconds=30",
                "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
        })
@ActiveProfiles("lambda")
class LoginLambdaRedisRetainedTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private HealthEndpoint healthEndpoint;

    @Test
    void loginLambdaStillHasItsRedisConnection() {
        assertThat(context.getBeanNamesForType(RedisConnectionFactory.class)).isNotEmpty();
    }

    /**
     * The login Lambda runs with store=dynamodb and no PLATFORM_IDENTITY_REDIS_HOST, so a Redis probe can only fail.
     * The Redis connection stays, but its health check must not report the unit DOWN (503).
     */
    @Test
    void loginLambdaHealthIsUpWithoutAReachableRedis() {
        assertThat(healthEndpoint.health().getStatus())
                .as("health components: %s", healthEndpoint.health())
                .isEqualTo(Status.UP);
    }
}
