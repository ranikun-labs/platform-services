# foundation-dynamo

DynamoDB `TransactWriteItems` 공통 어댑터. 조건부 쓰기 한 묶음을 보내고, 취소 원인을 요청 항목 인덱스로 판정하며,
같은 `ClientRequestToken`으로 충돌(`TransactionConflict`)만 재시도한다.

## 목적

Identity의 DynamoDB 어댑터가 쓰던 트랜잭션 규칙(RPL-446/RPL-450 계열 시험으로 검증됨)을 제품 중립 모듈로 옮겨,
Notification 등 다른 도메인이 같은 조건부 쓰기·재시도 규칙을 재구현하지 않도록 한다.
범용 ORM이나 자동 SQL 변환기가 아니다. DynamoDB 한 가지 쓰기 패턴만 다룬다.

## 사용법

```java
var put = DynamoTransactions.put("table", item, "attribute_not_exists(#pk)",
        Map.of("#pk", "pk"), Map.of());
var check = DynamoTransactions.check("other", key, "attribute_exists(#pk)",
        Map.of("#pk", "pk"), Map.of());

DynamoTransactions tx = new DynamoTransactions(dynamoClient, 50);
DynamoTransactions.Outcome outcome = tx.executeWithRetry(List.of(put, check), clientRequestToken);
// Committed | ConditionFailed(index) | Conflict
```

- 빌더(`put`·`update`·`check`)는 식의 `#이름`·`:값` 자리표시자가 Names/Values 맵과 1:1인지 요청 전에 검사한다.
  어긋나면 `IllegalArgumentException`으로 막는다(프로그래밍 오류).
- 빈 Names/Values 맵은 요청 필드에서 생략한다. 실제 DynamoDB는 빈 맵을 `ValidationException`으로 거부한다.
- `execute`는 한 번만 보낸다. `executeWithRetry`는 충돌일 때만 같은 요청을 최대 `MAX_CONFLICT_ATTEMPTS`(3)회 보낸다.
- 항목 수는 1~100건이어야 한다.

## 보장

- 취소 원인은 `CancellationReasons`의 인덱스로만 판정한다. 재조회로 원인을 추정하지 않는다.
- 여러 항목이 조건 실패하면 요청 순서상 가장 앞선 인덱스를 `ConditionFailed`로 돌려준다.
- 원인 목록 길이가 요청 항목 수와 다르면 판정하지 않고 `TransactionStoreException`으로 끝낸다(fail-closed).
- 조건 실패와 충돌이 함께 있으면 조건 실패가 우선한다.
- 그 밖의 취소 사유(예: 처리량 초과)와 SDK 실패는 `TransactionStoreException`이다. 재시도하지 않는다.
- 재시도는 같은 `ClientRequestToken`을 재사용하므로 DynamoDB 측 멱등성 범위 안에서 다시 보낸다.

## 한계

- 이 모듈은 `Committed`/`Conflict`의 의미(예: 503 응답, 재시도 후 재조회)를 정하지 않는다. 호출자가 정한다.
- `Conflict`는 "같은 요청을 다시 보내도 된다"는 뜻일 뿐 성공을 보장하지 않는다. 상한 뒤에는 마지막 결과를 그대로 돌려준다.
- 재시도 간격은 호출자가 준 고정 밀리초다. 지터·백오프는 없다.
- 실제 DynamoDB 엔진 검증은 이 모듈 시험에 포함하지 않는다(Mockito로 SDK 응답을 모사). 엔진 동작은 Identity의 DynamoDB Local 시험이 확인한다.
- 공개 시그니처에 AWS SDK 타입(`TransactWriteItem` 등)이 노출된다. 제품 도메인 타입은 이 모듈에 두지 않는다.

## Java 호환

- 소스·바이트코드 수준은 Java 17이다(`options.release = 17`). `sealed`·`record`를 쓰고 pattern switch는 쓰지 않는다.
- Gradle 툴체인은 저장소 표준 Java 21이다. Java 17 런타임 소비 가능 여부는 class 버전 확인으로 검증한다.

## 원본 출처

- `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb/DynamoTransactions.java`
- `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb/DynamoRequestMaps.java`
- 시험: `DynamoTransactionsTest`(Identity)를 복제해 `TransactionStoreException`으로 바꾼 것.
- Identity 원본은 이번 PR에서 그대로 둔다. Identity 호출부 전환은 RPL-559 Epic이 dev에 병합된 뒤 별도 PR이다(일시 중복).
