# Identity PostgreSQL ↔ DynamoDB 이관 계약 (준비 초안, RPL-601)

- 상태: 준비 초안. 실제 이관(Import·Export)은 시작하지 않았다.
- 목적: PostgreSQL의 Identity 데이터를 DynamoDB 항목으로 옮기고, 다시 원래 모양으로 되돌려 비교하는 실행 틀(M2)을 만들기 전에 규칙과 시험 기준을 먼저 고정한다.
- 근거 표기: `코드`는 파일:줄 근거다. `제안`은 근거 코드가 아직 없는 규칙이며, M1·M2에서 Owner나 구현자가 확정해야 한다.
- 원천 코드 기준: 변환기·검증기 근거는 `origin/epic/RPL-559-identity-dynamodb` 커밋 `2f1545ed`의 `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/migration/`이다. 이 패키지는 아직 `dev`에 없다(RPL-559 Epic 병합 전).
- 런타임 근거: `dev` 커밋 `0fddf62b`의 `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/dynamodb/`다.

## 1. 막힌 범위와 지금 가능한 범위

| 범위 | 상태 | 이유 |
| --- | --- | --- |
| M1 공통 변환 추출 (RPL-600) | 막힘 | 변환기 원천인 RPL-559 Epic이 `dev`에 없다. 병합 뒤에 시작한다. |
| M2 실행 틀 (실제 Export·Import) | 막힘 | RPL-559 Epic 미병합. 실제 DB 읽기·DynamoDB 쓰기는 Owner Gate다(`IdentityMigrationModel.java:13`). |
| PostgreSQL까지 포함한 왕복 시험 | NOT_RUN | 이 환경에서 Docker를 쓸 수 없어 Testcontainers 시험을 돌리지 못했다. `dev`에는 계정 상태 원장의 JPA 쪽 계약 시험도 없다. |
| 계약 문서 (이 문서) | 가능, 완료 | 원천 코드를 읽기만 하면 된다. |
| 계정 상태 기록 왕복 시험 (dev, 메모리 대체) | 가능, 시험 추가 | `DynamoAccountStatusRoundTripTest`. 결과는 CI 결과를 참조한다. |
| 실제 데이터·실제 AWS 접근 | 금지 | 이 준비 작업 범위 밖이다. |

두 번째 소비자 후보는 `dev`의 계정 상태 원장이다. `JpaAccountStatusLedgerAdapter`(`adapter/persistence/JpaAccountStatusLedgerAdapter.java`)와 `DynamoAccountStatusLedgerAdapter`(`adapter/dynamodb/DynamoAccountStatusLedgerAdapter.java`)는 `AccountStatusLedgerPort`를 구현한다. Dynamo 원장은 `GRANTED` 기록만 허용하고 전이와 회수를 거부한다(`DynamoAccountStatusLedgerAdapter.java:81-89`). 그래서 M2의 공통 틀이 전이 쓰기까지 일반화하면 안 된다. 원장 쪽은 "같은 값을 두 번 써도 버전이 두 번 오르지 않는다"는 멱등성만 공통 계약으로 본다(제안).

## 2. 변환 계약

### 2.1 시간 정밀도

- 원천: PostgreSQL `timestamp(6)`을 epoch 마이크로초(`long`)로 옮긴 값이다(`IdentityMigrationModel.java:22-23`).
- 초 속성: `floorDiv(micros, 1_000_000)`로 내림한다(`IdentityItemConverter.java:117-119`). 쓰는 곳은 `createdAt`, `updatedAt`, `linkedAt`이다(`IdentityItemConverter.java:179, 197, 212, 218`).
- 마이크로초 보조 속성: `<속성>Micros`(epoch 마이크로초, Number)에 따로 쓴다(`IdentityItemConverter.java:43, 180, 198, 213, 219`). 런타임 판독기가 쓰는 초 속성은 그대로 둔다.
- 검증: 초 속성은 floor와 같아야 하고, 보조 속성은 원천 마이크로초와 같아야 한다(`IdentityMigrationVerifier.java:258-273`).
- 역변환: 보조 속성이 있으면 그 값을 쓰고, 초 속성의 floor와 어긋나면 `TIME_MISMATCH`다(`IdentityReverseItemConverter.java:321-328`).
- 보조 속성이 없으면 초 × 10⁶로 읽는다. 이 값은 원천 정밀도가 아니다(`IdentityReverseItemConverter.java:33-34, 330-331`).
- 이 마이크로초 규칙은 `DynamoAccountStatusRoundTripTest`가 보호하지 않는다. dev 쓰기 경로는 초 단위만 쓰고 마이크로초 속성을 만들지 않는다. 마이크로초 왕복은 M2 시험(T3)에서 다룬다.
- 런타임 갱신 뒤에는 보조 속성이 `REMOVE`된다(`origin/epic/.../DynamoAccountStatusMirrorAdapter.java:121`, `DynamoAccountStatusStoreAdapter.java:44-45, 114`). 따라서 런타임이 한 번이라도 갱신한 계정은 역변환 시 마이크로초가 초 단위로 떨어진다.
- 제안: 역변환 비교 기준은 "마이크로초 보조 속성이 있는 항목만 마이크로초 단위로 비교하고, 없는 항목은 초 단위로만 비교한다"로 한다. 비교 결과에 어느 쪽인지 남긴다.

### 2.2 null과 빈 값

- 정방향: 이메일·로그인 ID·비밀번호 해시·외부 subject가 null이거나 공백뿐이면 `MISSING_VALUE`이고 그 계정은 항목을 만들지 않는다(`IdentityItemConverter.java:129-130, 148-153, 167-169`).
- 정방향: `devAiAccess`가 null이면 속성을 아예 쓰지 않는다(`IdentityItemConverter.java:199-201`). 검증기도 null이면 속성이 없어야 한다고 본다(`IdentityMigrationVerifier.java:188-194`).
- 역방향: 속성이 없으면 null로 복원한다(`IdentityReverseItemConverter.java:179-181`). 이 점은 정방향과 맞는다.
- 불일치(발견): 역방향은 `accountStatus`, `loginId`, `passwordHash`를 null과 타입만 보고 공백 문자열은 통과시킨다(`IdentityReverseItemConverter.java:176, 188-189`). 정방향은 같은 값을 공백이면 거부한다. 그래서 정방향이 만들 수 없는 값도 역변환은 받아들인다.
- 제안: 역방향도 공백 값을 `MISSING_VALUE`로 거부한다.

### 2.3 enum

- 상태: 이관 대상은 `ACTIVE`, `INACTIVE`, `SUSPENDED`뿐이다(`IdentityItemConverter.java:46-47`). `WITHDRAWN`은 Dynamo 대응이 확정되지 않아 추정 매핑하지 않는다(`IdentityItemConverter.java:46`).
- `devAiAccess`: `GRANTED`, `REVOKED`만 허용한다(`IdentityItemConverter.java:48, 142-143`).
- provider: `google`만 허용한다(`IdentityItemConverter.java:44-45, 164-165`).
- 불일치(발견): 역방향은 `accountStatus`의 값 집합을 검사하지 않는다(`IdentityReverseItemConverter.java:176`). 런타임 판독기는 `AccountStatus.valueOf`로 읽으므로(`DynamoAccountStatusMirrorAdapter.java:66`) 알 수 없는 값은 읽기 단계에서 실패한다. 실패는 fail-closed이지만 M2의 역변환 단계에서 미리 잡혀야 한다.
- 제안: 역방향도 `MAPPED_STATUSES`와 `DEV_AI_ACCESS_VALUES`로 검사하고 `UNKNOWN_ENUM`으로 보고한다.

### 2.4 순서

- 정방향: 원천 계정 순서를 따른다. 수락 계정 집합은 `LinkedHashSet`이다(`IdentityItemConverter.java:60, 87`).
- 역방향: 계정 ID는 `TreeSet`·`TreeMap`으로 정렬하고, 외부 계정은 계정 ID 문자열, provider, subject 순으로 정렬한다(`IdentityReverseItemConverter.java:66, 88-90, 132-135, 265-267`).
- 규칙: 비교는 순서에 기대지 않는다. 양쪽을 같은 키로 정렬한 뒤 집합으로 비교한다. 체크포인트 재개 순서도 계정 UUID 문자열 정렬을 쓴다(제안, 역방향 정렬과 맞춘다).

### 2.5 역변환 비교

- 현재 검증기는 정방향 결과를 원천과 비교한다(`IdentityMigrationVerifier.java:45-119`). 역변환 결과를 원천과 다시 비교하는 단계는 없다.
- 제안: 원천 스냅샷 → 정방향 → 역방향 → 원천 스냅샷으로 되돌려 계정 단위로 비교한다. 비교 대상은 계정 행, 자격 증명, 외부 계정이다.
- 제안: 역변환에서 `passed()`가 거짓이면 그 계정은 비교하지 않고 이슈로만 남긴다(`IdentityReverseItemConverter.java:196-199`의 계정 단위 격리와 같은 방식).
- 근거: 역방향은 계정 하나라도 짝이 어긋나면 그 계정을 복원하지 않는다(`IdentityReverseItemConverter.java:29-30, 196-199`).

### 2.6 불일치 분류

분류는 `IdentityMigrationModel.Code`를 그대로 쓴다(`IdentityMigrationModel.java:97-130`).

| 코드 | 뜻 | 처리(제안) |
| --- | --- | --- |
| MISSING_VALUE | 필수 값 null 또는 공백 | 계정 격리 |
| UNKNOWN_ENUM | 값 집합 밖 | 계정 격리 |
| INVALID_VALUE | 형식이 틀림 | 계정 격리 |
| INVALID_EMAIL | 정규화 뒤에도 형식 불일치 | 계정 격리 |
| ORPHAN_REFERENCE | 계정 없는 행 참조 | 참조 행만 격리 |
| REJECTED_PARENT | 부모 계정이 거부됨 | 참조 행 격리 |
| DUPLICATE_KEY | 같은 키 둘 이상 | 주인 계정 격리 |
| MISSING_ITEM | 짝 항목 없음 | 계정 격리 |
| EMAIL_KEY_MISMATCH | 이메일 잠금 키가 런타임 규칙과 다름 | 실행 중단(제안) |
| LOCK_MARKER_MISSING | `legacyUnverified` 표식 없음 | 보고 후 Owner 판단 |
| LOCK_HAS_VERIFIED_OR_PENDING | 인증 시각이 있음(잠금은 인증 전 표식만 가진다) | 실행 중단(제안) |
| TIME_MISMATCH | 시각 형식 또는 floor 불일치 | 계정 격리 |
| ATTRIBUTE_MISMATCH | 속성 값이 원천과 다름 | 계정 격리 |
| EXT_BACKREF_MISMATCH | 외부 계정 정방향·역참조 불일치 | 계정 격리 |
| COUNT_MISMATCH | 테이블별 항목 수 불일치 | 실행 중단(제안) |

- 근거: 계정 단위 격리는 정방향이 이미 한다(`IdentityItemConverter.java:79-84`). 실행 중단 분류는 근거 코드가 없으므로 제안이다.

### 2.7 개인정보 마스킹

- 보고에는 계정 UUID와 속성 이름, 키 종류(접두)만 담는다(`IdentityMigrationModel.java:133-135`, `IdentityMigrationVerifier.java:34, 240, 284`, `IdentityReverseItemConverter.java:338-345, 364-367`).
- 행과 항목의 `toString`은 평문 이메일, 비밀번호 해시, 외부 subject를 출력하지 않는다(`IdentityMigrationModel.java:15, 29-31, 37-38, 45-46, 89-93`).
- 이메일 잠금 키는 HMAC이다. 평문 키 구현은 거부한다(`IdentityItemConverter.java:28-29, 122-123`).
- 확인 필요: `LOGIN#<loginId>` 키는 로그인 ID 평문을 키에 담는다(`IdentityItemConverter.java:187`). 런타임 규칙과 같은지 M1에서 확인한다. 이 문서는 바꾸지 않는다.
- 제안: 체크포인트와 로그에는 UUID, 종류 접두, 개수만 남긴다. 값 자체는 남기지 않는다.

## 3. 실행 틀 (dry-run, 체크포인트, 재실행, 되돌리기)

현재 `origin/epic`에는 dry-run, 체크포인트, 재개 코드가 없다. 아래는 모두 제안이다. 근거로 든 것은 기존 원칙이다.

### 3.1 dry-run

- 제안: 기본값은 dry-run이다. 쓰기는 명시 플래그로만 켠다. dry-run은 정방향 변환과 검증까지 하고 DynamoDB 쓰기를 호출하지 않는다.
- 근거: 실제 Import는 Owner Gate다(`IdentityMigrationModel.java:13`).

### 3.2 체크포인트가 저장할 것 (제안)

- 실행 ID, 원천 계정 UUID 마지막 처리 값(정렬 기준은 2.4), 수락·거부·이슈 개수(코드별), 변환기·검증기 버전.
- 저장하지 않는 것: 이메일, 해시, 외부 subject, 로그인 ID, 항목 값.

### 3.3 재실행 규칙 (확정)

- 재개는 마지막 처리 UUID 다음부터 한다. 키는 같은 입력에서 같게 나온다(`IdentityItemConverter.java:175, 183, 187, 189, 202, 208-219`). 재개 순서는 2.4와 같다.
- 항목이 없을 때: `attribute_not_exists` 조건으로 원천의 전체 상태를 그대로 쓴다. 전체 상태는 `accountStatus`, `version`, `revokedAfter`, `mcpRevokedAfter`, `devAiAccess`(`REVOKED`이면 `REVOKED`), 그리고 회수 대기 표식 `REVOKE_PENDING#`이다. 원천이 회수 상태면 새 항목도 회수 상태다. 회수는 `GRANTED`로 바뀌지 않는다.
- 항목이 있을 때: 어떤 속성도 쓰지 않는다. 병합도 하지 않는다.
  - 값이 같으면 "이미 적재됨"으로 센다.
  - 값이 다르면 "불일치"로 분리해 보고하고, 그 계정은 전환 대상에서 뺀 뒤 사람이 판단한다.
  - 원천에만 회수가 있고 항목에는 없는 불일치는 "전환 차단" 등급으로 따로 표시한다. 이 등급은 다른 불일치보다 우선한다.
- 버전: 이관은 기존 항목의 버전을 낮추거나 올리지 않는다. 버전이 다르면 불일치다.
- 근거: 런타임 쓰기 버전은 저장된 미러 버전보다 작아지지 않는다(`AccountStatusTransitionService.java:149-153`). 미러가 앞서거나 `advance`면 max + 1이고, 아니면 원천 버전인데 이때는 원천이 미러 이상이다.
- 주의: dev의 `createIfAbsent`는 `devAiAccess`를 쓰지 않는다(`DynamoAccountStatusMirrorAdapter.java:78-101`). 그래서 dev 어댑터로는 회수 상태 항목을 새로 만들 수 없다. 이관 도구는 이 어댑터를 거치지 않고 위 전체 상태를 직접 쓴다. 이 차이를 M2 설계에 명시한다.

### 3.4 불일치 격리

- 계정 하나의 불일치는 그 계정의 항목 묶음 전체를 쓰지 않는다(정방향 `IdentityItemConverter.java:79-84`, 역방향 `IdentityReverseItemConverter.java:196-199`). 다른 계정은 계속 처리한다.
- 격리된 계정 목록은 체크포인트와 별도 보고서에 UUID로만 남긴다(제안).

### 3.6 실행 기록 (구현, RPL-601)

- 저장 위치: 대상 Identity 테이블 안, 계정마다 항목 하나(`pk=XFER#<계정 UUID>`, `sk=RUN#<실행 id>`). 계정 항목 묶음과 같은 `writeAllIfAbsent` 호출에 넣는다.
- 고른 이유: 별도 원장 테이블은 계정 묶음 쓰기와 원자적이지 않다. 기록만 실패하거나 묶음만 써지는 중간 상태가 생긴다. 같은 쓰기 호출에 넣으면 둘 다 써지거나 둘 다 안 써진다. 기록 실패는 실행 중단이다.
- 내용: 실행 id, 쓴 상태 버전(`writtenVersion`), 항목 수(`itemCount`), 도구 버전. 계정 값(이메일·해시·subject·로그인 ID)은 담지 않는다. 지문 대신 버전을 쓴 이유는 HMAC 키 연결 없이 개인정보 없는 비교 근거를 얻기 위해서다. 되돌리기는 어차피 항목 값 전체를 비교한다.
- 구분: 이 기록은 "새로 만듦"만 남긴다. "이미 같음"·"불일치"·"격리"는 실행 보고서에만 있다. 이미 같은 계정에 기록을 더하면 남의 항목에 쓰게 되므로 쓰지 않는다.
- 전체 재비교는 실행 기록 항목을 내용 비교에서 뺀다.
- 한계: 되돌리기 목록은 실행 프로세스 메모리에 있다. 실행 기록을 훑어 목록을 다시 만드는 포트는 아직 없다. 실행이 죽으면 자동 되돌리기 목록을 잃는다.
- 역변환은 실행 기록 항목을 계정 내용으로 보지 않고 건너뛴다.

### 3.5 되돌리기

- 근거: 기존 DB 변경 절차는 되돌리기 대신 앞으로 고치기다(`docs/runbooks/identity-migration-v4-v6.md:84-89`). 이 원칙은 스키마 마이그레이션 것이지만 데이터 이관에도 같은 방향을 쓴다(제안).
- 제안: 이관으로 만든 항목 목록을 실행 ID와 함께 남기고, 되돌리기는 그 목록의 조건부 삭제로만 한다. 삭제 조건은 값이 이관 값과 같을 때다.
- 런타임이 이후에 갱신한 항목(값 다름, 버전 증가, 회수 표식 존재)은 삭제하지 않고 보고한다.
- 회수는 되돌리기로 부활하지 않는다. 되돌리기는 회수 표식을 지우지 않고, `devAiAccess`를 `REVOKED`에서 `GRANTED`로 바꾸지 않으며, 허용 상태로 되살리지 않는다. 역방향 변환도 회수된 계정을 회수 상태 그대로 복원한다(제안).

## 4. M2 시험 목록과 통과 기준

| 번호 | 시험 | 통과 기준 | 상태 |
| --- | --- | --- | --- |
| T1 | 계정 상태 왕복 (dev 어댑터, 메모리 대체) | 도메인 값 → 항목 → 도메인 값이 같다. 마이크로초 규칙은 이 시험 대상이 아니다 | 시험 추가, 결과는 CI 결과 참조 (`DynamoAccountStatusRoundTripTest`) |
| T2 | 정방향 → 역방향 계정 단위 왕복 | 원천 스냅샷과 같다(순서 무관, 2.5) | M1·M2 |
| T3 | 시각 정밀도 | 보조 속성 있을 때 마이크로초 일치, 없을 때 초 일치 | M2 |
| T4 | null·공백 | 공백은 정방향·역방향 모두 `MISSING_VALUE` (역방향은 2.2 제안 반영 뒤) | M2 |
| T5 | enum 경계 | `WITHDRAWN`, 미지 값, 미지 provider는 `UNKNOWN_ENUM`으로 격리 | M2 |
| T6 | 중복 키 | 대소문자·NFC 차이 포함 이메일 중복은 `DUPLICATE_KEY` | M2 |
| T7 | 재실행 멱등성 | 같은 입력 두 번 실행 뒤 항목 수와 내용이 같다. 항목이 있으면 어떤 속성도 쓰지 않는다. 같은 값이면 "이미 적재됨", 다르면 불일치로 보고한다. 원천이 회수 상태면 새 항목도 회수 상태이고(`devAiAccess`, 회수 시각, `REVOKE_PENDING#` 포함), 재실행 뒤에도 `GRANTED`가 되지 않는다. 원천에만 회수가 있는 불일치는 "전환 차단"으로 표시된다 | M2 |
| T8 | 체크포인트 재개 | 중간에 끊고 재개해도 중복 항목이 없다 | M2 |
| T9 | 개인정보 노출 | 보고·로그·체크포인트에 이메일, 해시, subject, 로그인 ID 값이 없다 | M2 |
| T10 | 개수 검사 | 계정 4개 항목과 외부 계정 2개 항목 규칙을 지킨다 (`IdentityMigrationVerifier.java:222-231`) | M2 |
| T11 | 되돌리기 | 이관으로 만든 항목만 지워지고(값이 이관 값과 같을 때), 런타임 변경 항목은 남는다. 되돌리기 뒤에도 회수 표식과 `REVOKED`가 부활하지 않는다 | M2 |
| T13 | 실행 기록 (RPL-601) | 새로 쓴 계정마다 실행 기록이 같은 쓰기 호출에 있다. 기록 쓰기 실패는 계정 묶음도 안 쓰고 실행을 중단한다. 되돌리기는 실행 기록이 맞고 값이 같을 때만 지운다. 조회와 삭제 사이 값 변경은 조건부 삭제가 막는다. 이미 지워진 계정은 재실행 되돌리기에서 건너뛴다 | 구현, 메모리·DynamoDB Local 시험 |
| T14 | 전체 재비교 (RPL-601) | 대상에만 있는 계정은 `TARGET_ONLY_ACCOUNT`로 세고, 읽기 전용이다. 대상 열거가 끊기면 예외이고 일치로 답하지 않는다 | 구현, 메모리 시험 |
| T12 | PostgreSQL 포함 왕복 | Testcontainers로 PostgreSQL → DynamoDB → PostgreSQL 값이 같다 | NOT_RUN (Docker 없음) |

통과 기준: T1~T11은 모두 통과해야 한다. T12는 Docker가 있는 환경에서 돌리기 전까지 NOT_RUN으로 남는다.

## 5. 이 문서의 한계

- 근거 코드는 아직 `dev`에 없다. RPL-559 Epic 병합 뒤 파일:줄이 바뀔 수 있으니 M1 시작 시 다시 확인한다.
- 실제 PostgreSQL 값, 실제 DynamoDB 항목은 읽지 않았다. 모든 시험 값은 합성 값이다.
- 역방향의 공백 허용과 enum 미검사(2.2, 2.3)는 코드 읽기로 확인했다. 실행 재현은 하지 않았다.
