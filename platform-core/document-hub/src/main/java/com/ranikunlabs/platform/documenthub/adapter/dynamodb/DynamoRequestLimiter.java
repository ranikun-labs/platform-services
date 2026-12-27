package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import com.ranikunlabs.platform.documenthub.application.port.RequestLimitExceededException;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits;
import com.ranikunlabs.platform.documenthub.domain.RequestLimits.Quota;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.COUNT;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.SCHEMA_VERSION;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.TTL;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.TYPE;
import static com.ranikunlabs.platform.documenthub.adapter.dynamodb.DocumentHubItems.n;

/**
 * DynamoDB 요청 횟수 제한. 구간마다 항목 하나를 두고, 확인과 증가를 조건부 갱신 한 번으로 한다.
 *
 * <ul>
 *   <li>한도에 닿으면 조건이 실패하므로 횟수도 항목도 늘지 않는다. 동시에 와도 한도를 넘지 않는다.</li>
 *   <li>실패한 조건부 갱신에도 쓰기 비용이 든다. 한도에 닿은 구간은 서버 메모리에 적어 두고, 구간이 끝날 때까지 표를 부르지 않고
 *       거절한다. 구간 안에서 횟수는 줄지 않으므로 이 거절은 틀리지 않는다.</li>
 *   <li>응답을 잃으면 한 요청이 두 번 세질 수 있다. 덜 세는 일은 없다.</li>
 *   <li>구간은 서버 시각으로 정한다. {@code ttl}은 청소에만 쓴다.</li>
 * </ul>
 */
public final class DynamoRequestLimiter implements RequestLimiter {

    private static final Logger log = LoggerFactory.getLogger(DynamoRequestLimiter.class);

    /** 모든 요청이 기다리는 호출이라 SDK 기본값보다 짧게 끊는다. SDK의 재시도까지 포함한 시간이다. */
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    /** 기억할 구간 수. 넘으면 오래된 것부터 잊고, 잊은 구간은 표에서 다시 확인한다. */
    private static final int MAX_FULL_PERIODS = 10_000;

    private final DynamoDbClient client;
    private final String tableName;
    private final RequestLimits limits;
    private final Clock clock;
    private final Set<Map<String, AttributeValue>> fullPeriods =
            Collections.synchronizedSet(Collections.newSetFromMap(new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Map<String, AttributeValue>, Boolean> eldest) {
                    return size() > MAX_FULL_PERIODS;
                }
            }));

    public DynamoRequestLimiter(DynamoDbClient client, String tableName, RequestLimits limits, Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.tableName = Objects.requireNonNull(tableName, "tableName");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void acquire(AccountId accountId, RequestKind kind) {
        Instant now = clock.instant();
        List<Counter> counters = limits.quotasOf(kind).stream()
                .map(quota -> Counter.at(accountId, kind, quota, now)).toList();
        // 하루 한도에 닿았으면 분당 횟수도 세지 않는다. 긴 구간부터 봐서 실제로 풀리는 시각을 알려 준다.
        for (Counter counter : counters.reversed()) {
            if (fullPeriods.contains(counter.key())) {
                throw exceeded(counter, now);
            }
        }
        for (Counter counter : counters) {
            if (!increment(counter)) {
                fullPeriods.add(counter.key());
                throw exceeded(counter, now);
            }
        }
    }

    private record Counter(Map<String, AttributeValue> key, int maxRequests, long endsAt) {

        static Counter at(AccountId accountId, RequestKind kind, Quota quota, Instant now) {
            long start = quota.period().startOf(now.getEpochSecond());
            return new Counter(DocumentHubItems.requestCountKey(accountId, kind, quota.period(), start),
                    quota.maxRequests(), start + quota.period().seconds());
        }
    }

    /** @return 한도에 이미 닿아 있어 세지 않았으면 false */
    private boolean increment(Counter counter) {
        try {
            client.updateItem(request -> request.tableName(tableName).key(counter.key())
                    .updateExpression("ADD #count :one SET #type = :type, #schema = :schema, #ttl = :ttl")
                    .conditionExpression("attribute_not_exists(#count) OR #count < :max")
                    .expressionAttributeNames(Map.of("#count", COUNT, "#type", TYPE, "#schema", SCHEMA_VERSION,
                            "#ttl", TTL))
                    .expressionAttributeValues(Map.of(":one", n(1), ":max", n(counter.maxRequests()),
                            ":type", DocumentHubItems.s(DocumentHubItems.Type.RL.name()),
                            ":schema", n(DocumentHubItems.CURRENT_SCHEMA_VERSION),
                            ":ttl", n(DocumentHubItems.requestCountTtl(counter.endsAt()))))
                    .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                    .overrideConfiguration(override -> override.apiCallTimeout(TIMEOUT)));
            return true;
        } catch (ConditionalCheckFailedException refused) {
            requireFull(refused.item(), counter);
            return false;
        } catch (SdkException failure) {
            log.warn("DOCUMENT_HUB_REQUEST_COUNT_FAILED {}", failure.getClass().getSimpleName());
            throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
        }
    }

    /** 조건은 횟수가 숫자가 아닐 때도 실패한다. 실제로 한도에 닿았을 때만 한도를 넘었다고 답한다. */
    private static void requireFull(Map<String, AttributeValue> item, Counter counter) {
        try {
            new ItemAttributes(item, DocumentHubItems.Type.RL).number(COUNT, counter.maxRequests());
        } catch (CorruptItemException corrupt) {
            log.error("DOCUMENT_HUB_ITEM_CORRUPT {}", corrupt.getMessage());
            throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
        }
    }

    private static RequestLimitExceededException exceeded(Counter counter, Instant now) {
        long millisLeft = Instant.ofEpochSecond(counter.endsAt()).toEpochMilli() - now.toEpochMilli();
        return new RequestLimitExceededException(Math.max(1, Math.ceilDiv(millisLeft, 1000L)));
    }
}
