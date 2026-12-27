package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 원천 시험 서버 URL 거절 규칙. 데이터베이스에 접속하지 않으므로 Docker 없이 돈다. */
class PostgresSourceFixtureTest {

    @Test
    void acceptsOnlySingleLocalHostUrlsAndNormalizesThemWithoutDatabaseName() {
        assertThat(PostgresSourceFixture.localBaseUrl("jdbc:postgresql://localhost:5432/postgres"))
                .isEqualTo("jdbc:postgresql://localhost:5432/");
        assertThat(PostgresSourceFixture.localBaseUrl("jdbc:postgresql://127.0.0.1/postgres"))
                .isEqualTo("jdbc:postgresql://127.0.0.1/");
        assertThat(PostgresSourceFixture.localBaseUrl("jdbc:postgresql://[::1]:54329/postgres"))
                .isEqualTo("jdbc:postgresql://[::1]:54329/");
    }

    @Test
    void rejectsAnyNonLocalOrBypassingUrlBeforeConnecting() {
        String[] rejected = {
                "jdbc:postgresql://db.example.test:5432/postgres",
                "jdbc:postgresql://10.0.0.5:5432/postgres",
                "jdbc:postgresql://localhost.example.test/postgres",
                "jdbc:postgresql://LOCALHOST.example.test/postgres",
                "jdbc:postgresql://localhost,db.example.test:5432/postgres",
                "jdbc:postgresql://localhost:5432,db.example.test:5432/postgres",
                "jdbc:postgresql://localhost:5432/postgres?hostaddr=10.0.0.5",
                "jdbc:postgresql://127.0.0.1/postgres?host=db.example.test",
                "jdbc:postgresql://user:secret@localhost:5432/postgres",
                "jdbc:postgresql://localhost/",
                "jdbc:postgresql:///postgres",
                "jdbc:postgresql://localhost:5432/postgres;drop",
                "jdbc:mysql://localhost:3306/postgres",
        };
        for (String url : rejected) {
            assertThatThrownBy(() -> PostgresSourceFixture.localBaseUrl(url))
                    .isInstanceOf(IllegalStateException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(url).doesNotContain("secret"));
        }
    }
}
