package com.ranikunlabs.platform.executionunit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.yaml.snakeyaml.Yaml;

/**
 * Pins the execution-unit profile files to the lambda profile so the relational exclusion list cannot drift.
 * The units exclude Redis on top of that list; the lambda profile itself keeps Redis because login uses it.
 * Reads the YAML files as plain maps. No Spring context is started.
 */
class ExecutionUnitCommonConfigTest {

    @Test
    void autoconfigurationExclusionsAreTheLambdaProfileListPlusEveryRedisAutoConfiguration() {
        List<String> lambda = excludeList(load("application-lambda.yml"));
        List<String> common = excludeList(load("execution-unit-common.yml"));

        assertThat(lambda).isNotEmpty();
        assertThat(common).doesNotHaveDuplicates().containsAll(lambda);
        // The only allowed additions are the Redis ones, and all of them: a Redis auto-configuration that a later
        // Spring Boot version adds or renames fails here instead of turning the unit health check to DOWN.
        assertThat(common.stream().filter(name -> !lambda.contains(name)).toList())
                .isNotEmpty()
                .containsExactlyInAnyOrderElementsOf(redisAutoConfigurationsOnTheClasspath());
    }

    @Test
    void lambdaProfileKeepsRedisForLogin() {
        assertThat(excludeList(load("application-lambda.yml"))).noneMatch(name -> name.contains(".redis."));
    }

    @Test
    void commonFileKeepsTheSingleContextSettingsOfTheLambdaProfile() {
        Map<String, Object> common = load("execution-unit-common.yml");

        assertThat(path(common, "server", "port")).isEqualTo(0);
        assertThat(path(common, "management", "endpoints", "web", "exposure", "include")).isEqualTo("health");
        assertThat(path(common, "management", "server")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsKey("port");
        assertThat(path(common, "management", "server", "port")).isNull();
        assertThat(path(common, "management", "endpoint", "health", "show-details")).isEqualTo("never");
    }

    @Test
    void bothUnitProfilesImportOnlyTheCommonFileAndDoNotRedefineExclusions() {
        for (String profile : List.of("application-lambda-shared-ai.yml", "application-lambda-reclaim.yml")) {
            Map<String, Object> doc = load(profile);

            assertThat(path(doc, "spring", "config", "import")).isEqualTo("classpath:execution-unit-common.yml");
            assertThat(path(doc, "spring", "autoconfigure")).as(profile).isNull();
        }
    }

    private static List<String> redisAutoConfigurationsOnTheClasspath() {
        return ImportCandidates.load(AutoConfiguration.class, ExecutionUnitCommonConfigTest.class.getClassLoader())
                .getCandidates().stream()
                .filter(name -> name.startsWith("org.springframework.boot.data.redis."))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static List<String> excludeList(Map<String, Object> doc) {
        return (List<String>) path(doc, "spring", "autoconfigure", "exclude");
    }

    private static Object path(Map<String, Object> root, String... keys) {
        Object current = root;
        for (String key : keys) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String resource) {
        try (InputStream in = ExecutionUnitCommonConfigTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new Yaml().load(in);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
