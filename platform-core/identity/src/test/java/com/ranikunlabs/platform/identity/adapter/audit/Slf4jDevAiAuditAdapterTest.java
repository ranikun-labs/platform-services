package com.ranikunlabs.platform.identity.adapter.audit;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class Slf4jDevAiAuditAdapterTest {

    private static final UUID ACCOUNT_ID = UUID.fromString("3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b");

    private Logger auditLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        auditLogger = (Logger) LoggerFactory.getLogger(Slf4jDevAiAuditAdapter.LOGGER_NAME);
        auditLogger.setLevel(Level.INFO);
        logs = new ListAppender<>();
        logs.start();
        auditLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        auditLogger.detachAppender(logs);
        auditLogger.setLevel(null);
    }

    @Test
    void logLineNeverContainsRawAccountId() {
        new Slf4jDevAiAuditAdapter().record("GRANT", ACCOUNT_ID, "COMPLETED", null);

        List<ILoggingEvent> events = logs.list;
        assertThat(events).hasSize(1);
        String line = events.get(0).getFormattedMessage();

        assertThat(line).doesNotContain(ACCOUNT_ID.toString());
        assertThat(line).doesNotContain(ACCOUNT_ID.toString().replace("-", ""));
        assertThat(line).doesNotContain(ACCOUNT_ID.toString().toUpperCase());
    }

    @Test
    void logLineAppendsOperatorLastAndDashWhenThereIsNoOperator() {
        Slf4jDevAiAuditAdapter adapter = new Slf4jDevAiAuditAdapter();
        adapter.record("GRANT", ACCOUNT_ID, "COMPLETED", "arn:aws:sts::123456789012:assumed-role/op/session");
        adapter.record("REVOKE", ACCOUNT_ID, "COMPLETED", null);

        List<ILoggingEvent> events = logs.list;
        assertThat(events.get(0).getFormattedMessage())
                .endsWith(" outcome=COMPLETED operator=arn:aws:sts::123456789012:assumed-role/op/session");
        assertThat(events.get(1).getFormattedMessage()).endsWith(" outcome=COMPLETED operator=-");
    }

    @Test
    void logLineCarriesAccountRefAsTruncatedSha256OfLowercaseCanonicalId() throws Exception {
        new Slf4jDevAiAuditAdapter().record("GRANT", ACCOUNT_ID, "COMPLETED", null);

        String line = logs.list.get(0).getFormattedMessage();
        String expectedRef = expectedAccountRef(ACCOUNT_ID.toString());

        assertThat(expectedRef).hasSize(32).matches("[0-9a-f]{32}");
        assertThat(line).contains("accountRef=" + expectedRef + " ");
    }

    @Test
    void logLineCarriesOperationOutcomeAndFreshOperationIdPerCall() {
        Slf4jDevAiAuditAdapter adapter = new Slf4jDevAiAuditAdapter();
        adapter.record("REVOKE", ACCOUNT_ID, "FAILED", null);
        adapter.record("REVOKE", ACCOUNT_ID, "FAILED", null);

        List<ILoggingEvent> events = logs.list;
        assertThat(events).hasSize(2);
        String first = events.get(0).getFormattedMessage();
        String second = events.get(1).getFormattedMessage();

        assertThat(first).contains("operation=REVOKE").contains("outcome=FAILED");
        String firstOp = extractValue(first, "operationId");
        String secondOp = extractValue(second, "operationId");
        assertThat(UUID.fromString(firstOp)).isNotNull();
        assertThat(UUID.fromString(secondOp)).isNotNull();
        assertThat(firstOp).isNotEqualTo(secondOp);
    }

    private static String extractValue(String line, String key) {
        for (String token : line.split(" ")) {
            if (token.startsWith(key + "=")) {
                return token.substring(key.length() + 1);
            }
        }
        throw new AssertionError("missing " + key + " in: " + line);
    }

    private static String expectedAccountRef(String canonicalId) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalId.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest).substring(0, 32);
    }
}
