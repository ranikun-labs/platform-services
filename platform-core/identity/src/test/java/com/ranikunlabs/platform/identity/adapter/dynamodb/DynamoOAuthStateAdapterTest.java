package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort.OAuthState;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Google 로그인 상태값의 1회 소비 규칙(계약 부록 L.3 (b), L.5). 허용된 DynamoDB 동작만으로 돈다. */
class DynamoOAuthStateAdapterTest {

    private static final String IDENTITY = "identity";
    private static final long CREATED = 1_800_000_000L;
    private static final OAuthState STATE = new OAuthState("verifier-1", "nonce-1", "client-42", "uid-1",
            "b".repeat(64), "read write", "c".repeat(64), CREATED + 300);

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
    private final IamBoundedDynamoDb iam = new IamBoundedDynamoDb(db);
    private final DynamoOAuthStateAdapter adapter = new DynamoOAuthStateAdapter(iam.client(), IDENTITY);

    private Map<String, AttributeValue> row(String hash) {
        return db.item(IDENTITY, Map.of("pk", AttributeValue.builder().s("OAUTHSTATE#" + hash).build(),
                "sk", AttributeValue.builder().s("STATE").build()));
    }

    @Test
    void consumeReturnsTheStoredValuesOnceAndMarksTheRowWithoutTheVerifier() {
        adapter.save("h1", STATE);

        assertThat(adapter.consume("h1", CREATED + 5)).contains(STATE);

        assertThat(row("h1")).doesNotContainKey("codeVerifier");
        assertThat(row("h1").get("consumedAt").n()).isEqualTo(Long.toString(CREATED + 5));
        assertThat(iam.used()).containsExactlyInAnyOrder(IamBoundedDynamoDb.PUT, IamBoundedDynamoDb.UPDATE);
    }

    @Test
    void reusedExpiredAndUnknownStatesAreAllRefused() {
        adapter.save("used", STATE);
        assertThat(adapter.consume("used", CREATED)).isPresent();
        assertThat(adapter.consume("used", CREATED + 1)).isEmpty();
        // 첫 소비 시각은 재시도로 바뀌지 않는다.
        assertThat(row("used").get("consumedAt").n()).isEqualTo(Long.toString(CREATED));

        adapter.save("old", STATE);
        assertThat(adapter.consume("old", CREATED + 300)).as("만료 시각과 같으면 만료다").isEmpty();
        assertThat(row("old")).doesNotContainKey("consumedAt");

        assertThat(adapter.consume("missing", CREATED)).isEmpty();
        assertThat(row("missing")).as("없는 상태를 새로 만들지 않는다").isNull();
    }

    @Test
    void webEntryWithoutConsentValuesRoundTrips() {
        OAuthState web = new OAuthState("v", "n", null, null, null, null, "c".repeat(64), CREATED + 300);
        adapter.save("web", web);
        assertThat(adapter.consume("web", CREATED)).contains(web);
    }

    @Test
    void concurrentConsumersHaveExactlyOneWinner() throws Exception {
        adapter.save("race", STATE);
        assertThat(winners(adapter, "race", CREATED + 1)).isEqualTo(1);
    }

    @Test
    void storeFailureIsNeverReportedAsConsumed() {
        DynamoDbClient failing = mock(DynamoDbClient.class);
        when(failing.updateItem(any(UpdateItemRequest.class))).thenThrow(InMemoryDynamoDb.sdkFailure("down"));
        assertThatThrownBy(() -> new DynamoOAuthStateAdapter(failing, IDENTITY).consume("h", CREATED))
                .isInstanceOf(AccountStatusStoreException.class);
    }

    /** 같은 상태값을 동시에 소비해 성공한 수를 센다. 실제 엔진 시험도 함께 쓴다. */
    static long winners(DynamoOAuthStateAdapter adapter, String hash, long now) throws Exception {
        int callers = 16;
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(callers)) {
            List<Future<Optional<OAuthState>>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return adapter.consume(hash, now);
                }));
            }
            start.countDown();
            long won = 0;
            for (var result : results) {
                won += result.get().isPresent() ? 1 : 0;
            }
            return won;
        }
    }
}
