package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link CredentialPort}의 DynamoDB 구현(YOU-CORE 항목 6). 계약 §3.10 보충 자격증명 확인.
 *
 * <p>모든 분기에서 같은 일을 한다. ConsistentRead GetItem 정확히 3회(로그인 ID, 자격증명, 실패 카운터), {@code matches} 정확히 1회다.
 * 로그인 ID가 없거나, 비밀번호 자격증명이 없거나, loginId가 어긋나면 더미 해시와 비교하고 더미 계정에 실패를 기록한다.
 * 그래서 계정 존재 여부가 응답 시간이나 호출 횟수로 드러나지 않는다. 입력 길이 위반(빈 값, 비밀번호 72바이트 초과)은 조회 전에 거부한다.
 *
 * <p>계정별 연속 실패 제한(RPL-446, Owner 승인 범위): 실패 {@code failureLimit}회가 쌓이면 {@code lockoutSeconds}초 동안 잠근다.
 * 잠금 중에는 맞는 비밀번호도 거부하지만 응답은 일반 실패와 같다(401). 성공하면 카운터를 0으로 되돌린다.
 * 실패 기록은 조건부 SET(카운터가 읽은 값과 같을 때만)으로 쓰고, 어긋나면 다시 읽어 최대 {@link #MAX_RECORD_ATTEMPTS}회 재시도한다.
 * 재시도가 모두 어긋나면 기록하지 않고 저장소 장애(503)로 끝낸다(카운터를 건너뛰어 제한을 우회하지 않는다).
 *
 * <p>ACTIVE 확인은 여기서 하지 않는다. Use Case가 ConsistentRead로 account-status를 읽어 판정한다.
 * 저장소 장애는 503에 해당하는 {@link AccountStatusStoreException}으로 던지고, 잘못된 자격증명으로 숨기지 않는다.
 */
public class DynamoCredentialAdapter implements CredentialPort {

    private static final Logger log = LoggerFactory.getLogger(DynamoCredentialAdapter.class);
    static final int MAX_LOGIN_ID_LENGTH = 255;
    static final int MAX_PASSWORD_BYTES = 72;
    /** 실패 카운터 행의 정렬 키. 계정 행(pk = ACCT#id) 옆에 둔다. */
    static final String FAILURE_SK = "LOGINFAIL";
    /** 실패 카운터 행 TTL(마지막 실패 뒤 1일). */
    static final long FAILURE_ROW_TTL_SECONDS = 86_400;
    /** 실패 기록의 조건부 쓰기 재시도 상한. 넘으면 기록하지 않고 장애로 끝낸다. */
    static final int MAX_RECORD_ATTEMPTS = 5;
    /** 계정이 없을 때 조회할 자리 계정. 실제 계정과 겹치지 않도록 무작위로 만든다. */
    private static final UUID DUMMY_ACCOUNT = SecureTokenGenerator.uuidV4();

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final PasswordEncoder encoder;
    private final String dummyHash;
    private final Clock clock;
    private final int failureLimit;
    private final long lockoutSeconds;

    /**
     * @param encoder 운영에서는 cost 10 BCrypt를 넣는다. 더미 해시도 같은 encoder로 만들어 비용을 맞춘다.
     * @param failureLimit 연속 실패 상한(기본 10). 1 이상이어야 한다. 0이면 제한이 없어 우회 경로가 되므로 거부한다.
     * @param lockoutSeconds 상한에 닿은 뒤 잠금 시간(기본 900). 1 이상이어야 한다.
     */
    public DynamoCredentialAdapter(DynamoDbClient dynamo, String identityTable, PasswordEncoder encoder,
                                   Clock clock, int failureLimit, long lockoutSeconds) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.encoder = Objects.requireNonNull(encoder);
        this.clock = Objects.requireNonNull(clock);
        if (failureLimit < 1 || lockoutSeconds < 1) {
            throw new IllegalArgumentException("login failure limit and lockout seconds must be positive");
        }
        this.failureLimit = failureLimit;
        this.lockoutSeconds = lockoutSeconds;
        this.dummyHash = encoder.encode(SecureTokenGenerator.urlToken());
    }

    @Override
    public AuthenticatedIdentity authenticate(String loginId, String password) throws InvalidCredentialsException {
        if (!wellFormed(loginId, password)) {
            throw new InvalidCredentialsException();
        }
        Map<String, AttributeValue> login = getItem("LOGIN#" + loginId, "OWNER");
        UUID candidate = login.isEmpty() ? DUMMY_ACCOUNT : parseAccountId(login);
        Map<String, AttributeValue> credential = getItem("ACCT#" + candidate, "CRED#PASSWORD");
        FailureState state = readFailureState(candidate);

        boolean matched = !login.isEmpty() && !credential.isEmpty() && loginId.equals(optionalString(credential, "loginId"));
        String hash = matched ? requiredString(credential, "passwordHash") : dummyHash;
        // 잠금 여부와 관계없이 모든 분기에서 정확히 1회 호출한다(잠금 중에도 응답 시간이 같아야 한다).
        boolean passwordOk = encoder.matches(password, hash);
        long now = clock.instant().getEpochSecond();
        if (matched && passwordOk && !state.locked(now)) {
            if (state.count() != 0 || state.lockedUntil() != 0) {
                resetFailures(candidate);
            }
            return new AuthenticatedIdentity(candidate, loginId);
        }
        recordFailure(candidate, state, now);
        // loginId는 개인정보라서 기록하지 않는다. 잠금 여부·실패 이유는 외부에서 구분할 수 없다.
        log.warn("Identity login failed");
        throw new InvalidCredentialsException();
    }

    private static boolean wellFormed(String loginId, String password) {
        if (loginId == null || loginId.isBlank() || loginId.length() > MAX_LOGIN_ID_LENGTH) {
            return false;
        }
        return password != null && !password.isEmpty()
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }

    /** 실패 기록. 잠금이 풀린 뒤의 첫 실패는 카운터를 1부터 다시 센다. */
    private void recordFailure(UUID account, FailureState read, long now) {
        FailureState current = read;
        for (int attempt = 0; attempt < MAX_RECORD_ATTEMPTS; attempt++) {
            if (attempt > 0) {
                current = readFailureState(account);
            }
            long nextCount;
            long nextLockedUntil;
            if (current.lockExpired(now)) {
                nextCount = 1;
                nextLockedUntil = 0;
            } else {
                nextCount = current.count() + 1;
                // 이미 잠겨 있으면 잠금 시각을 늘리지 않는다(재시도·계속된 실패로 잠금이 길어지지 않는다).
                nextLockedUntil = current.lockedUntil() > 0 ? current.lockedUntil()
                        : (nextCount >= failureLimit ? now + lockoutSeconds : 0);
            }
            if (writeFailureState(account, current.count(), nextCount, nextLockedUntil, now)) {
                return;
            }
        }
        throw new AccountStatusStoreException("login failure record kept conflicting", new IllegalStateException("conflict"));
    }

    /** 카운터가 읽은 값과 같을 때만 쓴다. 어긋나면 false(다른 실패가 먼저 기록했다). */
    private boolean writeFailureState(UUID account, long expectedCount, long nextCount, long nextLockedUntil, long now) {
        // 카운터 행이 없으면(읽은 값 0) 행이 없어야 하고, 있으면 읽은 값과 같아야 한다.
        String condition = expectedCount == 0
                ? "attribute_not_exists(#fc) OR #fc = :expected"
                : "#fc = :expected";
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s("ACCT#" + account), "sk", s(FAILURE_SK)))
                    .updateExpression("SET #fc = :next, #lu = :until, #ttl = :ttl")
                    .conditionExpression(condition)
                    .expressionAttributeNames(Map.of("#fc", "failCount", "#lu", "lockedUntil", "#ttl", "ttl"))
                    .expressionAttributeValues(Map.of(
                            ":expected", n(expectedCount), ":next", n(nextCount),
                            ":until", n(nextLockedUntil), ":ttl", n(now + FAILURE_ROW_TTL_SECONDS)))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException raced) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("login failure record write failed", failure);
        }
    }

    /** 성공하면 카운터를 되돌린다. 잠금 중에는 호출되지 않는다. */
    private void resetFailures(UUID account) {
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s("ACCT#" + account), "sk", s(FAILURE_SK)))
                    .updateExpression("SET #fc = :zero, #lu = :zero")
                    .expressionAttributeNames(Map.of("#fc", "failCount", "#lu", "lockedUntil"))
                    .expressionAttributeValues(Map.of(":zero", n(0)))
                    .build());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("login failure reset failed", failure);
        }
    }

    private FailureState readFailureState(UUID account) {
        Map<String, AttributeValue> row = getItem("ACCT#" + account, FAILURE_SK);
        return new FailureState(numberOrZero(row, "failCount"), numberOrZero(row, "lockedUntil"));
    }

    /** 읽은 카운터 값. count는 연속 실패 수, lockedUntil은 잠금 해제 시각(epoch seconds, 0이면 잠기지 않음). */
    private record FailureState(long count, long lockedUntil) {
        boolean locked(long now) {
            return lockedUntil > now;
        }

        boolean lockExpired(long now) {
            return lockedUntil > 0 && lockedUntil <= now;
        }
    }

    private Map<String, AttributeValue> getItem(String partitionKey, String sortKey) {
        try {
            Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", s(partitionKey), "sk", s(sortKey)))
                    .consistentRead(true)
                    .build()).item();
            return item == null ? Map.of() : item;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("credential lookup failed", failure);
        }
    }

    private static long numberOrZero(Map<String, AttributeValue> row, String name) {
        AttributeValue value = row.get(name);
        if (value == null || value.n() == null) {
            return 0;
        }
        try {
            return Long.parseLong(value.n());
        } catch (NumberFormatException malformed) {
            throw new AccountStatusStoreException("login failure counter is malformed", malformed);
        }
    }

    private static UUID parseAccountId(Map<String, AttributeValue> login) {
        try {
            return UUID.fromString(requiredString(login, "accountId"));
        } catch (IllegalArgumentException malformed) {
            throw new AccountStatusStoreException("login item has a malformed accountId", malformed);
        }
    }

    private static String requiredString(Map<String, AttributeValue> item, String name) {
        String value = optionalString(item, name);
        if (value == null) {
            throw new AccountStatusStoreException("identity item is missing " + name, null);
        }
        return value;
    }

    private static String optionalString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
