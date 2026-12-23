# foundation-idempotency

같은 요청을 두 번 보냈을 때 결과가 같도록 보장하는 **저장소 중립 계약**과 공용 계약 시험(TCK)이다.
저장소를 PostgreSQL에서 DynamoDB로 바꿔도 아래 네 가지 결과가 같아야 한다.

- 같은 키 + 같은 내용: 처음 응답을 돌려준다(리소스를 새로 만들지 않는다).
- 같은 키 + 다른 내용: 충돌로 거절한다(409에 해당하는 `KeyReused`). 아무것도 쓰지 않는다.
- 동시에 와도 리소스는 하나만 생긴다.
- 업무 쓰기와 멱등 기록은 한 원자 단위다. 업무 쓰기가 거절되면 기록도 남지 않는다.

이 모듈은 **라이브러리 계약만** 가진다. 운영 어댑터, 런타임 연결, 테이블·AWS 자원, DB migration은 포함하지 않는다.
앱(app·identity 등)에는 연결하지 않는다. 소비자가 생기는 시점에 별도 변경으로 연결한다.

## 구성

| 구분 | 위치 | 내용 |
|---|---|---|
| 계약(운영) | `src/main` | `IdempotencyStore` 포트, `IdempotencyOutcome`(Created·Replayed·KeyReused), `IdempotencyRecord`, `IdempotencyScope`, `RequestFingerprint`(v1:sha256), `IdempotencyGuard`(유일성 guard 키 규칙), `IdempotentWriteRejectedException` |
| 계약 시험(시험 전용) | `src/testFixtures` `testkit.IdempotencyContractSuite` | 모든 구현이 상속해 통과해야 하는 TCK. 저장소 중립 결과·예외만 단언하고, 동시 요청 시 생성 1건을 N 스레드로 확인한다 |
| 참조 구현(시험 전용) | `src/test` `pg.PgIdempotencyStore`, `dynamodb.DynamoIdempotencyStore` | PostgreSQL 16 한 트랜잭션, DynamoDB TransactWriteItems(공통 `DynamoTransactions` 재사용) |

운영 `src/main`에는 JDK 외 의존이 없다(`FoundationIdempotencyArchitectureTest`가 강제한다).
참조 구현은 운영 코드가 아니므로 jar에 들어가지 않는다. 소비자가 생기면 그때 운영 어댑터를 따로 만든다.

## 계약 요약

- **지문**: `v1:sha256:<소문자 hex 64자>`. 입력은 호출자가 만든 정규형 문자열이다. 정규화는 이 모듈이 하지 않는다.
  정규형 규칙이 바뀌면 지문 버전을 올린다.
- **범위**: `(owner, operation, key)`. 셋 중 하나라도 다르면 다른 요청이다. 빈 값은 거절한다.
- **guard 규칙**: 범위당 기록은 최대 1건. guard 키 = `IDEM#v1#` + SHA-256(길이 접두 인코딩된 범위).
  PostgreSQL은 `guard_key` PRIMARY KEY, DynamoDB는 `attribute_not_exists` 조건으로 유일성을 건다.
- **원자성**: 리소스 행(또는 항목)과 guard 기록은 같은 트랜잭션이다. 둘 중 하나라도 거절되면 전부 롤백된다.
- **재생**: 기록이 있으면 저장된 리소스 ID를 돌려준다. 응답 본문은 저장하지 않는다. 재생 시 호출자가 현재 리소스를 다시 읽는다.
- **읽기**: `find`는 강한 일관성 읽기여야 한다.

## DynamoDB ClientRequestToken과 업무 멱등키는 다르다

| 항목 | DynamoDB `ClientRequestToken` | 업무 멱등키(이 모듈의 guard) |
|---|---|---|
| 목적 | 같은 `TransactWriteItems` 호출의 네트워크 재전송을 묶는다 | 같은 업무 요청(사용자의 재시도 포함)을 한 건으로 묶는다 |
| 보존 기간 | AWS 문서 기준 약 10분 창(그 뒤에는 같은 토큰도 새 요청이다) | 업무 기록이 살아 있는 동안 영구(정책에 따른 보관) |
| 같은 토큰 + 다른 내용 | 요청 불일치 오류(IdempotentParameterMismatch) | `KeyReused`(충돌, 409에 해당) |
| 범위 | 호출 단위(요청 하나) | 소유자·연산·키 단위 |
| 이 모듈의 사용 | 참조 구현은 호출마다 새 토큰을 쓴다. 재시도(`executeWithRetry`) 때만 같은 토큰을 재사용한다 | 업무 멱등성은 guard 항목이 지킨다 |

따라서 클라이언트가 보내는 재시도 키를 `ClientRequestToken`으로 넘기면 안 된다. 10분이 지나면 같은 요청이 새 쓰기가 되어 중복된다.
업무 멱등키는 반드시 guard 항목(또는 PostgreSQL 기록 행)으로 저장한다.

## 알려진 한계

- 참조 구현의 업무 쓰기는 "리소스 ID 한 행 INSERT"다. 실제 제품 업무 쓰기(여러 항목·여러 테이블)를 같은 원자 단위에 넣는 방법은 소비자가 생길 때 정한다.
- DynamoDB Local은 실제 DynamoDB의 `TransactionConflict` 재현과 `ClientRequestToken` 재전송 규칙을 보장하지 않는다.
  이 모듈 시험은 충돌 재시도 경로를 실엔진으로 재현하지 않는다(`DynamoTransactions` 쪽 Mockito 시험이 모사한다).
- 시험은 Docker가 필요하다. Docker가 없으면 시험이 실패한다(건너뛰지 않는다). 로컬에서 NOT_RUN이면 CI에서 확인한다.
