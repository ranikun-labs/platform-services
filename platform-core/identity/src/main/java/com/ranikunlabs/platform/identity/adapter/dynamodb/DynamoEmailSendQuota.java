package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Objects;

/** {@link EmailSendQuota}의 DynamoDB 구현. 행: pk {@code EMAIL#<색인>}, sk {@code CODESENDS}(전체)·{@code NOTICESENDS}(가입 안내). */
public class DynamoEmailSendQuota implements EmailSendQuota {

    static final String SEND_SK = "CODESENDS";
    static final String NOTICE_SK = "NOTICESENDS";

    private final DynamoEmailWindowCounter counter;
    private final Clock clock;
    private final int limit;

    public DynamoEmailSendQuota(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, Clock clock, int limit) {
        this(dynamo, identityTable, emailKeyer, clock, limit, SEND_SK);
    }

    private DynamoEmailSendQuota(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, Clock clock, int limit,
                                 String sortKey) {
        if (limit < 1) {
            throw new IllegalArgumentException("email send limit must be positive");
        }
        this.counter = new DynamoEmailWindowCounter(dynamo, identityTable, emailKeyer, sortKey);
        this.clock = Objects.requireNonNull(clock);
        this.limit = limit;
    }

    /** 가입 안내 메일의 한도(RPL-621). 안내 한도를 통과한 경우에만 전체 한도에서 한 통을 예약한다. */
    public static EmailSendQuota signupNotice(DynamoDbClient dynamo, String identityTable, EmailIndexKeyer emailKeyer, Clock clock,
                                              EmailSendQuota total) {
        Objects.requireNonNull(total);
        var notices = new DynamoEmailSendQuota(dynamo, identityTable, emailKeyer, clock, SIGNUP_NOTICE_LIMIT, NOTICE_SK);
        return email -> notices.reserve(email) && total.reserve(email);
    }

    @Override
    public boolean reserve(String normalizedEmail) {
        return counter.reserve(normalizedEmail, clock.instant().getEpochSecond(), limit, WINDOW_SECONDS);
    }
}
