package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Objects;

/** {@link EmailSendQuota}의 DynamoDB 구현. 행: pk {@code EMAIL#<색인>}, sk {@code CODESENDS}. */
public class DynamoEmailSendQuota implements EmailSendQuota {

    static final String SEND_SK = "CODESENDS";

    private final DynamoEmailWindowCounter counter;
    private final Clock clock;
    private final int limit;

    public DynamoEmailSendQuota(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, Clock clock, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("email send limit must be positive");
        }
        this.counter = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, SEND_SK);
        this.clock = Objects.requireNonNull(clock);
        this.limit = limit;
    }

    @Override
    public boolean reserve(String normalizedEmail) {
        return counter.reserve(normalizedEmail, clock.instant().getEpochSecond(), limit, WINDOW_SECONDS);
    }
}
