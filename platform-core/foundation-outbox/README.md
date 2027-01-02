# foundation-outbox

업무 쓰기와 "이벤트를 발행해야 한다"는 기록을 같은 트랜잭션에 남기고, 릴레이가 나중에 그 기록을 발행하는 공통 Outbox 라이브러리다.
Notification(RPL-579)과 이후 제품 서비스가 같은 규칙을 재구현하지 않도록 저장소 중립 계약과 TCK를 한 곳에 둔다.

이 모듈은 라이브러리다. 런타임 연결, Lambda·SQS 배포, 인프라, DB 마이그레이션은 포함하지 않는다.

## 구성

| 종류 | 타입 | 역할 |
|---|---|---|
| 모델 | `OutboxEvent` | eventId·eventType·partitionKey·payload·createdAt. eventId는 생성 시 정하고 바꾸지 않는다 |
| 모델 | `OutboxPolicy` | maxAttempts, backoff 목록, leaseDuration. 모든 값은 호출자가 명시한다(기본값 없음) |
| 기록 포트 | `OutboxAppendPort<T>` | `stage(T tx, event)`: 호출자 트랜잭션에 추가만 한다. `appendIdempotent(event)`: 단독 idempotent 기록 |
| 릴레이 포트 | `OutboxRelayPort` | `claimDue`, `markPublished`, `markFailed`, `find` |
| 결과 | `AppendOutcome`, `FailureOutcome`, `ClaimedEvent` | 재기록 결과, 실패 결과(재시도 예정·DEAD·임대 상실), 임대 증표(fence 포함) |
| 어댑터 | `InMemoryOutboxAdapter` | 기준 구현. 운영용 아님 |
| 어댑터 | `dynamodb.DynamoOutboxAdapter` | `foundation-dynamo`의 `DynamoTransactions`로 조건부 쓰기 |
| 시험 | `testkit.OutboxContractSuite` (testFixtures) | 모든 어댑터가 상속해 통과해야 하는 TCK |

## 사용 방식

```java
// 1) 업무 쓰기와 같은 트랜잭션에 기록한다 (DynamoDB 예)
List<TransactWriteItem> tx = new ArrayList<>();
tx.add(businessPut);                       // 업무 항목
outbox.stage(tx, new OutboxEvent(id, "notification.requested", partitionKey, payloadJson, now));
new DynamoTransactions(client, 0).execute(tx, UUID.randomUUID().toString()); // Committed 또는 ConditionFailed(index)

// 2) 실행기(relay). 건을 한 건씩 임대해 발행하고, 건마다 완료 또는 실패를 기록한다.
OutboxRelayRunner runner = new OutboxRelayRunner(
        relayPort,                       // OutboxRelayPort (DynamoOutboxAdapter 등)
        event -> publishToQueue(event),  // OutboxPublisher: 결과를 Published·RetryableFailure·PermanentFailure로 돌려준다
        Clock.systemUTC()::instant,      // 시계는 주입한다(Supplier<Instant>)
        Duration.ofSeconds(50),          // 호출 기한: 이 시간이 지나면 새 임대를 하지 않는다
        Duration.ofSeconds(5));          // 임대 여유: 새 임대의 남은 시간이 이보다 짧으면 설정 오류다
OutboxRelayRunner.RunSummary summary = runner.runOnce(50, "relay-1");
```

릴레이 시간 조건(운영자가 지켜야 한다):

- 묶음 크기 × 건당 발행 시간 < leaseDuration. 임대가 발행 도중 만료되면 다른 릴레이가 같은 건을 다시 집는다.
- leaseDuration은 릴레이 간 최대 시계 차이보다 충분히 커야 한다. 시계가 어긋나면 살아 있는 임대를 만료로 볼 수 있다.
- 두 조건을 어기면 중복 발행이 늘어난다(정확성은 소비자 멱등성이 지킨다).
- 실행이 `Error`로 끝나면 `runOnce`는 요약을 돌려주지 않는다. 요약 없이 예외가 전달되며, 그 건만 실패가 기록된다.
- 호출 기한(callDeadline)은 임대 시간(leaseDuration)보다 짧아야 한다. 기한 이후에 끝난 발행의 실패 시각은 기한과 현재 시각 중 늦은 쪽이다.

## 상태와 전이

- `PENDING` → claim → `LEASED`(attempt+1, fence+1, 임대 만료 = now + leaseDuration)
- `LEASED` → markPublished(fence 일치) → `PUBLISHED`
- `LEASED` → markFailed(fence 일치, attempt < maxAttempts) → `RETRY_WAIT`(dueAt = now + backoff[attempt-1], 마지막 값 반복) → claim → `LEASED`
- `LEASED` → markFailed(attempt ≥ maxAttempts) 또는 임대 만료 후 claim 시 attempt ≥ maxAttempts → `DEAD`(마지막 오류 문구는 실패 때 reason으로 고치고, claim 경로에서는 그대로 둔다)
- `DEAD` → requeueDead(세대 일치) → `PENDING`(attempt = 0, fence+1, 마지막 오류 보존)
- `PUBLISHED`는 claim되지 않는다. `DEAD`도 claim되지 않으며, 운영자 재처리(requeueDead)로만 다시 집힌다.

## attempt와 오류 문구의 의미

- `attempt`는 **커밋된 임대 횟수**다. 임대가 저장되면 발행을 시도했는지와 무관하게 1 오른다(크래시로 발행 전에 죽은 임대도 센다).
- 임대 저장이 실패해 커밋되지 않았으면 세지 않는다.
- 실패 기록(markFailed)은 attempt를 바꾸지 않는다. 한도 판정은 이 값으로 한다.
- 재처리(requeueDead)는 attempt를 0으로 되돌린다. 새 주기의 시작이며, 주기 간 총 시도 수는 이 모듈이 세지 않는다.
- `lastError`는 마지막 발행 실패의 문구다. claim 경로의 DEAD 전환은 고정 문구로 덮지 않고 기존 값을 둔다. 재처리 뒤에도 보존한다.

## 보장

- 같은 eventId 재기록: 같은 내용이면 `ALREADY_PRESENT_SAME_CONTENT`이고 상태를 되돌리지 않는다. 다른 내용이면 `CONFLICT_DIFFERENT_CONTENT`이고 기존 기록을 바꾸지 않는다.
- 트랜잭션 기록: 같은 eventId가 있으면 업무 쓰기를 포함한 전체가 취소된다(부분 기록 없음).
- 동시 claim: 두 릴레이가 같은 시각에 claim해도 한 건을 둘 다 얻지 못한다. DynamoDB에서는 읽은 스냅샷(status·fence·due_at)이 같을 때만 갱신하는 조건부 쓰기로 보장한다.
- 임대 만료 후 재claim: fence가 올라간다. 낡은 임대의 발행 완료·실패 기록은 fence 불일치로 버려진다.
- 크래시(claim 후 발행 전): 임대 만료 뒤 다시 집힌다. 발행은 최소 한 번(at-least-once)이다.
- 시간 중간 실패(DynamoDB claim): 건마다 임대를 저장하므로, 저장소 예외가 나면 그때까지 임대한 건은 호출자에게 돌려준다. 한 건도 못 얻었을 때만 예외를 던진다. 깨진 항목은 건 단위로 건너뛰고 `OutboxObserver.itemSkipped`로 알린다. 중단은 `claimStopped`로 알린다.
- 예외가 난 바로 그 건은 저장소에 실제로 커밋됐을 수 있다. 응답을 받지 못한 쓰기는 임대 1회를 소모한 것으로 본다. 반복 실패가 이 건을 DEAD로 만들 수 있다(한계).
- 발행 완료 기록이 실패하면 같은 이벤트가 다시 발행된다. 소비자가 eventId로 중복을 흡수해야 한다.
- `markPublished`가 false를 돌려주면 "인수당했다"는 뜻만은 아니다. 건이 이미 DEAD일 수도 있다. 그 경우 외부 발행은 이미 나갔을 수 있다.
- **DEAD에는 이미 발행됐을 수 있는 건이 들어 있다.** 발행 후 완료 기록이 실패하거나 임대 만료 뒤 낡은 릴레이가 발행한 건도 DEAD가 될 수 있다. 재처리 전 소비자 멱등성을 확인해야 한다.

## 발행 실행기 (OutboxPublisher·OutboxRelayRunner)

**OutboxPublisher**: 이벤트 한 건을 외부 전송 수단으로 내보내고 결과를 돌려준다. 결과는 세 가지다.
- `Published`: 발행 성공
- `RetryableFailure(reason)`: 일시 실패. 시간이 지나면 다시 시도한다
- `PermanentFailure(reason)`: 영구 실패. 다시 시도해도 성공하지 않는다

발행기가 던진 `Exception`(검사 예외 포함)은 일시 실패다. `Error`는 그 건에 실패를 기록한 뒤 원래 `Error`를 다시 던진다. 전달은 최소 한 번이다. 소비자는 `event_id`로 중복을 거른다. 사유(`reason`)에는 이벤트 본문을 넣지 않는다. 예외 사유는 클래스 이름이고, 단순 이름이 없으면 전체 이름이다.

**OutboxRelayRunner.runOnce(limit, relayId)**: 건을 **한 건씩** 임대해 발행하고 건마다 결과를 기록한다.
- 한꺼번에 임대하고 순서대로 발행하면 뒤쪽 건의 임대가 만료되어 시도 횟수가 올라가 DEAD가 된다. 그래서 발행 직전에 한 건만 임대한다.
- 비용: 건당 색인 조회가 한 번씩 늘어난다(묶음 임대는 호출 한 번이었다). 건수가 많으면 색인 읽기 비용이 늘어난다는 뜻이다.
- 같은 호출 안에서 방금 실패한 건은 다시 집히지 않는다. 실패 기록의 다음 시도 시각을 호출 기한 시각으로 잡기 때문이다. 대가: 재시도는 실패 시각 + 대기가 아니라 호출 기한 + 대기 이후에 집힌다.

시간 규칙:
- 호출 기한(`callDeadline`): 임대 전에 확인한다. 기한 시각에 닿거나 넘으면 새 임대를 하지 않는다.
- 임대 여유(`leaseMargin`): 새로 받은 임대의 남은 시간이 여유 이하이면 설정 오류다. `LeaseMarginConfigurationException`을 던지고 그때까지의 요약(`partialSummary()`)을 담는다. 이미 기록된 건은 그대로다. 방금 받은 한 건은 기록하지 않아 임대 만료 뒤 다음 claim이 다시 집는다(이때 시도 횟수가 1 올라 있다). 여유는 임대 시간보다 짧아야 한다.
- 발행기의 시간 초과는 여유보다 짧아야 한다. 발행이 임대 만료를 넘기면 다른 릴레이가 같은 건을 다시 집어 중복 발행이 생긴다.
- 시계는 단조 증가해야 한다. 시계가 뒤로 가면 기한·여유 판정이 틀어진다.

예외와 중단:
- `claimDue`의 예외는 잡지 않고 그대로 전파한다.
- 발행기가 `InterruptedException`을 던지거나 인터럽트 상태이면 인터럽트 상태를 복원하고 새 건을 임대하지 않는다.
- 한 건의 실패 기록이 실패해도 그 건만 세고 다음 건은 계속한다.

결과 구분(`RunSummary`):
- `leaseLostAfterPublish`: 발행은 나갔는데 완료 기록의 세대가 맞지 않았다. 다른 릴레이가 인수했다. 중복 발행 가능성이 있다.
- `publishedRecordFailed`: 발행은 나갔는데 완료 기록이 예외로 실패했다. 임대가 만료되면 다시 발행된다.
- `leaseLostAfterFailure`: 실패 기록의 세대가 맞지 않아 기록이 버려졌다.
- `permanentFailed`: 영구 실패 건 수. 재시도·DEAD와 무관하게 센다. 포트에 DEAD로 바로 보내는 메서드가 없어 영구 실패도 재시도 대기로 기록하고, 시도 한도에 닿으면 DEAD가 된다.
- `deadlineReached`: 호출 기한에 닿아 새 임대를 멈췄는가.
- `emptyClaimLimitReached`: 조회 상한에 걸린 빈 claim이 실행당 한도(64회)에 닿아 멈췄는가. true면 색인을 끝까지 읽지 못했다.
- `stalled()`: `emptyClaimLimitReached`이면서 `published`가 0이다. 할 일이 없는 것이 아니라 막힌 항목 때문에 내보내지 못한 상태다.

발행이 0건일 때 이유를 이렇게 가른다. 요약에는 건수와 참·거짓만 있고 이벤트 본문·식별자는 없다.

| 실행이 끝난 이유 | `deadlineReached` | `emptyClaimLimitReached` | `stalled()` | 할 일 |
|---|---|---|---|---|
| 빈 큐(색인을 끝까지 읽음) | false | false | false | 없음 |
| 기한 종료 | true | false | false | 발행 0건이 이어지면 기한과 조회 시간을 확인한다 |
| 조회 한도 소진, 발행 0건 | false | true | true | 경보. 색인 앞쪽의 막힌 항목을 확인한다 |
| 조회 한도 소진, 발행 1건 이상 | false | true | false | 이어지면 막힌 항목이 쌓이는 중이다 |

- 조회가 느려 64회를 채우기 전에 기한이 오면 같은 막힘도 `stalled()`가 아니라 `deadlineReached`로 끝난다. 그래서 `deadlineReached`이면서 `published`가 0인 실행의 반복도 함께 감시해야 한다.
- 인터럽트로 끝난 실행은 두 값이 모두 false다. 호출자가 스레드의 인터럽트 상태로 구분한다.
- 이 모듈은 값만 돌려준다. 지표 전송과 경보 연결은 실행하는 쪽의 몫이며 아직 없다.

## 운영 전제 (배포 순서·권한)

- 상태값을 추가할 때는 **릴레이를 먼저 배포한다.** 새 상태를 쓰는 생산자를 먼저 배포하면 구버전 릴레이가 그 값을 모르고 건너뛴다(격리하지 않는다). 그 건은 릴레이 배포 전까지 임대되지 않는다.
- 릴레이 실행 역할에 `dynamodb:GetItem`이 필요하다. 격리 재확인(일관된 읽기)과 `releaseQuarantined`가 기본 테이블을 읽는다. 권한이 없으면 재읽기가 실패하고 `quarantineFailed`로만 알린다. claim 예외는 나지 않는다.
- 재읽기 실패는 claim 예외가 아니다(포트 Javadoc과 같다). 한 건도 임대하지 못했을 때의 예외는 저장소 오류 중 claim 조회 또는 임대 쓰기가 실패한 경우에 한정된다.

## 상한과 임대 시간

claim 한 번이 읽는 페이지 수는 `maxPagesPerClaim`(기본 `DEFAULT_MAX_PAGES_PER_CLAIM` = 10, 생성자에서 샤드 수 + 1 이상만 받는다)으로 제한한다. 임대는 건마다 저장되므로, 상한 × (페이지 조회 + 건당 쓰기 시간)이 `leaseDuration`보다 충분히 짧아야 한다. 그렇지 않으면 이 호출이 아직 끝나지 않은 사이에 먼저 임대한 건의 임대가 만료되고, 다른 릴레이가 같은 건을 다시 집어 중복 발행이 늘어난다. 예: 페이지 조회 20ms, 건당 쓰기 20ms, 한 페이지 50건이면 한 페이지는 약 1초이므로, 상한 10이면 최악 약 10초다. 임대가 60초라면 여유가 있다. 기본값은 호출자가 임대 시간을 고려해 낮출 수 있다. 상한을 올리려면 임대 시간을 함께 늘린다.
- 샤드는 두 단계로 읽는다. 1단계: 샤드마다 첫 페이지를 매 호출 처음부터 읽는다. 앞쪽에 새로 온 정상 건을 매 호출 본다. 상한이 샤드 수 + 1 이상이므로 이 단계는 항상 상한 안에 들어가고 2단계 예산이 남는다. 2단계: 남은 페이지 예산(상한 − 샤드 수)을 샤드별 재개 위치부터 라운드 로빈으로 읽는다. 재개 위치가 없으면 첫 페이지 다음부터 읽는다. 샤드 끝까지 가면 재개 위치를 지우고, 다음 호출이 첫 페이지 다음부터 다시 돈다(순환). 다 읽은 샤드는 건너뛴다.
- 재개 위치(힌트)는 어댑터 인스턴스 메모리에 샤드당 하나만 둔다(`ConcurrentHashMap`). 정합성에 쓰지 않는다. 임대는 항목별 조건부 갱신이 막는다. 재개 위치가 틀리면 건너뛰거나 다시 읽을 뿐이고, 순환이 결국 모든 항목을 다시 본다. 페이지 중간에서 임대 수에 닿으면 처리한 마지막 항목 뒤부터 잇는다.
- 재개 위치 손실의 한계: Lambda 콜드 스타트·재배포·인스턴스 교체 때 재개 위치가 사라진다. 그 뒤 첫 호출은 샤드 첫 페이지 다음부터 읽는다. 샤드 앞쪽 막힌 항목이 호출당 2단계 예산보다 깊으면, 워커가 따뜻한 동안 여러 호출에 걸쳐서만 뒤 정상 건에 닿는다. 실행마다 새 어댑터를 만들면 재개 위치는 한 실행 안에서만 이어진다(아래 "실행당 호출" 참고). 실행 사이에는 위치가 남지 않는다. 재개 위치를 색인 밖에 영속화하는 안은 스키마·권한 변경이 필요하므로 이번 변경에 넣지 않았다.
- 검증 범위: 기본 상한 10, 샤드 4, 임대 50, 페이지 50 기준으로 모든 샤드에 막힌 항목 75·84·249·300개가 있어도 정상 200건이 20 실행 안에 정확히 한 번씩 나간다(`OutboxRelayThroughputTest`, Docker 없이 도는 가짜 색인). 한 샤드 250·300, 세 샤드 84·250, 실행마다 9건 유입 시험도 같다. 샤드 수·상한·페이지 크기가 다르면 이 수치를 다시 계산한다. 실제 DynamoDB 색인 지연과 부하는 시험하지 않았다.
- 다른 샤드에 주는 영향: 막힌 샤드가 많아도 샤드마다 첫 페이지는 매 호출 읽히므로, 막히지 않은 샤드의 정상 건은 1단계에서 본다. 상한이 샤드 수 이하인 설정은 생성자가 거부한다(위 "상한은 샤드 수보다 커야 한다").
- 유입 과부하: 막히지 않은 다른 샤드의 유입이 매 실행 임대 수(limit)를 채우면 2단계(재개 위치 이어 읽기)에 닿지 못한다. 막힌 샤드의 뒤쪽 건은 그 과부하가 끝날 때까지 밀린다. 샤드 맨 앞에 새로 온 건은 1단계에서 바로 집힌다. 이 한계는 이번 변경으로 생긴 것이 아니며 재측정하지 않았다. 공정성 개선(샤드마다 재개 위치 유지 중 처리량 배분)은 이번 변경에 넣지 않았다.
- 읽기량(측정): 빈 큐 한 실행은 조회 4회(샤드 수), dev 기준 어댑터와 같다. 정상 200건 큐를 한 실행으로 비우면 조회 200회로 dev 기준과 같다(`OutboxRelayThroughputTest`가 두 값을 고정한다). 막힌 항목이 있는 큐의 조회 수는 이번에 재측정하지 않았다(NOT_RUN). 호출당 조회 수는 항상 상한 이하다.
- 실행당 호출(M2): `OutboxRelayRunner.runOnce`는 빈 결과가 "색인 끝까지 읽음"이면 끝낸다. "상한에 걸려 빔"이면 재개 위치에서 다음 호출을 계속 부른다. 빈 상한 호출은 실행당 `MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN`(64)회까지만 허용하므로 실행의 반복 수는 임대 수 + 64를 넘지 않는다. 실행당 최대 조회 페이지는 (임대 수 + 64) × 상한 이하다. 실행마다 새 어댑터를 만드는 Lambda 모델은 한 실행 안에서 빈 상한 호출 64회와 실행 기한(`callDeadline`) 안에서만 이어 읽는다. 그 밖에서는 끝까지 가지 않는다. 샤드 수가 많고 상한이 샤드 수 + 1에 가까우면 이 한 실행의 읽기는 얕다(검수 측정: 샤드 9, 상한 10, 샤드마다 240건 막힘에서 새 어댑터 실행은 발행 0, 어댑터를 유지하면 두 번째 실행에 나감). 샤드가 많으면 상한을 샤드 수 + 1보다 넉넉히 잡는다. 종료 시간은 이 조회 수와 페이지 처리 시간으로 정한다.
- 시간 계산에 넣을 것: 페이지 하나는 최대 `max(limit, 25)`건을 읽는다(`pageSize = max(limit, MIN_PAGE_SIZE)`). 페이지마다 읽은 건 중 깨진 항목은 격리 쓰기(조건부 갱신)를 한 번씩 더 한다. 한 호출의 시간 ≈ 상한 × (페이지 조회 + 페이지 처리 건수 + 격리 쓰기 수)이며, 이 값이 임대 시간보다 충분히 짧아야 한다.
- 정의되지 않은 상태값의 자동 격리는 하지 않는다. 색인에 남기고 `pageLimitReached`로 알린다. 격리·별도 파티션 이동은 별도 Owner 결정이다.

상한에 닿으면 그때까지 임대한 건만 돌려주고 `pageLimitReached`로 알린다. 임대는 이미 커밋됐으므로 잃지 않는다. 깨진 항목은 격리되어 색인에서 빠지므로, 상한 때문에 뒤쪽 정상 건이 영구히 막히지는 않는다. 격리 쓰기가 계속 실패하면 그 항목은 색인에 남는다. 그 항목이 샤드의 첫 페이지에 있으면 1단계가 그 샤드를 읽는 호출마다 다시 읽는다. 첫 페이지 뒤에 있으면 재개 위치가 지나가므로 순환이 한 바퀴 돌 때 다시 읽는다(`quarantineFailed`로 알린다).

상한은 샤드 수보다 커야 한다(`maxPagesPerClaim >= shardCount + 1`, 생성자에서 거부한다). 샤드마다 첫 페이지를 읽어야 빈 샤드도 확인되고, 재개 위치로 이어 읽을 예산(상한 − 샤드 수)이 최소 1 있어야 하기 때문이다. 상한과 샤드 수가 같으면 예산이 0이라 샤드 앞쪽 막힌 항목에 뒤 정상 건이 영원히 막힌다. 기본값 10은 샤드 수가 9 이하일 때만 쓸 수 있다. 샤드가 그 이상이면 상한을 샤드 수 + 1 이상으로 명시한다. 그때는 위 시간 공식을 다시 계산한다.

## Lambda로 한 번 실행할 때의 조건

이 모듈은 아직 Lambda에 연결되지 않았다. 아래는 연결할 때 지켜야 할 조건이고, 값은 코드에 있는 기본값만 적는다. 실제 AWS에서 잰 조회 시간·실행 시간·콜드 스타트 빈도는 없다(NOT_RUN).

| 값 | 코드 기본값 | 코드가 거부하는 값 |
|---|---|---|
| 조회 상한 `maxPagesPerClaim` | 10 | 샤드 수 + 1 미만 |
| 페이지 하한 `MIN_PAGE_SIZE` | 25건(실행기는 한 건씩 임대하므로 실제 페이지도 25건) | 바꿀 수 없음 |
| 빈 상한 claim 한도 `MAX_EMPTY_CAPPED_CLAIM_CALLS_PER_RUN` | 실행당 64회 | 바꿀 수 없음 |
| 샤드 수 `shardCount` | 없음(기본 상한 10이면 9 이하) | 1 미만 |
| 실행 기한 `callDeadline` | 없음 | 0 이하 |
| 임대 여유 `leaseMargin` | 없음 | 음수 |
| 임대 시간 `leaseDuration` | 없음 | 0 이하 |

관계식:

1. `maxPagesPerClaim ≥ shardCount + 1`. 생성자가 검사한다.
2. `발행기 시간 초과 < leaseMargin`이고 `claim 한 번의 시간 + leaseMargin < leaseDuration`. 뒤쪽을 어기면 임대 직후 `LeaseMarginConfigurationException`이 난다. 앞쪽은 코드가 검사하지 않으며, 어기면 중복 발행이 늘어난다.
3. `claim 한 번의 시간 ≤ maxPagesPerClaim × (페이지 조회 + 그 페이지의 재읽기·쓰기)`. 상한을 올리면 2번의 여유가 줄어든다.
4. `Lambda 제한 시간 > callDeadline + claim 한 번 + 발행기 시간 초과 + 결과 기록`. 기한은 새 임대 전에만 확인하므로 기한 직전에 시작한 한 건은 기한을 넘겨 끝난다. 코드는 Lambda 제한 시간을 모르므로 검사하지 않는다. 제한 시간에 잘리면 요약도 남지 않고, 그 건은 임대 만료 뒤 다시 집힌다.
5. `실행당 조회 페이지 ≤ (limit + 64) × maxPagesPerClaim`. 기본 상한에서 `limit`이 50이면 최대 1,140페이지다. 이 조회가 `callDeadline` 안에 끝나지 않으면 막힘이 `stalled()`가 아니라 `deadlineReached`로 나타난다.

이어 보기 위치가 메모리에만 있는 영향:

- 위치는 `DynamoOutboxAdapter` 인스턴스 필드에 있다. 어댑터를 핸들러 밖에 두면 같은 실행 환경이 재사용되는 동안 이어진다. 핸들러 안에서 매번 만들거나 새 실행 환경에서 시작하면 처음부터 읽는다. 재사용은 보장되지 않으므로 처음부터 읽는 경우를 기준으로 정한다.
- 모든 샤드가 같은 깊이로 막혔고 기한 안에 64회를 다 쓸 때, 새 어댑터의 한 실행은 샤드마다 앞쪽 `25 × (1 + ⌊64 × (maxPagesPerClaim − shardCount) / shardCount⌋)`건까지 읽는다. 기본 상한 10에서 샤드 4개는 2,425건, 샤드 9개는 200건이다. 페이지가 1MB 응답 한도에 먼저 걸리면 이보다 얕다.
- 막힘이 이보다 깊으면 매 실행이 같은 앞부분만 다시 읽는다. 새 이벤트는 예정 시각이 더 늦어 막힌 항목 뒤에 놓이므로, 막힌 샤드에서는 이후 이벤트도 나가지 않는다. 저절로 풀리지 않는다.
- `OutboxRelayThroughputTest`(가짜 색인)가 확인한다: 샤드 9개, 상한 10, 샤드마다 막힌 항목 240건이면 새 어댑터 실행은 세 번 모두 발행 0건에 `stalled()`가 true다. 어댑터를 유지하면 두 번째 실행에서 나간다. 막힌 항목이 199건이면 새 어댑터 한 실행에서 전부 나간다.
- 대응: `stalled()`에 경보를 걸고, 샤드가 많으면 상한을 샤드 수 + 1보다 넉넉히 잡되 2·3번을 다시 계산한다. 위치를 저장소에 남기는 방식은 스키마·권한 변경이라 넣지 않았다.

## 계약: 재기록 때 createdAt을 고정한다

- `contentHash()`는 eventType·partitionKey·createdAt·payload를 모두 포함한다. 같은 eventId로 재기록할 때 createdAt이 바뀌면 `CONFLICT_DIFFERENT_CONTENT`가 된다.
- 따라서 재시도하는 호출자는 eventId뿐 아니라 createdAt도 처음 값으로 고정해야 한다. 재시도 때 현재 시각으로 다시 만들면 안 된다.

## 보장하지 않는 것

- 전역 순서. `partitionKey`는 힌트일 뿐이다. claim은 여러 샤드와 여러 릴레이에 걸쳐 있어 발행 순서가 기록 순서와 같다고 말할 수 없다. 재시도와 임대 만료도 순서를 바꾼다.
- 정확히 한 번(exactly-once) 발행. 발행 후 기록 전 크래시나 임대 만료 뒤 낡은 릴레이의 외부 호출은 중복을 만든다. 소비자 멱등성이 필요하다.
- 외부 발행의 성공 보장. 발행 실패는 재시도 또는 DEAD로만 기록된다. DEAD 건의 재처리는 운영자가 requeueDead로 명시 호출할 때만 일어난다.
- 발행 후 자동 정리. 보존 기간과 TTL은 이 모듈이 정하지 않는다.
- 시각 정밀도 밀리초 초과. 저장소 어댑터는 밀리초로 저장하며 `OutboxEvent`는 생성 시 밀리초로 자른다.
- 완전한 한 번 읽기 보장. claim은 샤드 안에서 페이지를 따라 읽되 한 호출은 `maxPagesPerClaim` 페이지까지만 읽는다. 한 번의 claim이 `limit`보다 적게 돌려줄 수 있고, 다음 호출이 이어서 처리한다.
- 샤드 기아. 시작 샤드는 생성 시 난수로 정하고 호출마다 한 칸씩 돈다. 샤드별 재개 위치가 같은 인스턴스 안에서 막힌 항목을 건너뛰므로, 워커가 살아 있는 동안에는 막힌 항목 수와 무관하게 유한 호출 안에 뒤 정상 건에 닿는다. 실행마다 새 어댑터를 만드는 단발 실행(Lambda)도 한 실행 안에서는 이어 읽는다. 막힘이 한 실행이 읽을 수 있는 깊이보다 깊을 때만 뒤 정상 건에 닿지 못하고, 이 상태는 다음 실행에서도 반복된다(아래 "Lambda로 한 번 실행할 때의 조건").
- DEAD 목록은 `listDead(cursor, limit)`로 페이지 조회하고, 재처리는 `requeueDead(eventId, expectedFence, now)`로 명시 호출한다. 자동 재처리는 없다.
- 공정성의 상한은 샤드 수와 호출 빈도에 따른다. 결정적 근거는 `DynamoOutboxFairnessTest`(시드 주입)다. TCK의 공정성 시험은 새 건이 계속 들어오는 최소 조건만 본다.
- 관측자(`OutboxObserver`) 호출의 예외는 어댑터가 삼킨다. 관측자는 던지지 말아야 하며, 던져도 claim 결과는 바뀌지 않는다.

## DynamoDB 항목 구조

- 키: `pk = OUTBOX#<eventId>`, `sk = META`.
- 색인 속성(집을 수 있는 상태에서만): `gsi_pk = DUE#<shard>`, `gsi_sk = <dueAt 밀리초 ISO>#<eventId>`.
- DEAD 건: `gsi_pk = DEAD`, `gsi_sk = <DEAD 전환 시각>#<eventId>`. 같은 보조 색인을 써서 DEAD 목록을 Scan 없이 페이지로 읽는다. 별도 색인을 추가하지 않는다. 테이블·색인 정의는 인프라 소유자가 같은 이름으로 맞춰야 한다.
- 격리 건: `gsi_pk = QUARANTINE`, `gsi_sk = <격리 시각>#<eventId>`(eventId는 pk에서 `OUTBOX#`를 뗀 값). 명백히 손상된 항목만 간다(아래 "격리 대상"). 원본 속성은 그대로 둔다. claim 색인에서만 빠지고, 같은 보조 색인을 쓴다.
- 발행 완료 건은 두 속성을 지운다(희소 색인).
- 격리 판정 순서: 색인 투영에서 깨져 보여도 **일관된 읽기(ConsistentRead)로 기본 항목을 다시 읽는다.** 다시 읽은 항목이 역직렬화되면 정상으로 보고 그대로 임대한다(투영에 payload가 빠진 경우, 읽은 뒤 복구된 경우). 다시 읽어도 깨졌을 때만 격리한다.
- 격리 쓰기 조건: 다시 읽은 시점의 판정 근거 속성이 그대로일 때만 옮긴다. 근거 속성은 `event_id`·`event_type`·`partition_key`·`created_at`·`status`·`attempt`·`fence`·`due_at`·`published_at`·`gsi_pk`·`gsi_sk`의 값(또는 부재)이고, `payload`는 존재 여부만 본다(큰 값 비교 회피). 그 사이에 운영자가 복구했거나 다른 워커가 바꿨으면 쓰지 않는다.
- 보장 범위: "정상 건을 격리하지 않는다"는 판정 근거 속성이 다시 읽기와 쓰기 사이에 바뀌지 않았을 때에만 성립한다. 판정 밖 속성(예: 정상 payload 내용 변경)은 비교하지 않는다.
- 격리 대상(명백한 손상만): 필수 속성 부재(`event_id`·`event_type`·`partition_key`·`payload`·`created_at`·`status`·`attempt`·`fence`), 형식 불가(숫자·시각 파싱 실패), due 색인 상태(PENDING·RETRY_WAIT·LEASED)인데 `due_at` 없음.
- 격리 제외(건너뛰고 `itemSkipped`로만 알림): 모르는 상태값(버전 차이로 볼 수 있다), 색인 투영이 깨졌지만 기본 항목이 없거나, 이 호출에서 이미 격리 쓰기나 재읽기가 실패해 격리를 멈춘 뒤의 항목.
- 격리 복구: `releaseQuarantined(eventId)`는 현재 격리 파티션이고 다시 읽은 항목이 역직렬화될 때만 due 색인 키(샤드·정렬 키)를 지금 값으로 다시 계산해 되돌린다. PUBLISHED·DEAD는 되돌리지 않는다. 조건이 맞지 않으면 false.
- 보조 색인 이름, 샤드 수는 생성자 인자다. 투영은 ALL이어야 한다. 테이블·색인은 호출자(인프라 소유자)가 만든다. 이 모듈은 만들지 않는다.
- 샤드는 `Math.floorMod(eventId.hashCode(), shardCount)`로 정한다. 샤드 수를 바꾸면 기존 항목의 색인 키가 맞지 않으므로 이주가 필요하다.

## 한계

- DEAD 목록은 색인 파티션 `DEAD` 하나에 모인다. 건수가 많아지면 쓰기와 조회가 한 파티션에 몰린다. 현재 규모에서는 허용하고 한계로 기록한다.
- DEAD 목록(`listDead`)은 깨진 DEAD 항목을 조회 때마다 다시 읽고 건너뛴다. 격리는 claim 경로에만 적용한다(알려진 한계).
- 시간 기한: 격리 재읽기와 쓰기는 건마다 요청을 더 보낸다. 깨진 항목이 많은 샤드에서는 상한 × 건당 시간 공식에 이 비용이 더해진다. 호출 전체 시간 기한은 없다(페이지 수로만 막는다).
- 색인에 남는 PUBLISHED·DEAD: 색인 키가 정상 제거됐는지 claim 경로가 다시 확인하지 않는다. 낡은 색인 후보는 조건부 쓰기에서 실패해 건너뛴다.
- `listQuarantined` 커서는 가짜 클라이언트의 두 페이지 시험으로 확인한다. DynamoDB Local 두 페이지 시험이 추가됐으며 실제 AWS에서는 검증하지 않았다. 목록 조회는 진단용이다.
- DEAD 목록을 페이지로 읽는 중 재처리를 하면 정렬 위치가 바뀌어 건이 빠지거나 두 번 보일 수 있다. 재처리 완료 확인은 처음부터 다시 조회한다.

- 격리 쓰기가 저장소 실패로 끝나면 항목은 색인에 남고 다음 claim에서 다시 읽힌다(`quarantineFailed`로 알린다).
- 상한에 닿은 호출은 그 뒤 샤드와 페이지를 보지 않는다. 남은 건은 샤드별 재개 위치가 같은 인스턴스에서 이어서 본다(콜드 스타트 뒤에는 첫 페이지 다음부터 다시 읽는다). 상한에 자주 닿으면 `pageLimitReached`가 쌓인다. 색인에 낡은 임대·깨진 항목이 쌓였다는 신호다.

- 모든 발행 결과 기록과 claim 갱신은 `TransactWriteItems`(단일 항목)로 쓴다. 쓰기 비용이 일반 UpdateItem보다 높다.
- `ClientRequestToken`은 호출마다 새 값이다. 같은 토큰 재전송 멱등성은 이 모듈이 기대하지 않는다. 확인되지 않았다(아래 NOT_RUN).
- claim 충돌(`TransactionConflict`)은 그 건을 건너뛴다. 다음 claim이 최신 상태를 다시 읽는다.
- 발행 완료·실패 기록의 충돌은 같은 요청으로 3회까지 재시도하고, 그래도 결과를 모르면 `TransactionStoreException`으로 끝낸다. 호출자는 중복 발행 가능성을 감안해야 한다.
- 재시도 백오프에는 지터가 없다. 상세 설계의 "전체 지터"는 SES 발송 재시도용이며 Outbox 릴레이에는 적용하지 않았다.

## 열린 질문(설계가 정하지 않은 값)

- `maxAttempts`, `backoff`, `leaseDuration`: 설계 상세(shared-notification-detailed-design §7)는 발송 단계의 5회·1분~4시간 백오프와 60초 임대를 준다. Outbox 릴레이 전용 값은 주지 않았다. 호출자가 명시해야 한다.
- DEAD 건의 보존 기간과 재처리 절차(Runbook): 설계 §4.6은 미발행 건에 TTL을 걸지 않는다고만 한다.
- 발행된 건의 TTL(설계 §4.6은 7일 제안): 이 모듈은 정리를 하지 않는다.
- 샤드 수: 설계는 DynamoDB Streams·GSI 샤드를 측정 전 고정하지 않는다고 한다.
- payload 최대 크기와 형식: 호출자 계약이다.

## 원본과 관계

- 설계: `docs/architecture/backend-service-foundation/shared-notification-detailed-design.md` §4·§7 (Proposed, ADR-0027).
- 조건부 쓰기 규칙: `foundation-dynamo`(DynamoTransactions, DynamoRequestMaps, TransactionStoreException).
- 설계의 다섯 가지 미결 Owner 결정(이메일 재발송, Inbox 보존, 리마인더 소유, SES 발신자, 연락처 조회)은 이 모듈에서 정하지 않는다.

## 시험

- `InMemoryOutboxContractTest`: TCK 26건을 인메모리 어댑터로 실행한다. 동시 claim은 두 스레드로 시험한다. DynamoDB Local 어댑터도 같은 TCK를 상속해 CI에서 돈다.
- `FoundationOutboxArchitectureTest`: 허용 의존 목록을 강제한다.
- `dynamodb.DynamoOutboxFairnessTest`: Docker 없이 도는 공정성·페이지·관측자 시험. 앞 샤드에 새 건이 계속 있어도 뒤 샤드 건이 임대되는지, 깨진 항목 한 페이지 뒤의 정상 건이 전달되는지, 관측자 예외가 claim 결과를 바꾸지 않는지 본다.
- `dynamodb.DynamoOutboxClaimFailureTest`: Docker 없이 도는 claim 실패 회귀 시험. 가짜 클라이언트가 N번째 쓰기에서 실패한다. 부분 임대 반환, 실패 0건 때 예외, 깨진 항목 격리를 확인한다.
- `dynamodb.DynamoOutboxClaimBoundTest`: Docker 없이 도는 상한·격리 시험. 상한에서 끊어도 이미 임대한 건을 돌려주는지, 깨진 건이 상한 뒤의 정상 건을 막지 않는지, 격리 조건·실패 처리, 운영자 목록 커서를 본다. DynamoDB 전용이다. 인메모리 어댑터는 깨진 항목을 표현하지 않는다.
- `dynamodb.DynamoOutboxContractIntegrationTest`(`@Tag("real-engine")`): 같은 TCK를 DynamoDB Local 2.5.2(Testcontainers)로 실행한다. Docker가 없으면 건너뛰지 않고 실패한다.
- PostgreSQL 어댑터: 이번 범위에 없다(NOT_RUN). Docker 없이 검증할 수 없어 출하하지 않았다.
