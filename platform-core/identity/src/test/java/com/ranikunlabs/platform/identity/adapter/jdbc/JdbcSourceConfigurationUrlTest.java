package com.ranikunlabs.platform.identity.adapter.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel;
import org.junit.jupiter.api.Test;

/** RPL-565: 원천 주소는 접속 대상을 바꿀 수 없는 형식만 받는다. 거절은 접속 전에 일어나고 메시지에 주소가 없다. */
class JdbcSourceConfigurationUrlTest {

    private static JdbcSourceConfiguration config(String url) {
        return new JdbcSourceConfiguration("probe-source", ReconciliationModel.SourceKind.TARGET_IDENTITY, url, "reader",
                "not-a-real-password".toCharArray());
    }

    @Test
    void rejectsQueriesThatChangeTheConnectionTargetOrHaveNoHostOrDatabase() {
        String[] rejected = {
                "jdbc:postgresql://?service=live",
                "jdbc:postgresql://localhost/source?PGDBNAME=other",
                "jdbc:postgresql://localhost/source?pgdbname=other",
                "jdbc:postgresql://localhost/source?PGHOST=db.example.test",
                "jdbc:postgresql://localhost/source?hostaddr=10.0.0.5",
                "jdbc:postgresql://localhost/source?service=live",
                "jdbc:postgresql://localhost/source?ApplicationName=x&PGPORT=1",
                "jdbc:postgresql://localhost/source?%70gdbname=other",
                "jdbc:postgresql://localhost/source?ApplicationName=x%26PGDBNAME%3Dother",
                "jdbc:postgresql://localhost/?ApplicationName=x",
                "jdbc:postgresql://h1,h2/db",
                "jdbc:postgresql://localhost/db;x",
                "jdbc:postgresql://localhost/source?sslmode=require;PGDBNAME=other",
                "jdbc:postgresql://localhost/source?sslmode=require?PGDBNAME=other",
                "jdbc:postgresql://localhost/source?sslmode=require%20",
                "jdbc:postgresql://localhost/source?sslmode=require#x",
                "jdbc:postgresql://localhost/source?ApplicationName=a b",
                "jdbc:postgresql://localhost/source?loggerLevel=OFF",
        };
        for (String url : rejected) {
            assertThatThrownBy(() -> config(url))
                    .isInstanceOf(IllegalArgumentException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("localhost").doesNotContain("source")
                            .doesNotContain("other").doesNotContain("service=").doesNotContain("PGDBNAME"));
        }
    }

    @Test
    void acceptsTheQueriesTheToolActuallyUses() {
        assertThat(config("jdbc:postgresql://host/db?sslmode=require").jdbcUrl()).endsWith("?sslmode=require");
        assertThat(config("jdbc:postgresql://127.0.0.1:54329/postgres?ApplicationName=rpl565-probe").jdbcUrl())
                .contains("ApplicationName=");
        assertThat(config("jdbc:postgresql://[::1]:5432/db").jdbcUrl()).isEqualTo("jdbc:postgresql://[::1]:5432/db");
    }

    @Test
    void acceptsSslRootCertPathOnlyAndSslModeIsNotValueChecked() {
        assertThat(config("jdbc:postgresql://host/db?sslmode=verify-full&sslrootcert=/opt/ca/root.crt").jdbcUrl())
                .contains("sslrootcert=/opt/ca/root.crt");
        assertThat(config("jdbc:postgresql://host/db?SSLROOTCERT=/opt/ca/root.crt").jdbcUrl())
                .contains("SSLROOTCERT=");
        assertThat(config("jdbc:postgresql://host/db?sslmode=require").jdbcUrl()).endsWith("?sslmode=require");
    }

    @Test
    void fingerprintIgnoresAllowedQueriesButTellsDatabasesApart() {
        String plain = config("jdbc:postgresql://localhost:5432/source").sourceFingerprint();
        assertThat(config("jdbc:postgresql://localhost:5432/source?ApplicationName=other").sourceFingerprint())
                .isEqualTo(plain);
        assertThat(config("jdbc:postgresql://localhost:5432/source2").sourceFingerprint()).isNotEqualTo(plain);
        assertThat(plain).matches("[0-9a-f]{16}");
    }
}
