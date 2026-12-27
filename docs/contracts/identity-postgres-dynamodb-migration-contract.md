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

### 3.2a 체크포인트 식별과 재개 거절 (구현 규칙, RPL-565)

- 체크포인트는 원천 식별값과 대상 식별값을 담는다.
  - 대상 식별값: 상태 표 이름, 항목 표 이름, 리전이다(`identity|status|region`). 리전은 클라이언트 설정에서 읽는다.
  - 원천 식별값: `pg:<주소 지문>:<세션 DB 해시>:<스키마>`다. 주소 지문은 쿼리와 `#` 이후를 뺀 JDBC 주소의 SHA-256 앞 16자리다. 세션 DB 해시는 읽기 전용 원천 세션에서 `current_database()`로 읽은 이름의 SHA-256 앞 16자리다.
  - 주소 원문, 호스트 원문, 사용자 이름, 비밀번호, DB 이름 원문은 담지 않는다. 사용자 정보가 든 주소는 생성자가 먼저 거절하므로 지문 대상이 아니다.
- `sslrootcert`는 인증서 파일 경로만 받고 접속 대상을 바꾸지 않는다. `sslmode` 값은 도구가 제한하지 않는다. 실제 원본에는 `sslmode=verify-full`과 `sslrootcert`를 함께 써야 한다(`require`는 서버 인증서를 검증하지 않는다). 기본 인증서 경로만 쓰는 운영 방법은 런북에 적는다.
- 원천 주소의 쿼리는 허용 목록으로만 받는다. 허용 이름은 `ApplicationName`, `sslmode`, `sslrootcert`뿐이다(대소문자 무시). 그 밖의 이름은 접속 전에 거절한다. 쿼리 문자는 `[A-Za-z0-9._=&/-]`만 허용한다. 세미콜론, 물음표, 공백, 퍼센트, 샵이 있는 쿼리는 거절한다. 주소에는 호스트와 DB 이름이 모두 있어야 하고, 쉼표(여러 호스트)도 거절한다. 거절 메시지에는 주소를 넣지 않는다.
  - 근거(확인 2026-12-27): 프로젝트가 쓰는 pgjdbc 42.7.13(`identity-transfer-tool` 테스트 런타임)의 `parseURL`은 쿼리의 `PGDBNAME=other`와 `PGHOST=...`를 경로 값보다 우선해 담는다. 대문자 소문자 변형과 퍼센트 인코딩 이름도 그대로 담긴다. `?service=live`와 호스트 없는 주소는 파서 단계에서 거절된다. 42.7.5에서도 같은 결과를 확인했다. `service`는 접속 때 설정 파일에서 읽히므로 파서로는 막을 수 없다. 그래서 허용 목록으로 막는다.
- 재개할 때 두 식별값 중 하나라도 다르거나 비어 있으면 쓰기 전에 거절한다. 자동으로 처음부터 시작하지 않는다.
- 식별값이 없는 옛 형식 체크포인트는 재개를 거절한다. 자동으로 처음부터 시작하지 않는다.
- 실행 ID 목록은 쓰기 실행이 시작할 때 체크포인트에 먼저 저장한다. 첫 쓰기 전에 저장돼 있어야 한다. 재개하면 앞 실행 ID를 그대로 두고 새 실행 ID를 뒤에 붙인다. 저장에 실패하면 쓰기는 0건이다. 이 단계는 목록을 남기기까지만 한다. 전체 되돌리기 판정(G-1)은 하지 않는다.
- 되돌리기(적용, `rollback`과 `rollbackRun` 모두)는 지우기 전에 체크포인트의 대상 식별값을 확인한다. 저장된 대상이 지금 대상과 다르면 아무것도 지우지 않고 거절한다.
- 쓰기 실행이 끝까지 읽었으면 체크포인트의 위치를 처음(커서 빈 값)으로 되돌리고, 실행 ID 목록과 그 실행의 집계는 남긴다. 다음 쓰기 실행은 커서가 빈 값이면 집계를 비우고 처음부터 다시 비교한다. 그래서 0건을 읽고 완료로 보고하지 않으며, 모든 계정을 다시 읽고 판정한다. 같은 계정을 두 번 세지 않도록 집계는 이번 비교의 값만 쓴다. 실행 ID 목록은 잃지 않는다. 중단된 실행의 재개는 저장된 위치에서 이어진다.
- 옛 형식이나 대상 식별값이 빈 체크포인트는 되돌리기를 막지 않는다. 되돌리기는 표를 직접 비교해 이 실행의 항목만 지우므로 체크포인트가 없어도 안전하다. 막으면 되돌리기가 영영 안 되므로 막지 않는다. 되돌리기는 실행 ID를 완료일 때만 빼고, 체크포인트를 실제로 비웠을 때만 `checkpointCleared`가 참이다.
- 단일 실행 되돌리기(적용)는 삭제 전에 체크포인트 위치(커서·처리 수·집계)를 처음으로 되돌린다. 실행 ID 목록은 그대로 둔다. 실행 ID는 그 실행이 완료로 판정(`RollbackReport.complete()`, `RecoveryReport.fullyRolledBack()`)될 때만 목록에서 뺀다. 목록이 비면 체크포인트를 지운다. 다음 쓰기는 처음부터 다시 비교한다.
- 전체 되돌리기(3.10)는 판정이 참일 때만 목록을 비운다. 판정이 거짓이면 목록을 남긴다.
- 한계(대상 식별): 대상 식별값은 표 이름과 리전만 본다. 다른 AWS 계정이나 DynamoDB Local이 같은 이름과 리전을 쓰면 구분하지 못한다. 실제 저장소를 붙이기 전에 `DescribeTable`의 `TableArn`으로 막아야 한다. 이 방식은 `dynamodb:DescribeTable` 권한이 필요하므로 운영 세션 티켓 대상이다.
- 한계(동시 실행): 저장 포트에는 조건부 쓰기(CAS)가 없다. 두 쓰기 실행이 동시에 돌면 나중 저장이 목록을 덮어써 실행 ID 하나를 잃을 수 있다. G-2 저장소(3.12)는 체크포인트 조건부 쓰기와 실행 잠금으로 막는다. G-1의 "목록에 없는 표식은 거짓" 규칙 때문에 결과는 실패 쪽으로 닫힌다.
- 한계(응답 유실): 시작 저장이 실제로 됐는데 예외가 났다면, 표식이 0건인 실행 ID가 목록에 남는다. G-1은 "목록에 있고 표식 0건"을 정상으로 처리해야 한다.
- 한계(같은 주소·DB 이름, 다른 서버): 주소와 DB 이름이 같으면 서버가 바뀌어도(DNS 전환, 복원본) 원천 식별값이 같아 구분하지 못한다. 실제 저장소를 붙이기 전에 서버 식별값(`pg_control_system().system_identifier` 또는 `inet_server_addr()`·`inet_server_port()`, 권한이 있을 때)을 식별값에 더한다.
- 한계(환경 변수, 2026-12-27 실측): pgjdbc 42.7.13의 `DriverManager.getConnection(url, user, password)` 경로에서는 `PGSERVICE`·`PGSERVICEFILE` 환경 변수와 같은 이름의 자바 시스템 속성, `PGHOST`·`PGPORT`·`PGDATABASE` 환경 변수가 연결 대상을 바꾸지 않았다. 주소의 호스트·포트·DB가 그대로 쓰였고, 포트를 뺀 주소는 기본 5432로 연결됐다(스텁 서버가 받은 시작 패킷으로 확인, 인증 전 단계까지). 이 실측은 이 경로에 한정된다. 인증 뒤 동작과 다른 pgjdbc 경로는 확인하지 않았다. 그래서 주소 쿼리 허용 목록이 이 경로의 입력 통제다.
- 한계(가명 처리): 지문은 키 없는 16자리 해시다. 후보 호스트나 DB 이름을 알면 대조해 원문을 맞춰 볼 수 있다. 가명 처리이지 비밀이 아니다. 체크포인트를 보호된 저장소에 둔다는 전제에서만 받아들인다.
- 저장하지 않는 것: 이메일, 해시 원문(지문과 DB 해시 외), 외부 subject, 로그인 ID, 항목 값.
- 식별·저장 실패의 오류 메시지에는 접속 주소, 사용자 이름, 비밀번호를 넣지 않는다.

### 3.3 재실행 규칙 (확정)

- 재개는 마지막 처리 UUID 다음부터 한다. 키는 같은 입력에서 같게 나온다(`IdentityItemConverter.java:175, 183, 187, 189, 202, 208-219`). 재개 순서는 2.4와 같다.
- 항목이 없을 때: `attribute_not_exists` 조건으로 원천의 전체 상태를 그대로 쓴다. 전체 상태는 `accountStatus`, `version`, `revokedAfter`, `mcpRevokedAfter`, `devAiAccess`(`REVOKED`이면 `REVOKED`), 그리고 회수 대기 표식 `REVOKE_PENDING#`이다. 원천이 회수 상태면 새 항목도 회수 상태다. 회수는 `GRANTED`로 바뀌지 않는다.
- 항목이 있을 때: 어떤 속성도 쓰지 않는다. 병합도 하지 않는다.
  - 값이 같으면 "이미 적재됨"으로 센다.
  - 값이 다르면 "불일치"로 분리해 보고하고, 그 계정은 전환 대상에서 뺀 뒤 사람이 판단한다.
  - 원천에만 회수가 있고 항목에는 없는 불일치는 "전환 차단" 등급으로 따로 표시한다. 이 등급은 다른 불일치보다 우선한다.
- 버전: 이관은 기존 항목의 버전을 낮추거나 올리지 않는다. 버전이 다르면 불일치다.
- 근거: 런타임 쓰기 버전은 저장된 미러 버전보다 작아지지 않는다(`AccountStatusTransitionService`의 버전 계산). 미러가 앞서거나 `advance`면 max + 1이고, 아니면 원천 버전인데 이때는 원천이 미러 이상이다.
- 주의: dev의 `createIfAbsent`는 `devAiAccess`를 쓰지 않는다(`DynamoAccountStatusMirrorAdapter.java:78-101`). 그래서 dev 어댑터로는 회수 상태 항목을 새로 만들 수 없다. 이관 도구는 이 어댑터를 거치지 않고 위 전체 상태를 직접 쓴다. 이 차이를 M2 설계에 명시한다.

### 3.4 불일치 격리

- 계정 하나의 불일치는 그 계정의 항목 묶음 전체를 쓰지 않는다(정방향 `IdentityItemConverter.java:79-84`, 역방향 `IdentityReverseItemConverter.java:196-199`). 다른 계정은 계속 처리한다.
- 격리된 계정 목록은 체크포인트와 별도 보고서에 UUID로만 남긴다(제안).

### 3.5 되돌리기

- 근거: 기존 DB 변경 절차는 되돌리기 대신 앞으로 고치기다(`docs/runbooks/identity-migration-v4-v6.md:84-89`). 이 원칙은 스키마 마이그레이션 것이지만 데이터 이관에도 같은 방향을 쓴다(제안).
- 제안: 이관으로 만든 항목 목록을 실행 ID와 함께 남기고, 되돌리기는 그 목록의 조건부 삭제로만 한다. 삭제 조건(운영 구현 `DynamoIdentityTransferTarget.deleteAccountGroupIfUnchanged`): 묶음의 모든 항목 키가 있고, 기대한 속성 값이 모두 같고, 상태 항목에는 기대하지 않은 회수 속성 4개(`revokedAfter`, `mcpRevokedAfter`, `devAiAccess`, `withdrawnAt`)가 없을 때만 한 트랜잭션으로 지운다. 지우기 전에 묶음 전체가 기대 집합과 같은지도 본다.
- 런타임이 이후에 갱신한 항목(값 다름, 회수 표식 존재, 상태 항목의 버전 증가)은 삭제하지 않고 보고한다. 버전 조건은 상태 항목에만 성립한다. 로그인 실패 횟수 항목과 감사 항목은 버전을 올리지 않으므로, 이 두 종류는 전체 값 비교와 쓰기 동결(3.7)로만 막는다.
- 회수는 되돌리기로 부활하지 않는다. 되돌리기는 회수 표식을 지우지 않고, `devAiAccess`를 `REVOKED`에서 `GRANTED`로 바꾸지 않으며, 허용 상태로 되살리지 않는다. 역방향 변환도 회수된 계정을 회수 상태 그대로 복원한다(제안).

### 3.6 실행 표식 (구현, RPL-601)

- 저장 위치(RPL-565 G-9로 바뀜): 모든 이관 계정의 `ACCT#<id>` / `PROFILE` 항목에 `xferRunId`(실행 id)와 `xferStatusOrigin`(출처: `CREATED` 또는 `COPY`)을 붙인다. 상태 행을 이관이 새로 만든 계정은 상태 행에도 `xferRunId`와 `xferWrittenVersion`을 붙인다. 원래 있던 사본 행은 쓰지 않으므로 표식을 붙이지 않는다. 별도 `XFER#` 항목은 만들지 않는다(계정 삭제 도구가 모르는 기록으로 보고 거부하기 때문).
- 고른 이유: 별도 항목(`XFER#`)은 계정 삭제 도구가 "모르는 기록"으로 보고 삭제를 거부한다(`scripts/dev_ai_account_erasure.py`의 `mentions`·`UNKNOWN_ROWS_FOUND`). 표식을 기존 항목(상태 행과 PROFILE)에 넣으면 같은 쓰기 호출에서 원자적으로 쓰이고, 계정 삭제 때 함께 지워지며, 묶음 크기도 늘지 않는다.
- 쓰기: 상태 행이 없는 계정은 계정 묶음 전체를 `writeAllIfAbsent` 한 번으로 쓴다(출처 CREATED). 상태 행(사본)이 있는 계정은 식별 항목만 쓰고, 같은 호출에서 사본 행 조건(`ConditionCheck`)을 확인한다(출처 COPY). 쓰기가 실패하면 묶음 전체가 안 써지고 실행이 중단된다. 조건이 어긋나면 아무것도 쓰지 않고 그 계정만 격리한다.
- 사본 행 규칙(G-9): 사본 행의 세 값(`version`, `accountStatus`, `devAiAccess`)이 원천과 같으면 사본 행은 쓰지 않고 식별 항목만 쓴다. 하나라도 다르면 그 계정은 한 항목도 쓰지 않고 격리한다. 두 회수 시각(`revokedAfter`, `mcpRevokedAfter`)은 비교하지도, 바꾸거나 지우지도 않는다. `updatedAt`의 차이도 격리 사유가 아니다. 원천이 회수 상태인 계정은 지금처럼 거절한다(G-8, 이번 범위 밖).
- 쓰기 중 사본 행이 바뀌면 조건이 실패하고 쓰기는 0건이다. 조건 검사에는 `dynamodb:ConditionCheckItem` 권한이 필요하다. 이 계획에서는 IAM을 바꾸지 않으며, 운영 세션 티켓 대상이다.
- 재실행: 식별 항목이 모두 있고 사본 행 세 값이 같으면 `ALREADY_LOADED`다. 내용 비교는 표식을 뺀 항목으로 한다(`withoutRunMarker`가 `xferRunId`, `xferWrittenVersion`, `xferStatusOrigin`을 뺀다).
- 확인한 계약(코드 근거):
  - 런타임 판독기는 속성을 이름으로 읽는다(`DynamoAccountStatusMirrorAdapter`). 모르는 속성은 무시된다.
  - 런타임 상태 변경은 속성 단위 `UpdateItem`이고 `version`을 올린다(`DynamoAccountStatusMirrorAdapter`의 `replaceIfUnchanged`·`activateIfSuspended`·`replaceDevAiIfUnchanged`, `DynamoAccountStatusStoreAdapter`의 `revokeDevAi`). 표식은 남는다. `createIfAbsent`의 `putItem`은 `attribute_not_exists` 조건의 생성 전용이다. 그래서 되돌리기는 조회 시점 전체 비교와 삭제 직전 조건으로 바뀐 계정을 건너뛴다. 전제: 런타임 변경은 상태 항목의 `version`을 반드시 올린다. 표식이 없는 계정은 방어선으로 건너뛴다(시험 rr9, 실제 경로가 아니다).
  - 계정 삭제 도구는 상태 항목을 `parse_status`로 이름별로 읽고, 접근 기록 판정(`ACCESS_ATTRIBUTES`)에 표식 이름이 없다. 삭제 조건도 표식을 보지 않는다. 시험: `test_erases_account_whose_status_row_carries_migration_run_marker`.
  - 역변환은 속성을 이름으로 읽으므로 표식을 내용으로 보지 않는다. 재비교와 "이미 같음" 판정은 표식을 뺀 항목으로 비교한다.
- 되돌리기 조건(RPL-565 G-9): 이관이 만든 항목을 기대 묶음과 비교한다. CREATED는 식별 항목과 상태 행, COPY는 식별 항목과 사본 행 세 값 조건이다. 사본 행은 지우지 않는다. CREATED의 상태 행 삭제 조건식은 `attribute_not_exists(revokedAfter | mcpRevokedAfter | devAiAccess | withdrawnAt)`를 붙여, 조회와 삭제 사이에 이 4개 속성이 생기면 막는다. COPY의 사본 행에는 이 조건을 붙이지 않는다(사본 행의 회수 시각은 이관 뒤의 변경이 아니므로 되돌리기를 막지 않는다).
- 범위 주의(N2): 삭제 조건식은 운영 구현 `identity-transfer-tool` 모듈의 `DynamoIdentityTransferTarget`에 있고, 시험 대상 `DynamoTransferTestTarget`은 같은 구현에 시험 훅만 끼운다(중복 로직 없음). 막는 범위는 상태 항목의 회수 속성 4개뿐이다. 다른 항목(프로필, 자격 증명, 외부 계정, 로그인 실패 횟수, 감사 항목)에 속성이 생기는 경우와 새 항목 생성은 막지 못한다. 그래서 3.7의 쓰기 동결이 필수다.
- 메모리 목록을 잃은 뒤의 복구(`IdentityTransferRunner.rollbackRun`): 상태 행 또는 PROFILE 항목의 `xferRunId`로 이 실행이 쓴 계정을 찾는다. 대상 계정 열거나 조회가 끊기면 멈춘다(일부만 되돌리지 않는다). 표식 계정이 0건이면 예외다("대상 0건"을 성공으로 보고하지 않는다). 실행 id가 비었으면 아무것도 지우지 않는다. 원천을 끝까지 읽어 같은 묶음을 다시 만들고, 위 되돌리기 조건을 그대로 거친다. 원천에 없거나 원천 값으로 다시 만들 수 없는 표식 계정은 지우지 않고 수만 보고한다. 완료 판정 `RecoveryReport.fullyRolledBack()`은 적용 실행이고 (지운 계정 수 + 이미 없던 계정 수 = 표식 계정 수)일 때만 참이다. dry-run은 항상 거짓이다.
- 구분(RPL-565 G-9): 출처 표식(`xferStatusOrigin`)이 CREATED면 이관이 만든 상태 행이고, COPY면 원래 있던 사본 행이다. PROFILE에 출처 표식이 없으면 상태 행의 `xferRunId`로 CREATED를 안다. 둘 다 없으면 이 실행의 계정이 아니다. 서비스가 상태 행을 나중에 바꿔 표식이 사라지면 기대 묶음과 달라서 그 계정은 건너뛰고, 완료가 아니다. 사본 행을 이관이 만든 것으로 오인해 지우지 않는다.
- 잔여 확인(G-9): 사본 행만 남는 것은 정상이다. 이번 되돌리기가 지운 계정에 상태 행 밖의 항목이 남으면 미완료다.
- 한계(G-9): 되돌리기 뒤 사본 행의 `updatedAt` 등 나머지 속성 차이는 역변환 비교에서 따로 세지 않는다(미구현). 적재 뒤 재비교는 세 값만 본다.
- "새로 만듦"은 CREATED 출처 표식으로 판정한다. "이미 같음·불일치·격리"는 실행 보고서에만 남긴다.
- 묶음 상한: 계정 묶음 항목 수가 100(`DynamoIdentityTransferTarget.MAX_TRANSACT_ITEMS`, `identity-transfer-tool`)을 넘으면 그 계정만 `GROUP_TOO_LARGE`로 격리하고 쓰지 않는다. DynamoDB Local 시험: 외부 계정 47개(묶음 99항목)는 쓰고, 48개(묶음 101항목)는 쓰기 전에 격리한다. 묶음 항목 수는 `5 + 2 × 외부 계정 수`라 현재 변환기 모양으로는 정확히 100항목 계정을 만들 수 없다. 100 경계는 생성자 상한을 N과 N-1로 바꾼 시험으로 확인한다.
- 실행 id 알림: `IdentityTransferRunner.run(options, runIdListener)`은 쓰기 시작 전에 실행 id를 호출자에게 알린다. 프로세스가 쓰기 도중 죽어도 호출자는 이 id로 `rollbackRun`을 돌릴 수 있다. 보고와 로그에는 실행 id 외의 식별자(계정 값)를 담지 않는다.
- 한계: 되돌리기 목록은 실행 프로세스 메모리에만 있다. 목록을 잃어도 `rollbackRun`이 표식으로 다시 찾는다. 다만 복구는 원천 값으로 기대 묶음을 다시 만들므로, 이관 뒤 원천이 바뀐 계정은 건너뛴다.
- 이전 도구 버전 실행(RPL-565 G-9 이전, 표식 없음): `rollbackRun`은 표식으로 계정을 찾으므로 이 실행의 계정을 찾지 못한다. `rollbackAllRuns`는 원천 계정의 identity 항목이 남는 것을 `ACCOUNT_ITEMS_LEFT`로 세어 완료로 보고하지 않는다. 이 계획은 그런 계정이 0개라고 가정한다. 운영 전에 대상에 표식 없는 이관 항목이 있는지 확인해야 한다(미확인).

### 3.7 재비교와 쓰기 동결 (실제 이관 전 필수 조건, RPL-601 F5·F7)

- 재비교(`IdentityFullRecheck`)는 쓰기를 멈춘 상태에서만 판정한다. 쓰기가 계속되면 "일치"는 그 순간의 사진일 뿐이다.
- 고아 항목(상태·ACCT# 항목이 없는 EMAIL#·LOGIN#·EXT# 등)은 찾지 못한다. 그래서 `complete()`가 참이어도 "고아 없음"의 증명이 아니다. 결과 설명은 "열거된 계정 안에서 차이 없음"이다.
- 이 두 한계는 코드로 닫지 않는다(F7). 실제 이관 전 필수 조건으로 둔다: (1) 이관 기간 동안 원천·대상 쓰기 동결, (2) 동결 뒤 전체 재비교, (3) 고아 검사를 별도 절차로 수행하거나 고아가 없음을 확인하는 운영 절차.
- 실행 표식을 쓰는 이관 실행 자체가 대상에 쓰므로, 되돌리기와 재비교는 같은 동결 구간 안에서 돌린다.
- 운영 대상 구현: `identity-transfer-tool` 모듈의 `DynamoIdentityTransferTarget`. 이 모듈은 identity 모듈 밖의 운영 전용 모듈이며 app이 조합하지 않는다(루트 `verifyModuleBoundaries`가 검사). 서비스 산출물에 들어가지 않는다. 이유: identity 메인 코드는 `GetItem`·`PutItem`·`UpdateItem`·조건 검사만 쓸 수 있고(`AccountStatusArchitectureTest.identityUsesOnlyTheGrantedDynamoDbActions`), Scan·Query·Delete는 회원 서비스 IAM 범위를 넘는다. 테이블 이름과 클라이언트는 생성자로 받는다. Spring Bean, 실행 진입점, 기본 자격 증명 체인은 없다. 재시도 원칙: 결과를 모르는 쓰기·삭제는 자동으로 다시 하지 않고 "결과 확인 못 함"으로 멈춘다. SDK 자동 재시도는 끄지 않는다. 두 쓰기는 조건부라 재시도가 두 번 적용되지 않는다. 운영 클라이언트의 재시도 횟수는 이 클래스 밖에서 정해지므로 운영 설정에서 따로 확인한다. 실제 DynamoDB 대상 시험은 NOT_RUN이다.
- 이전 HEAD(03933d67, 별도 `XFER#` 항목)로 DEV 대상에 쓴 적이 있으면 `XFER#` 행이 남는다. 이관 전에 확인하고 정리 절차를 둔다(N5). 이 행은 pk에 계정 UUID를 담는다.

### 3.8 계정 묶음 읽기, 취소 원인, 재시도 (RPL-601 강화)

- 읽기 방식: 계정 묶음은 `Target.scanAccountGroups()`가 상태 테이블과 identity 테이블을 끝까지 한 번씩 읽어 만든다. 계정마다 조회하지 않는다. 되돌리기와 전체 재비교는 이 결과를 계정 수만큼 재사용한다. 읽기 횟수는 전체 항목 수에 비례하고 계정 수와 무관하다(시험: DynamoDB Local에서 3계정 되돌리기 드라이런은 scan 2회, query 0회).
- 완전성 근거: 키로는 계정 항목을 다 찾을 수 없다. identity 테이블 키는 `pk`·`sk`이고 상태 테이블 키는 `accountId`다. `EXT#`·`RT#`·`REVOKE_PENDING#` 등은 키에 계정 UUID가 없거나 런타임이 나중에 만든다. 코드와 계약에는 이 테이블의 보조 색인(GSI)이 정의되어 있지 않다. 새 색인은 만들지 않았다. 그래서 키와 문자열 속성 어디에든 계정 UUID가 나오는 항목을 그 계정 묶음에 넣는다. 항목 하나가 여러 계정을 가리키면 모두의 묶음에 넣어 "바뀜"으로 판정한다(보수적).
- 삭제 직전 확인 (ACCT# 구역 재조회): 되돌리기는 스캔으로 만든 묶음과 기대 묶음을 비교한 뒤, 삭제 직전에 그 계정의 `ACCT#<계정>` 구역과 상태 항목만 강한 일관성 Query·GetItem으로 다시 읽는다(`readZone`). 스캔 때와 집합이 다르면(항목이 늘었거나 값이 다르면) 아무것도 지우지 않고 "바뀜"으로 건너뛴다. 이어서 기대 항목의 값과 상태 항목의 회수 속성 4개 부재를 트랜잭션 조건으로 검사한다. 이미 모두 없는 계정은 기존처럼 "이미 없음"으로 센다.
- 적용 뒤 확인 스캔: 적용 실행이 끝나면 두 테이블을 한 번 더 스캔한다. 확인 대상은 지운 계정만이 아니다. `rollback`은 입력 목록의 계정 전체, `rollbackRun`은 원천에 있는 계정 전체다. 상태 항목이 없고 그 계정을 가리키는 항목(키 또는 문자열 속성에 계정 UUID)이 남은 계정은 지우지 않고 `accountsWithLeftoverItems`에 센다. `RollbackReport.complete()`은 적용됐고, 잔여 0이고, 바뀐 계정·회수 표식 계정 건너뛰기가 0일 때만 참이다. `RecoveryReport.fullyRolledBack()`은 `complete()`이고 표식 계정 전부가 지워졌거나 이미 없을 때만 참이다. 원천에 없는 계정이 남긴 항목은 이 확인으로 찾지 못한다(3.8 한계). 삭제 도중 예외로 멈추면 이미 지운 계정 수와 남은 계정 수(확인 스캔 1회, 실패하면 "확인 실패")를 메시지에 적는다. 원래 예외는 원인으로 붙이지 않고, 예외 클래스 이름과 저장소 진단 분류만 메시지에 남긴다. 확인 스캔이 실패하면 예외로 끝내고 완료로 보고하지 않는다. dry-run은 삭제도 확인 스캔도 하지 않는다.
- 전체 스캔 횟수: 되돌리기 한 번(`rollback`·`rollbackRun` 공통)에 스캔은 4회(계정 묶음 읽기 2회 + 적용 뒤 확인 2회)이고, 계정 수와 무관하게 고정이다. 계정마다 추가로 드는 것은 삭제 직전 구역 재조회(Query 1회, GetItem 1회)뿐이다. 시험: 계정 3개와 10개에서 스캔 횟수 같음(4회).
- 남은 틈: 스캔과 삭제 사이에 `ACCT#` 구역 밖에 새로 생긴 항목(키에 계정이 없고 속성에만 계정 UUID가 있는 항목 등)은 삭제를 막지 못한다. 그 계정은 지워지고, 끝난 뒤 확인 스캔이 그 항목을 찾아 건수로 보고한다(지우지는 않는다). 그래서 이 경우는 "완료"가 아니다. 쓰기 동결(3.7)은 계속 필수다. 시험: `keylessItemAddedAfterScanIsNotBlockedButIsFoundAfterTheRunAndNotReportedComplete`.
- 이관 전부터 있던 고아 항목과 다른 실행의 잔여: 이 실행이 쓰지 않은 항목도 확인 스캔에 잡히면 완료를 막는다. 계정 자신의 상태 항목이 없고 그 계정이 원천에 있으면 잔여로 센다. 그래서 `complete()`는 이 실행의 결과만이 아니라 원천 계정 전체의 상태에 달린다. 이런 항목은 지우지 않고 건수로만 보고한다. 원천에 없는 계정의 고아는 여전히 찾지 못한다(위 한계).
- 오류 보고: 원천 읽기·확인 스캔·되돌리기 삭제 실패는 메시지에 예외 클래스 이름과 진단 분류(AWS 오류 코드, 요청 ID, SQLState 중 있는 것)만 남긴다. 쓰기·삭제 어댑터(DynamoDB)는 고정 문구와 예외 클래스 이름만 남기며 AWS 오류 코드와 요청 ID는 남기지 않는다. 원래 예외 객체는 원인이나 억제된 예외로 붙이지 않는다. 접속 문자열·이메일·계정 UUID가 원문 예외에서 새지 않게 하기 위해서다.
- 메모리 한계: 계정 묶음 읽기는 두 테이블 전체를 메모리에 올린다. 계정별로 나눌 수 없다(키에 계정 정보가 없고 색인이 없다). 조건: 실제 이관 전에 회원 수로 크기를 확인한다(두 테이블 항목 수와 항목 크기로 메모리 여유를 계산한다). 크기가 맞지 않으면 색인이나 계정별 집계 항목이 필요하며 Owner 결정이다(새 색인은 만들지 않았다).
- 취소 원인 구분: 트랜잭션 취소의 원인이 모두 `ConditionalCheckFailed`(또는 `None`)이고 조건 실패가 하나 이상일 때만 "바뀜(또는 이미 있음)"으로 본다. `TransactionConflict`, `ThrottlingError`, `ProvisionedThroughputExceeded`, `ValidationError` 등 다른 원인이 하나라도 있으면 결과를 확인하지 못한 것으로 보고 멈춘다.
- 멱등 토큰: 쓰기와 삭제 요청에 `ClientRequestToken`을 넣는다. 토큰은 `w` 또는 `d` 한 글자와 SHA-256(실행 번호, 계정 UUID, 연산 종류)의 앞 31자리다. 계정 UUID 원문은 토큰에 나오지 않는다. AWS 문서 기준으로 같은 토큰의 요청을 10분 안에 다시 받으면 DynamoDB는 처음 요청의 결과를 돌려준다. 그래서 SDK 자동 재시도가 응답 유실 뒤 같은 요청을 보내도 중복 적용이 아니다. 10분이 지난 재시도는 조건 실패로 돌아올 수 있고, 그 경우 실행기는 재실행 때 현재 상태를 다시 비교한다. 토큰 파라미터가 다르면 DynamoDB가 거부하고 결과 미확인으로 멈춘다. 실제 DynamoDB의 토큰 중복 제거는 DynamoDB Local로 확인하지 못했다(NOT_RUN).
- SDK 자동 재시도: 끄지 않는다. 근거: 위 토큰과 조건식 때문에 재시도가 두 번 적용되지 않는다. 운영 클라이언트의 재시도 횟수는 이 클래스 밖에서 정하므로 운영 설정에서 따로 확인해야 한다(NOT_RUN).
- 응답 유실: 쓰기·삭제가 DynamoDB에 적용된 뒤 응답만 잃으면 실행은 멈춘다(결과 미확인). 재실행은 이미 적용된 묶음을 쓰기는 "이미 같음", 삭제는 "이미 없음"으로 센다. DynamoDB Local 시험은 응답 유실을 시험 훅으로 만든다.
- 전체 되돌리기: 실행 번호별 `RecoveryReport.fullyRolledBack()`을 모아 판단하지 않는다. 실행 한 번의 판정은 그 실행의 표식 계정만 본다. 전체 판정은 3.10의 `rollbackAllRuns`로 한다.

### 3.9 PostgreSQL 원천 읽기 (RPL-565)

- 구현: `identity-transfer-tool`의 `JdbcIdentitySource`(운영자 전용 모듈, 서비스 산출물에 없다). 진입점, 접속 설정, DB 주소는 없다. 호출자가 설정과 프로파일을 넘긴다.
- 재사용: `JdbcSourceInspector.inspect`(구조·Migration 이력 확인), `ReadOnlyJdbcConnection`(세션 열기·닫기). 추가한 것은 `openRepeatableRead`(첫 문장에서 REPEATABLE READ, READ ONLY로 트랜잭션을 연다)와 `prepareSelect`뿐이다. `prepareSelect`는 SELECT 문만 받고, `;`(문장 분리)·잠금 절(`FOR UPDATE`, `FOR SHARE`, `FOR NO KEY UPDATE`, `FOR KEY SHARE`)·`INTO`를 거절한다. 이 코드 검사는 보조 장치일 뿐이고, 실제 보장은 DB의 읽기 전용 트랜잭션이다.
- 읽기 전용은 두 겹이다. 코드 검사는 쓰기·잠금 문을 세션 입구에서 거절하는 보조 장치다. 실제 보장은 DB 읽기 전용 트랜잭션이며, 쓰기는 SQLState `25006`으로 거절된다(시험: `transaction_read_only`가 on, UPDATE가 25006으로 거절).
- 스냅샷: 전 페이지를 같은 트랜잭션에서 읽는다. 읽는 도중 다른 세션의 변경과 새 계정은 보이지 않는다(시험 `snapshotDoesNotShowChangesMadeByOthersWhileReadingAndTotalsStayTheSame`).
- 페이지: 계정 UUID 순서(`ORDER BY id`, `WHERE id > ?`). 자격 증명과 외부 계정 행은 그 페이지 계정의 것만 읽는다(`= ANY(?)`). 페이지 경계는 크기 1·2·3·10으로 시험한다.
- 구조 거절: 열기 전에 구조와 이력을 확인하고, 기대와 다르면 행을 한 줄도 읽지 않고 예외다(시험: V1~V5만 적용된 DB). 프로파일 스키마가 리더가 읽는 스키마(`identity`)와 다르면 세션을 열기 전에 거절한다.
- 구조 확인과 스냅샷은 별도 세션이다. 구조 확인 세션은 Migration 이력과 구조만 보고 닫는다. 스냅샷 세션은 그 뒤에 따로 열며, 두 세션 사이의 변경은 스냅샷 세션이 보지 않는다. 그래서 구조 확인 통과가 스냅샷 시점의 구조를 보증하지는 않는다.
- 끊김: 읽기 중 세션이 끊기면 그 세션은 손상 표시가 되고, 이후 호출은 모두 예외다. 끊긴 뒤 이어 읽지 않는다(시험 `brokenSnapshotStopsReadingAndNeverContinuesAndNeverLeaksConnectionText`).
- 오류 보고: 구조 확인·세션 열기·읽기·닫기의 모든 실패(`SQLException`과 `SourceInspectionException` 모두)는 `TransferException`으로 바꾼다. 원래 예외는 원인으로 붙이지 않는다. 메시지에는 예외 분류(클래스 이름, SQLState 등)만 남긴다. 접속 URL과 비밀번호는 메시지에 없다.
- 원천 프로파일: 시험은 `SourceInspectionProfile.canonicalTarget()`(identity 스키마, 체크인 Migration V1~V6)을 쓴다. 실제 원본이 어느 프로파일과 맞는지는 Owner 확인이 필요하다(platform-legacy, carelog-legacy 중 하나일 수 있다). 프로파일을 코드에 고정하지 않았다.
- 시험 환경: T12 왕복은 Testcontainers PostgreSQL 16을 쓴다. 환경 변수 `RPL565_PG_URL`을 주면 그 서버를 쓴다. 합성 데이터만 넣는다.
- 재개(resume): 재개는 새 스냅샷이다. 이전 실행이 읽은 페이지와 이어 읽는 것은 같은 시점의 원천이 아니다. 재개 실행 중에도 원천에 쓰기가 가능하면 전환 근거가 되지 못한다. 전환(cutover) 근거는 처음부터 다시 끝까지 읽은 실행만 인정한다. 전환 전에는 원천 쓰기를 멈추는(write freeze) 것이 필요하다.
- 이메일 정규화: 적재 시 이메일은 정규화된다(trim·NFC·소문자, `DevAiEmail.normalize`). 되돌린 이메일은 원천의 원래 대소문자·공백과 같지 않을 수 있고, 같아야 하는 값은 정규화된 값이다. 시험 기대값은 리터럴이다(BOB 원천 `  Bob@Example.TEST ` → `bob@example.test`).
- 역방향 한계: 전환 뒤 DynamoDB에서 PostgreSQL로 되옮기면 원래 이메일 표기(대소문자·공백)는 복원할 수 없다. 설계 7.2의 "손실 없이 왕복 가능"은 이메일 표기에는 적용되지 않는다. 되옮김 계약을 세우기 전에 Owner 확인이 필요하다.
- 옮기지 않는 원천 항목. 결정 필요 7행을 5개 결정으로 묶었다(shared_signup, product_clients, O-22, O-21, email_snapshot). 항목마다 근거와 상태를 따로 적는다. 인용 문서의 상태는 괄호 안에 적었다.
  - 표 `refresh_token`: **결정됨.** 기존 세션과 refresh는 옮기지 않고 전환 때 재로그인 1회다. 근거: DEC-185 B-3(accepted, 2026-12-22 Owner 결정), 매핑 명세 §1.4(O-16 확정). 계약 발효(main 병합, DEC-179)와 실제 이전·전환 승인은 별개다.
  - 표 `shared_signup`: 결정 필요. 저장 위치는 정해졌다: `SIGNUP#<applicationId>` / `APP` 항목이다(auth 계약 §3.11.2 개정 표기, DEC-170 accepted, 발효 시점은 DEC-193·DEC-194 accepted_with_constraints로 main 병합). 남은 질문은 두 가지다. (가) 기존 행을 옮길지다. V6 전 원본에는 테이블이 없고, 운영 행 존재는 설계 UNK-8이다. (나) 진행 중(IN_PROGRESS) 행이 있으면 두 문서 모두 이관을 진행하지 않는다(설계 7.2, Proposed 추천은 Cutover 연기, 매핑 명세 §1.5c, Draft는 이관 중단). 정할 것은 멈춘 뒤의 처리다(기다릴지, 정리할지, 누가 처리할지). DEC-154(proposed, 계약 개정 초안, 발효 전 효력 없음)는 확정이 아니다. 이 도구는 아직 옮기지 않으므로 설계와 다르다.
  - 표 `product_clients`: 결정 필요(이전 방식 확인). DEC-192(accepted_with_constraints, 2026-12-23)는 DEC-188(accepted_with_constraints)의 제안 "계정 표 5개는 최종 PostgreSQL 구조가 아니다"를 Owner 결정으로 확정했다. 대상은 Carelog 계정 표 5개(`product_clients` 포함)다. 이전 방식은 이 결정에 없다. 근거 자료는 다음과 같다. 매핑 명세 §1.5a(Draft, 테이블에 저장하지 않고 코드 목록을 쓴다). 에픽 설계 7.2(이전하지 않음). serverless 문서 3.11.1·3.11.5(시스템 초기화 데이터는 이전하지 않고 새 저장소에 다시 만들어 값을 비교한다, 작성 측 정리이며 Owner 결정이 아니다). CLIENT# 항목 안은 에픽판에서 빠졌다.
  - 표 `carelog_registration_operation`: 결정 필요. O-22(매핑 명세 §1.5b, 미정). 추천은 옮기지 않음이다. 설계 7.2 추천과 같다. 원문 조건은 "옮기지 않는다. 재요청 확인에 필요한 기간은 먼저 정한다"다.
  - 제품 연결 참고: DEC-185 B-2(accepted)는 제품 연결 항목을 제품 식별자 연결에만 쓴다고 정했다. DEC-188은 Finance를 먼저 연결한다고 정했다. 둘 다 `product_clients` 이전 방식을 정하지 않는다.
  - 열 `external_identities.email_snapshot`: 결정 필요(번호 없음). 매핑 명세 §1.2a 표("옮기지 않음")와 §3(평문 PII, 옮기지 않는다)이다(Draft). DEC-167(accepted, 방향만 확정)은 `EXT#` `emailSnapshot`의 평문 처리를 UNKNOWN으로 남겼다. 설계 4.2와 auth 계약 L.5는 Google 행에 `emailSnapshot`을 쓰지 않는다고 정한다. 이것은 대상 설계의 사실이며, 원천 열을 옮기지 않는 근거는 아니다.
  - 열 `external_identities.updated_at`, `password_credentials.created_at`, `password_credentials.updated_at`: 결정 필요. O-21(매핑 명세 미결 표 §6.1, 신규, 미정). 추천은 옮기지 않고 원본 스냅샷에만 보존하는 것이다.
  - 이 목록이 확정되기 전에는 이관이 전체 완료라고 말할 수 없다. 이 실행 보고서는 위 목록 밖의 읽은 열과 표만 다룬다.
- 한계: 원천에 없는 계정의 고아 항목은 여전히 찾지 못한다(3.8). 읽기 전용 DB 역할의 권한 부여는 운영 설정 대상이며 이 코드가 만들지 않는다. 비밀번호 없는 계정은 변환기가 계정 전체를 거부한다(매핑 명세 O-20, 미정. 원문 조건: 존재 여부를 먼저 집계한다(UNK-K). 있으면 비밀번호 항목 없이 옮기도록 변환기를 바꾸고, 0건이면 지금의 거부를 유지한다). 격리 계정이 남은 상태의 전환 조건은 정해지지 않았다(O-23, 미정. 원문 추천: (가) 격리 0건이어야 전환. 대안 (나) 격리 목록을 Owner가 계정별로 확인하고 롤백 대조에서 따로 처리).

### 3.10 전체 되돌리기 (RPL-565 G-1, PR 215 반영)

- 설계 근거: 계획 문서 5.2, 5.3, 10.2 G-1(harness-foundation-docs 4574a8ce)을 기준으로 맞췄다. 이 저장소에서 설계 원문을 직접 대조하지는 않았다(NOT_RUN, 설계 문서 저장소는 이 워크트리에 없다). 설계보다 엄격하게 정한 부분은 아래 "엄격하게 정한 부분"에 적는다.
- 진입점: `IdentityTransferRunner.rollbackAllRuns(runIds, check, source, pageSize, apply, allowOperatorList)`. 둘째 인자는 `PreloadCheck`다(적재 전 목록과 `firstRun` 표식을 가진다).
- 입력 (a) 실행 ID 목록: 체크포인트의 `runIds`와 같아야 한다. 적용할 때 다르면 아무것도 지우지 않고 예외다. 체크포인트 목록이 없으면 운영자 목록을 쓸 수 있는데, `allowOperatorList`가 참일 때만 허용한다(명시적 선택). 목록이 비었거나 빈 값을 담으면 예외다.
- 입력 (b) 적재 전 점검 결과(`PreloadCheck`): 체크포인트가 없던 첫 실행에서 나왔고(`firstRun`) 점검을 통과한 것(`report().clear()`)만 받는다. 아니면 아무것도 지우기 전에 거절한다. 목록은 쓰기 전에 기록한 사본 행 전체다. 비교는 다섯 값(`version`, `accountStatus`, `devAiAccess`, `revokedAfter`, `mcpRevokedAfter`)이다. 사본 목록은 비어도 된다. 적재 때 쓰는 세 값 비교(3.6)는 바꾸지 않는다.
- 동작: (1) 대상 계정 묶음을 한 번 읽는다. (2) 목록 실행 표식이 붙은 계정마다 원천 값으로 기대 묶음을 만든다. 원천 계정 전체를 끝까지 읽고 변환한다. (3) 적용이면 첫 삭제 전에 체크포인트 위치를 처음으로 되돌려 저장한다(실패하면 아무것도 지우지 않는다). 그다음 3.5·3.6의 비교와 조건부 삭제로 지운다. (4) 적용 뒤 대상을 한 번 더 읽고, 강한 일관성 GetItem으로 원천에서 다시 만든 identity 키를 확인한다. (5) 판정한다.
- 완료 판정: 아래 사유 코드가 하나도 없을 때만 완료다. 사유 코드는 계정 식별자 없이 종류만 보고한다.
  - `ROLLBACK_INCOMPLETE`: 적용됐고, 바뀐 계정·회수 표식 계정 건너뛰기·잔여 항목 중 하나라도 있다.
  - `NOT_IN_SOURCE`: 표식 계정이 원천에 없다. `UNVERIFIABLE`: 표식 계정이 여러 실행 표식을 갖거나, 원천 값으로 기대 묶음을 못 만든 계정이 있다. 원천 읽기가 끝까지 못 간 것은 예외다.
  - `SOURCE_UNCONVERTIBLE`: 원천 변환이나 검증이 실패한 계정이 있다. `UNVERIFIABLE`과 따로 센다. 두 사유 모두 완료가 아니다.
  - `MARKER_OUTSIDE_LIST`: 적용 뒤 목록에 없는 실행 표식이 남은 계정이 있다.
  - `RUN_MARKER_LEFT`: 적용 뒤 목록의 실행 표식이 남은 계정이 있다.
  - `ACCOUNT_ITEMS_LEFT`: 적용 뒤 원천 계정의 identity 항목이 하나라도 남아 있다. 상태 행 유무와 무관하다(`RT#`, EMAIL, LOGIN, PROFILE 등). 사본 행이 남은 계정도 같다.
  - `UNKNOWN_OWNER_ITEM`: 적용 뒤 소속을 알 수 없는 identity 항목이 있다. 원천 계정 묶음에 한정한다.
  - `SOURCE_KEY_LEFT`: 원천에서 다시 만든 identity 키가 강한 일관성 GetItem으로 대상에 남아 있다.
  - `COPY_MISSING_OR_CHANGED`: 적재 전 사본 행이 사라졌거나 다섯 값 중 하나라도 다르다(회수 시각이 낮아지거나 없어지거나 달라진 경우 포함). 사본은 지우지 않는다.
  - `COPY_UNLISTED`: 원천 계정에 적재 전 목록에 없던 사본 행이 남았다. 원천 밖 계정의 행은 판정에 영향이 없다.
  - `NOT_APPLIED`: dry-run이다.
- 체크포인트: 판정이 참이고 적용했을 때만 실행 ID 목록을 비운다. 판정이 거짓이면 목록은 남기고, 위치는 처음으로 되돌린 상태로 둔다. 그래서 다음 쓰기 실행은 처음부터 다시 비교한다. 적용 중 실패하면 목록을 남긴다.
- 한계(NOTE G, 설계 G-1로 해결): 함께 되돌린 실행 집합은 실행 기록에 표시된다. 같은 집합을 다시 주면 저장된 목록으로 판정을 다시 하고, 삭제 0건이고 상태가 그대로면 완료다. 표시는 삭제가 끝난 뒤에만 쓰므로, 같은 집합의 표시가 일부만 저장돼도 같은 되돌리기를 다시 실행하면 나머지 표시를 채우고 끝난다(N1). 표시가 하나라도 남은 체크포인트로는 쓰기 실행이 이어 하지 않는다. 되돌린 실행과 아닌 실행이 섞인 집합, 되돌린 집합의 일부, 같은 이관의 첫 실행이 둘인 집합, 실행 기록이 없는 id는 지우기 전에 거절하며 사유 코드를 따로 낸다(3.12).
- 0건: 목록의 실행이 표식을 하나도 안 남겼어도 정상이다(0건 실행). 같은 집합을 두 번 되돌리면 두 번째는 삭제 0건이고, 저장된 목록으로 같은 판정을 낸다. 판정이 거짓이면 새 이관이 시작됐거나 항목이 남은 것이거나, 정상 업무로 사본 행이 바뀐 것(`COPY_MISSING_OR_CHANGED`)이다. 세 경우 모두 거짓 쪽이라 안전하다.
- 보고: 개수와 사유 코드, 그리고 실행 ID별 결과(표식 계정 수, 삭제 수, 건너뜀 수, 이미 없음 수)를 담는다. 계정 식별자·이메일·회원 번호는 담지 않는다.
- 엄격하게 정한 부분(설계보다 엄격): 설계는 회수 시각이 낮아지거나 없어진 경우를 거짓으로 적었다. 이 계약은 다섯 값 중 달라진 것이 있으면(높아진 경우 포함) 거짓으로 둔다. 회수 뒤에 시각이 늘어난 것도 사본 행이 바뀐 것이므로 완료로 보고하지 않는다.
- 한계: 원천에 없는 계정의 고아 항목은 여전히 찾지 못한다(3.8). 사본 목록은 호출자가 준 값이고 적재 전 기록과 묶이지 않는다. 판정에만 쓰고 삭제에는 쓰지 않는다. 출처 기록은 실행 기록 저장소(G-2)에서 묶는다. 쓰기 동결(3.7) 구간에서만 돌린다. 런타임이 이관 뒤 만든 표식 없는 상태 행은 `COPY_UNLISTED`로 보여 완료가 아니다. 실행 진행 저장소(G-2)와 실행 명령(G-6)은 이번 범위 밖이다. IAM과 Terraform은 바꾸지 않는다.

### 3.11 적재 전 점검 (RPL-565 G-4)

**진입점.** `IdentityTransferRunner.preloadCheck(kind, syntheticCopies)`는 읽기 전용이다. 결과는 `PreloadCheckReport`(건수와 사유 코드)와 `preloadCopies`(적재 전 사본 목록, 다섯 값)로 나뉜다. 보고서와 목록은 toString에 계정 번호를 싣지 않는다. 목록은 저장하지 않는다(저장은 G-2).

**쓰기 실행은 점검을 스스로 먼저 돌린다.** `run(options)`에서 쓰기 실행(`Options.write`)은 실행 id를 알리기 전, 체크포인트를 읽고 저장하기 전, 대상에 쓰기 전에 점검한다. 사유가 하나라도 있으면 `TransferException`으로 멈춘다. 이때 쓰기 0건, 체크포인트 변경 0건, 실행 id 목록 변경 0건이다. 점검을 건너뛰는 선택지는 없다.

**준비용과 운영은 호출자가 명시한다.** `PreloadKind`는 `STAGING`(준비용)과 `OPERATING`(운영)뿐이다. 쓰기 실행은 kind가 없으면 만들 수 없다(기본값 없음). 준비용이라고 주면 0건 검사가 적용되므로, 운영 테이블에 잘못 주어도 멈춘다. 점검 실행(`Options.dryRun`)은 kind가 없고 준비용 0건 검사를 하지 않는다. 운영 점검 결과는 `preloadCheck(...)`로 따로 받는다.

**규칙(설계 4.1, 4.2, 4.3, 10.2 G-4).**
- 준비용 0건 검사: kind가 `STAGING`이고 체크포인트가 없는 첫 실행에서만 한다. 두 테이블 전체에서 합성 사본 행(테이블·키 기준)을 뺀 나머지가 0건이어야 한다. 계정 번호가 없는 항목도 센다(`STAGING_NOT_EMPTY`).
- 실행 표식(`xferRunId`): 체크포인트의 실행 id 목록에 있으면 정상이다. 목록 밖 표식이 있으면 멈춘다(`RUN_MARKER_PRESENT`).
- `XFER#` 항목: 있으면 멈춘다. 계정 번호 유무와 무관하다(`XFER_ITEM_PRESENT`).
- 키 겹침(4.2의 1번): 원천에서 만들 `identity` 키가 대상에 있고, 그 항목이 목록의 표식 소속이 아니면 멈춘다(`IDENTITY_KEY_OVERLAP`).
- 원천 계정 번호가 나오는 다른 `identity` 항목(4.2의 1번): 원천 키 밖의 항목이 원천 계정 소속인데 목록 소속이 아니면 멈춘다(`SOURCE_ACCOUNT_ITEM`).
- 같은 이메일을 포함한 원천 내부 키 중복: 변환된 계정들 사이에 같은 키가 두 번 생기면 멈춘다(`SOURCE_DUPLICATE_KEY`). 이메일 잠금 키가 같아지는 경우도 여기서 잡힌다.
- 사본 행 세 값 비교(4.3): 표식 없는 사본 행이 원천 계정과 `version`·`accountStatus`·`devAiAccess` 중 하나라도 다르면 멈춘다(`COPY_ROW_MISMATCH`). 같으면 identity만 쓰는 경로로 간다(기존 `copyRowLoad`).
- 적재 전 사본 목록(4.3): 원천 계정의 사본 행(표식 없음)을 다섯 값(`version`, `accountStatus`, `devAiAccess`, `revokedAfter`, `mcpRevokedAfter`)으로 담는다. 대상에만 있는 계정은 담지 않는다(3.11 참고). 이 목록을 `PreloadCheck`에 실어 `rollbackAllRuns`에 그대로 넣는다. 시험 `g4MixedCopyAndNoCopyAccountsCheckLoadAndWholeRollbackCompleteOnRealEngine`가 이 왕복을 확인한다.

**새 거절 사유(RPL-565 G-5, MAJOR-1).** 사본 목록과 대상 전용 계정에 관한 두 사유다. 계정 식별자와 값은 출력하지 않는다.
| 사유 | 나오는 곳 | 뜻 | 처리 |
| --- | --- | --- | --- |
| `COPY_NOT_IN_SOURCE` | `check`(사유 출력, 종료 1), `load`(사유 출력, 종료 2) | 사본 목록의 계정이 원천 계정 집합에 없다(원천에서 지워졌거나 잘못 적힘) | 쓰기 전 거절. 사본 행을 목록에 넣지 않는다 |
| `TARGET_ONLY_IN_STAGING` | `load`(첫 적재, 목록을 쓰기 전) | 준비용 첫 적재인데 대상 전용 계정이 있다 | 쓰기 전 거절. 목록을 쓰지 않는다(종료 2) |
- 원천에 있지만 사본 목록에서 빠진 계정: 그 계정의 대상 행은 목록 밖의 잔여 항목이 된다. 준비용 0건 검사(`STAGING_NOT_EMPTY`)가 막는다. 이 규칙은 바꾸지 않았다. 시험: `aSourceAccountLeftOutOfTheCopyListIsLeftoverAndRefusedBeforeAnyWrite`(검사 종료 1, 적재 종료 2, 두 표 그대로).
- 적재 명령의 사유 출력: `load`는 점검이 막으면 사유 코드를 출력한다(RPL-565 G-5에서 추가). 점검 명령 `check`와 같은 사유를 보인다. 점검은 실행기에서 두 번 돈다(MINOR-A). 명령 `load`는 실행기 호출 전에 한 번(잠금 밖), 쓰기 실행(`run(Options.write)`)은 잠금을 잡은 뒤 실행 안에서 한 번 더 돌린다. dry-run(`run(Options.dryRun)`)은 점검을 돌리지 않는다(쓰기 분기 밖, 코드 확인). 별도 `dry-run` 명령은 없다.

**이어 하기와 점검 실행.** 준비용 0건 검사는 하지 않는다. 표식 검사는 목록 안 표식을 정상으로 본다. 목록에 있는 표식의 항목과 같은 계정의 잠금·로그인·자격 행은 이미 옮긴 것이므로 겹침으로 보지 않는다. 이 규칙은 설계 4.1의 "이어 하기와 점검 실행에는 적용하지 않는다"와 4.2의 "이미 쓴 항목이 있는 것이 정상이다"에서 끌어낸 것이다. 설계가 직접 규정한 문장이 아니므로 근거로 적는다. 체크포인트가 끝까지 읽힌 뒤 처음부터 다시 비교하는 실행도 같은 규칙을 쓴다(목록 안 표식은 정상).

**계정 소속 판정(키 소속).** `accountOf`는 다음 항목을 계정에 붙인다. `ACCT#<id>`(PROFILE, CRED#, LOGINFAIL, EXT#, AUDIT#, EMAILCODE, CONSENT_TERMS# 등), `REVOKE_PENDING#<id>`, `GSESS#<id>`(세션 항목), 그리고 `accountId` 속성이 있는 항목(EMAIL#·LOGIN# 잠금 항목, RT#, GSESS_TOKEN#, EXT 역참조). 계정 번호가 없는 항목(RL#, MAILLIMIT# 등)은 소속이 없으므로 운영 점검을 막지 않는다. GSIGNUP# 재동의 대기 행은 `accountId`를 가지므로 계정 소속이다(소비한 뒤에도 TTL까지 남는다). 원천 계정의 재동의 대기 행은 `SOURCE_ACCOUNT_ITEM`으로 운영 적재를 막는다.

**읽기와 쓰기 사이의 변경.** 점검은 두 테이블을 강한 일관성 읽기(`consistentRead`)로 끝까지 읽는다. 읽기가 실패하면 예외로 멈추며 통과로 보지 않는다. 점검과 실제 쓰기 사이에 바뀐 항목은 기존 조건부 쓰기(`attribute_not_exists`, 기대 값 비교)가 막는다. 점검은 그 사이의 변경을 막지 못하므로 쓰기 동결이 필요하다는 3.7을 따른다.

**원천 변환 실패.** 변환이 안 되거나 검증이 실패하는 원천 계정은 건수(`sourceUnconvertible`)로만 보고하고 점검을 멈추지 않는다. 이는 기존 REJECTED 처리와 같다. 그 계정은 쓰이지 않고 완료는 거짓이 된다(설계 5.2의 4번: 건너뛴 계정이 있으면 미완료). 설계 4.2의 "하나라도 어긋나면"은 4.2에 적힌 세 검사(겹침·사본·표식)를 가리킨다고 읽었다. 변환 실패까지 적재를 막을지는 설계가 정하지 않았다. 확정이 필요하면 Owner 결정이다.

**아직 없는 것.** 사본 행과 원천 계정 번호 외의 대상 전체 대조(4.4의 전체 재비교)는 이 절의 범위가 아니다. 점검 결과 목록의 저장은 3.12(G-2)에서 다루고, 실행 명령(G-6)은 아니다.

**보고 건수(사유가 아니다, 읽기용).**
- `keylessItems`: 계정 번호가 없는 대상 항목 수(RL#, MAILLIMIT# 등 원천 밖 서비스 항목). 막지 않는다.
- `targetOnlyAccounts`: 원천에 없고 대상에만 있는 계정 수. 상태 행만 있는 계정과 identity 항목만 있는 계정을 모두 센다.

**적재 전 목록(MINOR-2, MINOR-3).**
- 목록은 원천 계정의 사본 행만 담는다. 변환이 안 되는 원천 계정의 사본 행도 든다.
- 대상에만 있는 계정은 목록에 넣지 않는다. 되돌리기가 남의 계정 변화를 막는 사유가 되지 않게 하기 위해서다.
- 한계(MINOR-C): 설계 4.3과 G-5는 대상 전용 계정의 계정 단위 목록을 요구한다. 지금은 건수(`targetOnlyAccounts`)만 센다. 계정 단위 목록은 G-5에서 `PreloadCheck`에 추가하며, 운영 적재 전에 반드시 필요하다.
- 목록은 `PreloadCheck.firstRun()`이 참일 때만 되돌리기에 넘어간다(체크포인트가 없던 첫 실행에서 나온 목록). 아니면 되돌리기는 아무것도 지우기 전에 거절한다.
- 쓰기 실행은 첫 쓰기 전에 목록을 호출자에게 넘긴다(`run(options, runIdListener, preloadListener)`). 넘기다 실패하면 체크포인트도 쓰기도 일어나지 않는다. 실행 결과(`RunResult.preload`)에도 같은 목록이 든다.

**원천 총수(MINOR-4).** 점검이 원천을 끝까지 읽은 계정·자격 증명·외부 계정 행 수가 점검 시작과 끝의 원천 총수와 같아야 한다. 같지 않거나, 총수를 알 수 없거나, 점검 도중 총수가 바뀌면 `SOURCE_INCOMPLETE`로 막는다.

**한계와 이관 대상.**
- 역방향(MINOR-1): 운영(OPERATING) 점검을 준비용 테이블에 주면 준비용 0건 검사를 하지 않으므로 막지 않는다. 이 한계는 G-6(실행 명령)에서 막는다. `m1_operatingCheckIsNotBlockedByStagingLeftoverUntilG6AndCountsKeylessItems`가 이 한계를 고정한다.
- 사본 비교(NOTE 4): 합성 사본 행 제외는 키만 비교한다. 종류와 내용은 보지 않는다.
- 끝 위치 초기화 저장(NOTE 5, G-2로 해결): 끝 도달 표시를 먼저 저장하고, 그 뒤 끝 위치를 비운다. 표시나 초기화 저장이 실패하면 실행은 예외로 멈춘다. 다음 실행은 직전 실행에 끝 도달 표시가 있으면 처음부터 다시 읽는다(0건을 완료로 읽지 않는다). 3.12 참고.

### 3.12 실행 기록 저장소 (RPL-565 G-2, 검수 지적 반영)

**목적.** 중단·재개·되돌리기가 "어느 실행이 무엇을 썼는지"와 "첫 실행의 적재 전 목록"을 잃지 않게 한다. 실행 기록은 체크포인트와 따로 저장하며, 이관 대상 두 테이블(identity, account-status)과 다른 전용 테이블 하나를 쓴다.

**구현 위치.** 포트는 `IdentityTransferPorts.RunStore`(`CheckpointStore` 확장)다. 판정 규칙은 `RunStore.decide` 한 곳에 있고, 저장소는 실행 정보(`runInfo`)만 준다. 어댑터는 `identity-transfer-tool`의 `DynamoRunStore`뿐이다. 테이블 생성, IAM, Terraform은 이 변경에 없다.

**테이블 구조(실행 기록 테이블 하나, 키 pk(S) 해시 · sk(S) 범위).**

| pk | sk | 내용 |
| --- | --- | --- |
| `CHECKPOINT` | `CURSOR` | 체크포인트. `ver`는 저장마다 1 오르고, 읽은 `ver`일 때만 쓴다(조건부 쓰기). |
| `LOCK` | `RUN` | 실행 잠금(소유자 `owner`, `writeId`). 자동 만료가 없다. |
| `RUN#<실행 id>` | `RECORD` | `firstRun`, `firstRunId`(이관의 첫 실행 id), `startedAt`, `endedAt`, `endedCounts`(결과 건수), `chunks`, `copies`, `reachedEnd`, `rollbackGroup`(함께 되돌린 집합, 정렬 후 쉼표. 실행 id에 쉼표가 있으면 저장을 거절한다), `rolledAt`, `rollbackCounts`(되돌리기 결과 건수). |
| `RUN#<실행 id>` | `LIST#<6자리 번호>` | 적재 전 목록 조각. 조각당 기본 100건. |
| `INDEX` | `RUNS` | 실행 id 집합(string set). `ADD`로 갱신하므로 동시에 써도 id를 잃지 않는다. 체크포인트를 비운 뒤에도 남는다. 한계(NOTE i): 실행 id 하나당 약 40바이트라 항목 한도 400KB에서 약 1만 회 실행까지 담는다. 이관 용도로는 충분하지만 이 한도를 넘으면 색인을 나눠야 한다. |

**최소 권한(실행 기록 테이블에만 필요).** GetItem(강한 일관성), PutItem(잠금·체크포인트·기록은 조건부, 목록 조각은 조건 없음), UpdateItem(조건부, 색인은 `ADD`), DeleteItem(`CHECKPOINT`·`LOCK`만), Query(`RUN#<id>` 아래 `LIST#` 접두사, 강한 일관성). Scan, BatchWrite, CreateTable, UpdateTable, DeleteTable은 실행 중에 필요 없다. 이관 대상 두 테이블에는 권한을 새로 주지 않는다.

**보호 데이터.**
- 저장하는 값은 계정 번호와 다섯 값(`version`, `accountStatus`, `devAiAccess`, `revokedAfter`, `mcpRevokedAfter`)뿐이다. 이메일, 해시, 로그인 ID, 외부 식별자는 저장하지 않는다(시험 `storedListHoldsOnlyAccountIdAndFiveValues`).
- 예외 메시지와 로그에는 종류(한글 고정 문구)만 담는다.
- 400KB 항목 한도: 조각을 100건으로 나눈다. 실제 최대 크기 계정 값으로 측정하지는 않았다(NOT_RUN).

**잠금 규칙.**
- 쓰기 실행은 점검보다 먼저 잠금(`LOCK/RUN`)을 잡고, 체크포인트 읽기, 점검, 기록 저장, 쓰기가 끝날 때까지 쥔다. 어디서든 실패하면 푼다. 점검 실패도 같다. 점검 실패 때는 대상, 체크포인트, 기록을 바꾸지 않는다.
- 적용하는 되돌리기(`rollback`, `rollbackRun`, `rollbackAllRuns`)도 잠금을 잡고 끝나면 푼다. 점검만 하는 dry-run은 잡지 않는다.
- 잠금 해제는 소유자가 맞을 때만 한다. 정상 종료(`endRun`), 실행 중 예외, 되돌리기 종료에서 푼다. 자동 만료는 없다.
- 한계(NOTE e): 잠금 저장의 응답이 유실되고 확인 읽기도 실패하면 예외로 멈추고 잠금은 남는다. 실행 id가 아직 알려지지 않아 운영자는 소유자를 알 수 없다. 막히는 쪽으로 닫힌다.
- 잠금 보유자는 `lockHolder()`로 소유자, 종류(TRANSFER 쓰기 실행, ROLLBACK 되돌리기), 잡은 시각(UTC)을 읽는다. 되돌리기 뒤 해제가 실패하면 되돌리기는 완료가 아니라 예외로 끝나며, 메시지에 잠금 소유자를 적는다(N2).
- 프로세스가 죽어 남은 잠금은 운영자가 `releaseRunLock`으로 푼다. **푸는 것은 살아 있는 이관이 없고 프로세스가 끝났는지 확인한 뒤에만 한다.** 확인 없이 풀면 살아 있는 이관이 대상에 쓰는 동안 되돌리기가 끼어들 수 있다(남은 위험, 아래 한계).

**쓰기 시작 순서와 실패 규칙.**
1. 잠금을 잡는다(이미 잡혀 있으면 거절).
2. 점검(`preloadCheck`)을 한다. 사유가 있으면 멈춘다.
3. 원천·대상 식별값과 체크포인트를 읽는다. 식별값이 다르면 거절한다.
4. 첫 실행 표시(`check.firstRun`)와 체크포인트 유무가 어긋나면 쓰기 전에 멈춘다.
5. 체크포인트의 실행 id가 되돌린 집합이면 이어 하지 않는다. 같은 되돌리기를 다시 실행해 체크포인트를 비운다(거절 사유 "되돌린 실행의 체크포인트가 남아 있어 이어 하지 않는다").
6. 실행 id를 알린다. 목록 조각, 실행 기록(`RECORD`), 색인(`INDEX`) 순서로 저장한다. 하나라도 실패하면 예외로 멈추고 대상 쓰기는 0건이다. 잠금은 푼다.
7. 체크포인트 저장과 대상 쓰기를 한다.

- 실행 기록은 목록 조각 뒤에 쓴다. 조각이 중간에 끊기면 기록이 없으므로 목록은 완전하다고 읽히지 않는다.
- 목록이 완전하다는 판정은 `RECORD`의 조각 수와 사본 수가 실제 조각과 맞을 때만 한다.

**되돌리기 판정(`RunStore.decide`).** 실행 id 집합을 받아 저장된 첫 실행 목록을 쓸 수 있는지 정한다. 사유 코드는 다음과 같다.

| 사유 | 뜻 | 되돌리기 |
| --- | --- | --- |
| `UNKNOWN_RUN_ID` | 실행 기록이 없는 id가 있다(또는 첫 실행이 없다) | 거절. 지우지 않는다 |
| `TWO_FIRST_RUNS` | 집합 안에 첫 실행 표시가 둘이다 | 거절 |
| `MIXED_MIGRATIONS` | 서로 다른 이관의 실행이 섞였다 | 거절 |
| `NO_FIRST_RUN` | 첫 실행이 첫 실행 표시가 아니다 | 거절 |
| `LIST_INCOMPLETE` | 첫 실행 목록의 조각이 빠졌다 | 거절 |
| `PARTIAL_SET` | 되돌린 집합의 일부만 주었다 | 거절 |
| `MIXED_SET` | 되돌린 실행과 아닌 실행이 섞였다 | 거절 |
| (사유 없음) | 되돌리기 전 일부 집합(예: [R2]만), 체크포인트 없음 + 운영자 목록 옵션 | 실행하고 판정은 거짓이다. 설계 G-1의 "R2만 되돌리면 거짓" 기준. 체크포인트가 있으면 목록이 달라 적용 전에 거절한다 |

- 완료된 집합과 정확히 같은 집합은 사유 없이 통과한다. 저장된 목록으로 판정을 다시 하고, 삭제 0건이고 상태가 그대로면 완료다.
- 되돌리기가 끝나면 집합을 표시하고(`markRolledBack`, 결과 건수 기록), 그 뒤 체크포인트를 비운다. 표시와 비우기 사이에 멈춰도 같은 되돌리기를 다시 실행하면 끝까지 간다. 그 사이에 쓰기 실행은 이 체크포인트를 이어 하지 않는다(위 쓰기 시작 5번).
- 체크포인트가 없어도 집합이 되돌린 집합과 정확히 같으면 운영자 목록 옵션 없이 저장 기록으로 판정한다.

**응답 유실과 조건 실패(SDK 자동 재시도 포함).**
- 쓰기는 `writeId`를 붙인다. 응답이 유실되거나 조건 실패가 오면 강한 일관성 읽기로 `writeId`를 확인한다. 자기 것이면 저장된 것으로 보고 진행한다(시험 `conditionalFailureAfterStoredWriteReadsBackByWriteId`). 자기 것이 아니면 멈춘다. 같은 내용을 다시 쓰지 않는다.
- 색인 `ADD`는 같은 값을 더해도 같으므로, 응답이 유실되면 색인에 id가 있는지 확인하고 없으면 멈춘다.
- 목록 조각 쓰기는 읽기 확인을 하지 않는다. 응답이 유실되면 실행이 멈추고, 기록이 없으므로 그 조각은 읽히지 않는다.

**끝 도달 표시(NOTE 5, MINOR-3).** 끝 위치를 비우기 전에 `reachedEnd`를 저장한다. 표시나 비우기 저장이 실패하면 실행은 예외로 멈춘다. 다음 실행은 직전 실행에 이 표시가 있으면 처음부터 다시 읽는다. 0건을 완료로 읽지 않는다(시험 `rerunAfterEndPositionResetFailureReadsFromStartAndIsComplete`).

**시험 기준표.** 각 규칙을 끈 임시 변경(mutation)으로 대응 시험이 실패하는지 확인했다. 파일은 바이트 단위로 복원했다.

| 기준 | 시험 | 결과 | 규칙을 끈 변경 |
| --- | --- | --- | --- |
| 쓰기 중 중단 뒤 새 프로세스가 이어 적재, 두 실행 id를 읽음 | `interruptResumeThenFullRollbackWithNewAdapterAndRunner` | PASS | B(집합 표시 끄기) FAIL |
| 실행 기록 저장 실패, 대상 쓰기 0건, 잠금 해제 | `runRecordSaveFailureWritesNothingToTargetAndReleasesLock` | PASS | 이전 라운드 M1 FAIL(이번 라운드 미재실행) |
| 목록 일부 저장, 기록 없음, 대상 쓰기 0건 | `partialListSaveLeavesNoRecordAndWritesNothingToTarget` | PASS | 이전 라운드 M7 FAIL(이번 라운드 미재실행) |
| 색인 저장 실패, 대상 쓰기 0건 | `indexFailureWritesNothingToTargetAndReleasesLock` | PASS | G(색인 쓰지 않음) FAIL |
| 색인 응답 유실, 저장됨, 다시 쓰지 않음 | `indexLostResponseStoredIsNotRewritten` | PASS | G FAIL |
| 되돌리기 판정 사유 구분 | `lookupRefusalReasonsAreDistinctAndRolledSetsPassOnlyWhenExact`, `listIncompleteIsRefusedWhenAChunkIsMissing` | PASS | 판정 규칙 변경은 시험 대상 |
| 동시 실행: 잠금 명시 해제 전 거절, 다른 소유자 해제 불가 | `secondRunLockIsRefusedUntilItsOwnerReleasesIt` | PASS | 이전 라운드 M2 FAIL(이번 라운드 미재실행) |
| 체크포인트 조건부 저장 | `checkpointSaveRefusedWhenChangedAfterRead` | PASS | 이전 라운드 M3 FAIL(이번 라운드 미재실행) |
| 응답 유실: 저장됨이면 재기록 없이 성공, 아니면 멈춤 | `lostResponseWithStoredRecordReadsBackAndDoesNotRewrite`, `lostResponseWithoutStoredRecordStopsWithoutRewrite` | PASS | 이전 라운드 M4 FAIL(이번 라운드 미재실행) |
| 조건 실패 뒤 자기 writeId면 진행(SDK 자동 재시도) | `conditionalFailureAfterStoredWriteReadsBackByWriteId` | PASS | F(readback 끄기) FAIL |
| 되돌리기 두 번(같은 집합, 완료), 표시와 비우기 사이 중단 뒤 쓰기 거절, 재실행 완료 | `rollbackTwiceAndInterruptionBetweenMarkAndClear` | PASS | A2(정확 집합 예외 끄기) FAIL, H(되돌린 체크포인트 거절 끄기) identity FAIL |
| 되돌리기 중 쓰기 시작 거절, 쓰기 중 되돌리기 거절 | `writeAndRollbackRefuseEachOtherThroughTheLock`(Dynamo), `rollbackRefusedWhileWriteHoldsLockAndWriteRefusedWhileRollbackHoldsLock`(identity) | PASS | C(되돌리기 잠금 끄기) FAIL, D(쓰기 잠금 끄기) FAIL |
| 되돌림 집합 기록과 결과 건수 | `recordCarriesTimesAndRollbackResultAndIndexSurvivesClear` | PASS | B FAIL |
| 끝 위치 저장 실패 뒤 재실행은 처음부터 다시 읽음 | `rerunAfterEndPositionResetFailureReadsFromStartAndIsComplete` | PASS | E(끝 도달 표시 끄기) FAIL |
| 실행 id 없는 되돌리기는 UNKNOWN_RUN_ID로 거절 | `g1_unknownRunIdIsRefusedBeforeAnyDeleteAndTheReasonIsNamed` | PASS | 판정 규칙 변경은 시험 대상 |
| 점검의 첫 실행 표시와 체크포인트가 어긋나면 쓰기 전 거절 | 전용 시험 없음 | NOT_RUN | NOT_RUN(자연스러운 장면이 없음, 아래 한계) |
| 테이블 이름 같음 거절, 목록 민감값 없음, 체크포인트 지우기 후 기록 유지 | `refusesRunTableEqualToATargetTable`, `storedListHoldsOnlyAccountIdAndFiveValues`, `clearKeepsRunRecordsAndPreloadList` | PASS | 이전 라운드 M5, M6 FAIL(이번 라운드 미재실행) |

**한계.**
- DynamoDB Local로만 시험했다. 실제 AWS와 실제 계정 데이터로는 시험하지 않았다(NOT_RUN).
- 400KB 한도는 실제 최대 크기 값으로 측정하지 않았다(NOT_RUN).
- **잠금 강제 한계(남은 위험).** 살아 있는 이관의 잠금을 사람이 풀면, 그 이관이 대상에 쓰는 동안 되돌리기가 끼어들 수 있다. 이 저장소는 대상 쓰기마다 잠금을 다시 확인하지 않는다. 이 위험은 "프로세스가 끝난 것을 확인한 뒤에만 푼다"는 운영 절차로만 막는다.
- **대안 비교(구현하지 않음).** 대상 쓰기 묶음마다 잠금 항목을 `ConditionCheck`로 넣으면 살아 있는 이관의 잠금 소유자를 쓰기 시점에 확인할 수 있다. 비용은 묶음당 항목 1개와 읽기 용량 1 추가다. 묶음 상한 99건은 유지해야 한다(트랜잭션 최대 100항목). 권한은 실행 기록 테이블에 `dynamodb:ConditionCheckItem`을 더하는 것이다. 이 변경은 IAM을 바꾸므로 운영 세션 티켓 대상이며, G-6 전에 결정한다.
- 잠금 해제 운영 명령은 아직 없다(G-6). 죽은 프로세스의 잠금은 `releaseRunLock`을 직접 불러야 풀린다.
- 점검의 첫 실행 표시와 체크포인트 불일치 검사는 방어용이다. 점검과 실행 본체가 같은 체크포인트를 읽으므로 자연스러운 시험 장면이 없다(NOT_RUN).
- 되돌리기 전 일부 집합([R2]만)은 체크포인트가 없고 운영자 목록 옵션을 켠 경우에만 실행한다. 판정은 거짓이고 지우는 범위는 그 집합의 표식뿐이다. 체크포인트가 있으면 목록이 달라 적용 전에 거절한다.
- 되돌린 집합이 하나만 있는 경우(한 실행이 쓴 것이 없음)는 그 집합만 통과한다. 두 번째 실행이 같은 이관에 붙으면 집합이 달라 거절된다(`MIXED_SET`). 이 동작은 보수적으로 닫힌 쪽이다.
- 되돌린 실행의 목록과 기록은 실행 기록 테이블에 남는다. 보존 기간과 정리 정책은 정하지 않았다.
- 원천 계정 범위 목록(G-5)은 이 변경 범위가 아니다.

### 3.13 운영 실행 명령 (RPL-565 G-6)

구현: `identity-transfer-tool` 모듈의 `IdentityTransferOperator`(`main`). 이 모듈은 서비스 이미지에 들어가지 않는다(루트 `verifyModuleBoundaries`가 검사). 명령은 판정 규칙을 새로 만들지 않고 `IdentityTransferRunner`와 `DynamoRunStore`를 부른다.

**구분과 테이블 이름(이름 규칙의 근거).** 사용자는 테이블 이름을 직접 넣지 않는다. 구분과 리허설 번호에서만 만들고, 실행 전에 출력한다.

| 구분 | identity | account-status | 진행 기록(제안, 테이블은 아직 없음) |
|---|---|---|---|
| `stg` (준비용) | `dev-identity-stg-<번호>-identity` | `dev-identity-stg-<번호>-account-status` | `dev-identity-stg-<번호>-transfer-run` |
| `op` (운영) | `dev-platform-identity` | `dev-platform-account-status` | `dev-platform-identity-transfer-run` |

- 준비용 근거: 계획 문서 `identity-migration-staging-and-backup-plan.md`(커밋 4574a8ce) 2.1단계 1행(`dev-identity-stg-<리허설 번호>-identity`, `-account-status`).
- 운영 근거: platform-infra 커밋 1d773364의 `environments/dev/platform/dynamodb-platform.tf`(`${local.platform_table_env}-platform-account-status`), `environments/dev/identity-lambda/variables.tf`(기본값 `dev-platform-account-status`), `environments/dev/platform/dev-pinned.tfvars`(`devai_grant_operator_identity_table_name = "dev-platform-identity"`). 계획 문서 14행의 운영 정의와 일치한다.
- 환경은 `dev` 하나뿐이다. 다른 환경 이름은 만들지 않고 거절한다.
- 진행 기록 테이블 이름은 근거가 없다. 위 이름은 제안이며 테이블은 아직 없다. 실제 생성 전에 운영 세션이 확정한다.
- 리허설 번호는 숫자 1~4자리만 받는다(이 계약이 정한 제한). 준비용 이름은 운영 이름과 겹치지 않는다(시험으로 확인).

**구분과 인자.**
- `--env stg|op` 생략이나 그 밖의 값은 거절한다. 준비용은 `--rehearsal` 필수, 운영은 `--rehearsal` 금지.
- `--aws-account`(12자리 숫자)와 `--region`(예: `ap-northeast-2`)은 필수다. 실제 테이블 ARN이 `arn:aws:dynamodb:<리전>:<계정>:table/<이름>`과 같아야 한다. 첫 읽기 전에 `DescribeTable`로 세 테이블을 확인한다. 진행 기록 테이블은 `status`에서만 없어도 된다.
- 비밀번호는 인자로 받지 않는다. 원천 접속 정보는 환경 변수(`IDENTITY_TRANSFER_SOURCE_JDBC_URL`, `IDENTITY_TRANSFER_SOURCE_USER`, `IDENTITY_TRANSFER_SOURCE_PASSWORD`), 이메일 키는 `IDENTITY_TRANSFER_EMAIL_KEY_ID`와 `IDENTITY_TRANSFER_EMAIL_KEY`(base64)에서 읽는다. 값은 출력하지 않는다. 키를 가져오는 원천(SSM, Secrets Manager 등)은 아직 정하지 않았다(한계).
- 테이블 이름, 엔드포인트를 인자나 환경 변수로 바꾸는 옵션은 없다. 시험 엔드포인트는 시험 코드의 접점에서만 연다.
- 명령은 기본값 `check`(점검)다. 쓰는 명령에는 확인 인자가 필요하다: 적재 `--confirm-write`, 되돌리기 `--run-ids a,b --confirm-rollback`(실행 ID 목록은 명시), 잠금 풀기 `--owner <현재 소유자 값> --confirm-process-ended`. 대화형 입력은 없다.

**명령과 구분 표.**

| 명령 | `stg` | `op` |
|---|---|---|
| `check`(기본) | 체크포인트가 없으면 적재 전 검사(4.2)와 사유 코드를 출력한다. 있으면 4.4의 첫 조건(`switchable`)을 판정한다. 둘 다 쓰지 않는다. 잠금이 잡혀 있으면 판정하지 않는다(종료 1). 판정 중 잠금이 잡히면 그 판정은 쓰지 않는다(종료 1). 판정 전후로 체크포인트와 실행 ID 색인을 비교해 바뀌었으면 그 판정은 쓰지 않는다(종료 1, 판정 줄은 출력하지 않는다). 진행 기록 테이블이 없으면 판정 불가(종료 1) | 가능 |
| `recompare` | 전체 재비교(4.4), 쓰지 않음. 진행 기록 테이블이 없어도 된다 | 가능 |
| `status` | 실행 ID, 체크포인트, 잠금(종류·시각) 보기. 진행 기록 테이블이 없으면 "없음" | 가능 |
| `load` | 적재(`--confirm-write`) | 거절(어떤 인자로도 불가) |
| `rollback` | 되돌리기(목록 명시) | 거절 |
| `unlock` | 잠금 풀기(소유자 정확히 일치 + 확인) | 거절 |

- `op`에서 쓰는 명령은 인자 조합과 관계없이 거절한다(설계 7.2가 정해지기 전까지). 이 거절은 네트워크 호출 전에 끝난다.
- `recompare`(전체 재비교)는 `check`(점검)와 다르다. 기존 `IdentityFullRecheck`를 그대로 불러 설계 4.4의 판정을 낸다. 원천을 처음부터 끝까지 읽고 대상과 양방향으로 맞춘다(원천→대상 비교, 대상만 있는 계정 열거). 체크포인트를 읽지도 쓰지도 않고, 쓰기는 0건이다(클라이언트에 쓰기 메서드가 없는 재비교 타입으로만 접근). 차이가 있으면 미완료(종료 1). 시험: 적재 뒤 `recompare`는 0이고 쓰기 0건, 항목 하나를 바꾸면 1이다.
- 한계(G-5): 운영 테이블에는 회원 서비스가 쓰는 계정이 있어 원천에 없는 계정이 `TARGET_ONLY_ACCOUNT`로 잡힌다. 그래서 운영 구분의 재비교는 통과하지 못하고(종료 1), 명령이 그 주의를 출력한다. G-5(대상 전용 계정 허용 목록)가 정해지기 전까지 운영 재비교는 판정 도구로 쓸 수 없다.
- `unlock`은 현재 소유자 값이 정확히 같을 때만 푼다. 잠금이 없으면 거절한다. 잠금이 `ROLLBACK`인지 `TRANSFER`인지와 잡은 시각은 `status`로 본다.
- `unlock` 확인: 해제 뒤 잠금을 다시 읽는다. 풀렸으면 종료 0이다. 같은 소유자로 남아 있으면 종료 3이다. 다른 소유자의 잠금이 지금 잡혀 있으면 종료 6이다. 출력은 "내 잠금은 없다(해제됐거나 이미 없다). 지금 잠금은 다른 실행의 것이다(종류, 잡은 시각). 풀지 않는다"이고, 소유자 값은 출력하지 않는다. 종료 6은 쓰기 전 거절(2)이 아니다. 해제는 실제로 일어났을 수 있다. 이 출력으로 살아 있는 실행의 잠금을 다시 풀면 안 된다(MINOR-2).
- `check`가 판정하는 것: 체크포인트가 없으면 적재 전 검사(4.2)를 돌려 사유 코드를 출력한다. 통과면 "적재 가능"으로 종료 0, 아니면 종료 1이다. 체크포인트가 있으면 dry-run으로 `switchable()`(4.4)을 판정한다. "4.4 첫 조건 통과(전체 재비교 recompare가 더 필요하다)"이면 종료 0, 아니면 종료 1이다. 첫 줄에 무엇을 판정했는지 적는다. "점검 완료"라고 쓰지 않는다. 진행 기록 테이블이 없어 어느 쪽인지 모르면 두 결과를 모두 "판정 불가"로 출력하고 종료 1이다(0을 내지 않는다). 쓰기는 0건이다. 시험: 적재 전 "적재 가능" 0, 적재 뒤 "4.4 첫 조건 통과" 0, 진행 기록 테이블 없음 1.
- 합성 사본 목록(`--synthetic-copies <파일>`, 준비용 `load`와 `check`에서만, `--env stg`): 설계 4.1·4.3의 사본 행(계정 상태 테이블 행)만 받는다. 형식: 한 줄에 탭으로 나눈 세 칸 `ACCOUNT_STATUS`, 소문자 계정 UUID, `-`(정렬 키 없음). 빈 줄은 건너뛴다. BOM과 CRLF 줄 끝을 받는다. UTF-8이 아니면 거절한다. 파일 크기 상한은 1MiB이고 줄 수 상한은 1000이며, 크기는 내용을 읽기 전에 본다. 같은 키는 거절한다. 식별 테이블(`IDENTITY`) 행은 받지 않는다: 그 행을 목록으로 가리면 0건 검사가 실제 잔여물을 숨길 수 있다. 형식이 틀리면 네트워크 호출 전 종료 2로 거절하며 줄 번호만 알린다(내용·경로는 출력하지 않는다). 체크포인트가 있는 재개에는 `load`와 `check` 모두 쓰기 전에 `SYNTHETIC_COPIES_ON_RESUME`으로 종료 2다. 목록의 사본 행은 첫 적재·점검의 0건 검사에서 뺀다(3.12). 목록에 없는 계정 상태 행은 여전히 잔여로 막는다.

**종료 코드.**
| 코드 | 뜻 |
|---|---|
| 0 | 완료. check는 적재 가능 또는 4.4 첫 조건 통과, recompare는 일치, load·rollback은 완료, unlock은 풀림 |
| 1 | 미완료(판정이 거짓). check의 판정 불가도 여기 든다 |
| 2 | 거절: 인자, 이름, ARN, 운영 쓰기, 확인 누락, 합성 사본 목록 형식, 잠금 소유자 불일치, 원천 구조·이력 불일치(`SOURCE_STRUCTURE_MISMATCH`, 원천을 여는 단계에서 읽기 전에 멈춤), 실행기가 쓰기 전에 낸 거절(고정 사유 코드만 출력) |
| 3 | 오류: 쓰기가 시작된 뒤 실패, 원천·저장소 예외(세부는 출력하지 않음), unlock 뒤에도 잠금이 남음 |
| 4 | 되돌리기는 완료됐으나 잠금 해제 실패(잠금 남음, 소유자 출력) |
| 5 | 되돌리기는 미완료이고 잠금도 남음(완료라고 쓰지 않는다) |
| 6 | 잠금 풀기 뒤 지금 잠금이 다른 실행의 것이다. 내 잠금은 없고 아무것도 더 풀지 않았다(쓰기 전 거절 2와 다르다) |

쓰기가 시작된 뒤의 실패는 2가 아니라 3이다. 실행기 거절은 `RefusalBeforeWrite`(고정 사유 코드)로만 바뀌며, 예외 메시지 원문은 출력하지 않는다.

**자동 재시도(근거).** 명령은 결과를 모르는 쓰기를 자동으로 다시 하지 않는다. AWS SDK의 자동 재시도는 끄지 않는다. 근거는 두 가지다. (1) 요청 토큰: 대상 쓰기 `TransactWriteItems`는 `clientRequestToken`을 붙인다. 토큰은 `DynamoIdentityTransferTarget.requestToken`이 작업 종류, 실행 ID, 계정 UUID의 SHA-256 앞 31자로 만들므로 같은 묶음의 재전송은 같은 토큰이다. DynamoDB는 같은 토큰과 같은 내용의 재전송에 원래 결과를 돌려주므로 두 번 적용되지 않는다. (2) 조건: 모든 쓰기 항목은 `attribute_not_exists`다. 토큰 보존 기간(10분) 뒤의 재전송은 조건 실패로 돌아와 `TransactionCanceledException`이 되고, 조건 실패만이면 '쓰기 조건이 어긋나 쓰지 않았다(항목이 이미 있다). 재실행하면 다시 비교한다'로, 그 밖의 취소 원인이나 SDK 예외는 '쓰기 결과를 확인하지 못했다. 자동으로 다시 쓰지 않는다'로 실패 보고한다. 성공으로 잘못 보고하지 않는다. 실행 기록 쓰기는 조건부이고 `writeId`를 읽어 확인한다(3.12). 재시도 횟수는 클라이언트 기본값이며 운영 설정에서 따로 확인한다.

**실행 방법.** 도구 모듈은 `application` 플러그인으로 주 클래스 `IdentityTransferOperator`를 등록한다. 실행은 `./gradlew -p platform-core :identity-transfer-tool:installDist` 뒤 `platform-core/identity-transfer-tool/build/install/identity-transfer-tool/bin/identity-transfer-tool <명령> --env stg --rehearsal <번호> ...`로 한다. 시작 스크립트는 자바의 종료 코드를 그대로 돌려준다. Gradle `JavaExec`는 실패를 1로 가리므로 쓰지 않는다. 실행 결과(네트워크 호출 없이 거절되는 인자): 인자 없음 → 종료 2, `load --env op` → 종료 2, 계정 번호 11자리 → 종료 2. 한글 출력은 UTF-8 터미널에서 본다(이 실행 환경의 로케일에서는 깨져 보였다). 이 배포 묶음은 서비스 이미지에 들어가지 않는다(app이 구성하지 않고 bootJar가 없다. `verifyModuleBoundaries`가 검사). 로그: 런타임 classpath에는 logback(`logback-classic` 1.5.38)이 있다. 설정이 없으면 루트 로그 수준이 DEBUG라 AWS SDK 요청 로그가 콘솔로 나올 수 있다. 그래서 도구 모듈에 `logback.xml`(루트 WARN)을 둔다. 시험 `IdentityTransferOperatorLoggingTest`가 SDK 요청·와이어 로거가 DEBUG가 아님을 확인하고, 설정을 DEBUG로 바꾸면 실패한다(변이 검사 M9).

**최소 권한(명령이 추가로 쓰는 것).** 두 이관 테이블과 진행 기록 테이블에 대해 `dynamodb:DescribeTable`이 필요하다(ARN 확인). 그 밖의 권한은 3.12의 목록과 3.10·3.11의 읽기·쓰기를 따른다. IAM 변경은 이 저장소가 하지 않는다(운영 세션 티켓 대상).

**한계.**
- 원천 식별이 같은 주소의 다른 서버를 구분하지 못하는 문제(3.2a)는 이번 라운드에서 고치지 않았다. 식별을 더하려면 `pg_control_system()` 권한과 실제 서버 확인이 필요하다. 준비용 적재 전에 해결하거나 운영 절차로 막아야 한다.
- 잠금 해제는 사람이 확인한 뒤에만 한다(3.12 남은 위험). `unlock`은 그 확인을 대신하지 않는다.
- 비밀값 출처(한계): 원천 비밀번호와 이메일 키는 환경 변수(`IDENTITY_TRANSFER_SOURCE_PASSWORD`, `IDENTITY_TRANSFER_EMAIL_KEY`)에서 읽는다. `dev-ai-grant-cli`는 SSM과 Secrets Manager에서 읽으며 두 SDK 모듈을 쓴다. 이 모듈에는 그 의존성이 없고, 새 라이브러리를 더하지 않는다는 조건이라 환경 변수를 유지했다. 위험: 환경 변수는 같은 사용자의 프로세스 환경과 자식 프로세스에 남고, 셸 기록이나 프로세스 목록 도구에 노출될 수 있다. 완화: 값은 출력, 예외, 로그에 나오지 않는다(시험 `secretValuesNeverReachOutputOrErrors`). 운영 실행 전에 SSM 또는 Secrets Manager로 옮기는 것을 Owner가 정한다.
- 엔드포인트 고정: DynamoDB 클라이언트는 `https://dynamodb.<리전>.amazonaws.com`을 빌더에 고정한다. 빌더 값은 `AWS_ENDPOINT_URL`과 프로필의 `endpoint_url`보다 우선하므로 환경이나 설정으로 다른 주소에 보낼 수 없다(`TrustedAwsEndpoints`와 같은 방식, 시험 `dynamoEndpointIsPinnedAgainstEnvironmentOverrides`). 원천 PostgreSQL 주소는 `JdbcSourceConfiguration`의 허용 목록과 대상 변경 URL 거절로 막는다(3.9). 정책 대조: `dev-ai-grant-cli`의 STS, SSM, DynamoDB, Secrets Manager 고정 방식과 같다. 이 명령에 STS나 SSM 호출은 없다.
- DynamoDB Local 시험은 로컬 서버의 ARN 리전 표기(`ddblocal`)만 시험 접점(`Deps.arnRegion`)에서 맞춘다. 운영 접점은 요청 리전을 그대로 쓴다.
- 경계 규칙: `platform-core/build.gradle.kts`의 운영 CLI main 등록부에 `identity-transfer-tool/.../IdentityTransferOperator.java`를 한 줄 더했다. 검사는 여전히 정확한 경로 집합 비교다. 앱이 운영 도구를 구성하면 다른 검사(앱이 모든 기능 모듈을 구성하는지)가 먼저 실패한다. 등록하지 않은 main은 등록부 검사가 실패한다(시험으로 확인).

**완료 기준 대조(설계 G-6).** 준비용 구분에 운영 이름을 넣거나 그 반대는 이름이 구분에서만 만들어지므로 입력으로 불가능하다. 구분 생략은 거절한다. 운영 되돌리기는 `op`에서 거절한다. 시험은 `IdentityTransferOperatorParseTest`(인자 조합, 네트워크 호출 0건)와 `IdentityTransferOperatorDynamoLocalTest`(점검, 적재 중단, 잠금 풀기, 재개, 재비교, 되돌리기 왕복, 잠금 남은 되돌리기 종료 코드 4, ARN 거절)다.

### 3.17 상태 테이블 속도 상한 (RPL-565 write pace)

**근거.** 준비용 상태 테이블은 온디맨드이며 `max_write_request_units = 20`, `max_read_request_units = 100`이다
(platform-infra 커밋 `08f35e2b5af7dd607dd106f5e34512a39d8c0079`의 `environments/dev/identity-transfer-staging/main.tf`,
`account_status` 테이블, 195행 근처). 이 준비용 상태 테이블은 도구만 쓴다. 회원 서비스와 나눠 쓰는 것은 운영 테이블(`dev-platform-account-status`)이다.
운영 상한의 근거: platform-infra `08f35e2b5af7dd607dd106f5e34512a39d8c0079`의 `environments/dev/platform/dynamodb-platform.tf`, `platform_on_demand_max = { read = 100, write = 20 }`(16~19행. 이 파일의 마지막 변경 커밋은 `427e37a02de345d08bbd29c4d0a8479a66c6740f`).
운영 적재 때는 회원 서비스 쓰기와 합친 상한이므로 이 절의 16 WCU/s 예산을 그대로 쓰면 안 된다. 운영 적재는 §7.2 전까지 거절이며, 운영용 예산은 따로 정해야 한다.

**쓰기 계산.**
- 트랜잭션 항목 하나는 쓰기 단위 2개다(표준 쓰기의 2배). 계정 하나의 상태 행 쓰기·조건 확인·삭제는 상태 테이블 동작 1개다 = 2 WCU.
- 상한 20 WCU/s를 그대로 쓰면 10계정/s가 한계다. 이 도구는 16 WCU/s 이하로 맞춘다 = 8계정/s = 동작 하나당 125 ms 간격.
- 간격은 고정 시계열 예약으로 만든다(처음부터 고르게, 몰아 쓰기 없음). 대기 중 인터럽트가 오면 쓰기를 보내지 않고 멈춘다.
- 적용 범위: 상태 테이블에 가는 쓰기(계정 묶음 적재, 사본 행 조건 확인, 되돌리기 삭제, 준비용 `rehearsal-copies`의 PutItem).
  PutItem은 쓰기 단위 1개지만 같은 125 ms 간격을 쓴다(8 WCU/s, 보수적). 식별 테이블과 실행 기록 테이블은 이 상한 대상이 아니다.

**소요 시간(쓰기만, 계산식).**
- 300계정: 300 × 0.125 s = 37.5 s (적재 1회), 되돌리기도 같은 크기.
- 1만 계정: 10,000 × 0.125 s = 1,250 s ≈ 20.8분(적재 1회), 되돌리기도 같은 크기.
- 읽기, 네트워크, 원천 읽기 시간은 포함하지 않는다. 실제 시간은 이보다 길다.

**쓰기 동결 기간(MINOR-2).** 되돌리기와 적재는 상한 때문에 계정 수 × 0.125초 + 스캔 시간 동안 대상에 쓴다. 이 기간 동안 원천·대상 쓰기를 동결해야 한다(3.7의 조건 (1)). 동결을 이보다 짧게 잡으면 안 된다. 예: 1만 계정 되돌리기 ≈ 1,250초 + 스캔 시간.

**중단 뒤 잠금(MINOR-3).** 쓰기 속도 대기 중 중단 신호를 받으면 대기하지 않고 예외로 끝난다(쓰기는 보내지 않는다). 이때 잠금 해제가 실패하면 잠금이 남을 수 있다. 운영자 조치: `status`로 잠금과 실행 ID를 확인하고 `unlock --owner <실행 ID>`로 푼다(3.13). 풀리지 않으면 Owner에게 보고한다. 자동으로 다시 풀지 않는다.

**읽기 계산.** 강한 일관성 읽기는 항목당 4 KB까지 읽기 단위 1개다.
- 계정 단위 읽기: 계정당 상태 행 조회 1~2회 + 삭제 직전 구역 조회 1회 + 페이지 조회. 8계정/s에서 상태 테이블은 약 8~16 RCU/s로 상한 100보다 낮다.
- 스캔: 상태 테이블과 식별 테이블을 한 번씩 끝까지 읽는다. 한 번 읽는 양 ≈ 총 크기 / 4 KB.
  - 가정(실측 아님): 상태 행 0.5 KB, 식별 항목 1 KB, 계정당 식별 항목 6개.
  - 300계정 ≈ 500 RCU, 1만 계정 ≈ 16,000 RCU. 한 번 읽기가 100 RCU/s로 1만 계정에서 약 163초 이상이다. 실행 한 번에 스캔이 2~3번 있으므로 읽기 시간은 수 분 단위다.
- SDK 재시도: aws-core·sdk-core 2.60.3의 재시도 조건(스로틀 오류 코드 `ThrottlingException`, `ProvisionedThroughputExceededException` 등)을 바이트코드 문자열로 확인했다.
  읽기는 멱등이므로 SDK 재시도로 처리한다. 재시도 횟수와 백오프 값은 소스에서 확인하지 못했다(UNKNOWN). 재시도가 소진되면 읽기는 예외로 멈춘다(일부 결과를 완전하다고 돌려주지 않는다).
- 읽기 코드 변경은 하지 않았다.

**취소 원인과 재시도.** 상한 때문에 트랜잭션이 취소되면 전부 쓰지 않은 상태다(트랜잭션은 원자적). 그러나 취소 원인이 `ThrottlingError`일 때
`DynamoIdentityTransferTarget`은 "조건 실패 외의 취소 원인"으로 보고 멈춘다. 이 도구는 그 결과를 자동으로 다시 쓰지 않는다(3.6, 3.8).
SDK가 이 취소를 자동 재시도하는지는 `TransactionCanceledException`이 재시도 조건 문자열 목록에 없다는 바이트코드 확인에 근거해 "재시도하지 않을 가능성이 높음"으로만 본다(확정 UNKNOWN).
운영자가 할 일은 현재 출력으로 알 수 있다. 실행기는 "쓰기 결과를 확인하지 못했다. 재개하면 다시 비교한다"를 낸다. 재개는 체크포인트와 상태 행을 다시 비교하므로 이미 쓴 것은 건너뛴다.

**알려진 한계.**
- 회원 서비스와 상한을 나눠 쓴다. 상태 테이블 쓰기 20 WCU 중 이 도구가 16을 쓰면 회원 서비스는 4 WCU(약 2계정/s 분)만 남는다.
  운영 실행 전에 회원 서비스의 실제 쓰기 사용량을 관측해야 한다(UNKNOWN). 운영 적재는 아직 열지 않았다.
- 식별 테이블(`identity`) 쓰기 상한은 이 계산에 없다. 확인하지 않았다(UNKNOWN).
- 프로세스 하나의 시계로만 맞춘다. 두 명령이 동시에 상태 테이블을 쓰면 합산이 상한을 넘을 수 있다. 쓰기 잠금이 쓰기 실행 두 개를 막지만 준비용 사본 행 넣기는 같은 잠금을 쓰지 않는다. 운영자는 한 번에 하나만 실행한다.
- 스캔이 SDK 재시도를 소진하면 실행이 멈춘다(fail closed). 재실행으로 이어 간다.
- 실제 DynamoDB의 용량 동작(온디맨드 확장과 burst)은 로컬 시험으로 확인할 수 없다. 로컬 DynamoDB는 용량 제한이 없다.

### 3.19 Finance 이용 자격 이관 (RPL-565 G-7)

- 상태: 구현. 회수 목록을 읽는 구현은 아직 없다(O-28). 기본 판정은 "모름"이므로 Finance 행이 있는 계정은 전부 거부된다. 원천·운영 시험은 NOT_RUN.
- 규범 원문: harness-foundation-docs 커밋 f6b42a486a5c383c3c163bc58e740864dec1cca0의 인증 계약 부록 R.2(4826~4857행), 대응 명세 §1.2a·§1.2b(78~140행). 이 절은 그 규칙을 옮기며, 항목 속성 이름은 회원 서비스 코드(`DynamoFinanceEntitlementGrantAdapter`, `DynamoFinanceEnrollmentAdapter`)와 맞춘다.
- 원천: `external_identities`의 `provider = 'finance-reference'` 행. 외부 로그인이 아니라 Finance 이용 자격이다. 행의 `provider_subject`는 계정 UUID 문자열이다.

**항목 모양 (대상 `ACCT#<계정>` / `ENT#FINANCE_HARNESS`)**

| 속성 | 값 | 규칙 |
| --- | --- | --- |
| `state` (S) | `GRANTED` 또는 `REVOKED` | 다른 값은 실패 |
| `grantedAt` (N) | 원천 `created_at`의 epoch 초(내림) | 명세 §1.2b |
| `grantedAtMicros` (N) | 원천 `created_at`의 마이크로초 | 보조 속성(§4.3). 역변환이 읽는다 |
| `source` (S) | `finance-reference` | 이전한 행. 새로 부여한 행은 `operator` |
| `revokedAt` (N) | 회수 목록의 회수 시각(epoch 초) | `REVOKED`일 때만 있다. `GRANTED`에 있으면 실패 |

**회수 판정 입력 (`IdentityFinanceEntitlement.RevocationSource`)**

- 입력은 회수 목록 한 덩어리(`RevocationList`)다. 목록은 `complete` 표식과 회수된 계정별 `revokedAt`을 가진다.
- 계정별 답(`Answer`)은 목록에서만 나온다.
  - 목록이 완전하지 않음 → `UNKNOWN`(모든 계정).
  - 목록에 있음 → `REVOKED`(`revokedAt` 필수). 시각 없는 `REVOKED`는 만들 수 없다(생성자가 거부).
  - 목록에 없음 → `NOT_REVOKED`(`revokedAt` 속성 없음).
- 기본 구현(`UNKNOWN_SOURCE`)은 항상 목록 불완전이다. 실행 명령도 기본값을 쓰므로 회수 목록 없이 `GRANTED`로 옮기는 경로가 없다.

**목록 완전성과 순서**

- 목록이 완전한지는 목록 자체의 표식으로 안다. 불완전하면 목록 안의 계정 답도 `UNKNOWN`이다. 그래서 부분 목록으로 `NOT_REVOKED`를 얻을 수 없다.
- 계정 답은 목록 한 객체에서 나오고, `GRANTED`는 그 답이 `NOT_REVOKED`일 때만 쓴다. 이관 실행은 시작할 때 목록을 한 번 읽고 실행 내내 같은 값을 쓴다(`IdentityTransferRunner`가 메모한다). 그래서 `GRANTED`를 쓴 뒤에 목록을 적용하는 순서가 생기지 않는다.
- 실행 뒤 재비교(`IdentityFullRecheck`)는 목록을 다시 읽는다. 실행 중에 목록이 바뀌었으면 재비교가 상태 차이(`GRANTED`↔`REVOKED`)와 `revokedAt` 차이로 잡는다. 재비교 시험이 이를 확인한다.
- 목록이 불완전하면 Finance 행이 있는 계정은 `FINANCE_REVOCATION_UNKNOWN`으로 거부된다. 실행은 미완료다. 목록 없이 쓰인 다른 계정의 기록은 멱등이므로 되풀이해 맞출 수 있다.

**변환 규칙**

1. 원천 행이 있는 계정에만 자격 항목을 만든다. 계정당 1개다. 행이 둘 이상이면 계정 격리(`FINANCE_DUPLICATE`).
2. `provider_subject`가 계정 UUID와 다르면 계정 격리(`FINANCE_SUBJECT_MISMATCH`). 옮기지 않는다.
3. 판정이 `UNKNOWN`이면 계정 거부(`FINANCE_REVOCATION_UNKNOWN`). 쓰기 0건.
4. 판정 `REVOKED`면 `state = REVOKED`와 목록의 `revokedAt`으로 쓴다. `GRANTED`로 쓰거나 항목을 생략하지 않는다.
5. 판정 `NOT_REVOKED`면 `state = GRANTED`로 쓴다. `revokedAt`은 없다.
6. 다른 provider는 지금처럼 `UNKNOWN_ENUM`으로 거부한다.

**검증 규칙 (검증기와 재비교)**

- 수락된 Finance 계정은 판정을 다시 받는다. 판정이 `UNKNOWN`이면 실패.
- `state`가 판정과 다르면 실패. `GRANTED`인데 `revokedAt`이 있으면 실패. `REVOKED`인데 `revokedAt`이 없거나 목록 값과 다르면 실패.
- 알 수 없는 `state` 값은 실패한다.
- 항목 수: 자격 항목은 계정 묶음에 1개를 더한다(외부 로그인의 정방향·역참조 2개와 다르다).

**역변환 규칙 (명세 §1.2b 절차 2)**

- `GRANTED` 자격은 `finance-reference` 외부 행으로 되돌린다. 원천 `created_at`은 `grantedAtMicros`로 복원한다.
- `REVOKED` 자격은 외부 행을 만들지 않는다. 자격을 되살리지 않는다. 계정과 나머지 연결은 그대로 되돌리고, 회수 계정을 결과 객체의 목록(`revokedFinance`)에 따로 담는다. 출력은 건수만 쓴다.
- `GRANTED`에 `revokedAt`이 있거나, `REVOKED`에 `revokedAt`이 없거나, `state`가 알 수 없는 값이면 실패(역변환 문제)다. 그 계정은 제외한다.

**역변환 비교 규칙 (`ReverseComparison`)**

- 원천에 `finance-reference` 행이 있는데 역변환에 없고 그 계정이 `revokedFinance`에 있으면 "회수로 빠짐"으로 따로 센다.
- 이 건수는 일치로 세지 않고, 데이터 누락으로도 세지 않는다.
- 완료 판정: "회수로 빠짐"이 1건이라도 있으면 비교는 일치가 아니다. 근거: PR 225가 갱신 시각 차이를 따로 세고 일치로 보지 않은 것과 같은 방식이다. 회수 계정은 원천과 같은 값으로 돌아오지 않으므로 엄격한 쪽을 택한다.
- 회수 목록에는 있지만 원천에 Finance 행이 없는 계정은 항목을 만들지 않고 건수로 보고한다(목록이 있을 때만 셀 수 있다).

**되돌리기 규칙**

- 이관이 쓴 자격 항목만 지운다. 기대 값과 한 속성이라도 다르면(회원 서비스가 바꾼 경우 포함) 그 계정을 건너뛴다. 지우는 조건은 항목의 모든 속성 값을 비교한다.
- 되돌리기는 회수를 되살리지 않는다.

**트랜잭션 항목 수**

- 자격 항목은 계정 묶음에 포함되어 묶음 상한(§3.13, 기본 100)을 센다. 상한 경계 시험은 자격 항목을 포함해 N과 N-1을 확인한다.

**운영 적재 전에 할 일 (O-28)**

- 회수 목록의 위치, 보관 방법(이관 테이블 밖), 완전성 확인 방법, 조회 방법을 정한다. 목록에 "해제 표시"가 있는 계정을 어떻게 다룰지도 이 결정에 든다.
- 빈 목록을 "회수 없음"으로 볼지 정한다. 지금은 추측하지 않는다. 불완전으로 본다.
- `IdentityFinanceEntitlement.RevocationSource` 구현을 넣고, 실행 명령과 재비교 명령이 같은 구현을 쓰게 연결한다. 지금 운영 명령의 최종 판정은 목록 완전성을 아직 보지 않는다(한계 참조).

**결정 필요 (O-28만 남음)**

- O-28: 목록의 위치, 완전성 확인, 조회, 빈 목록 처리, 해제 표시 처리. 이 밖의 항목(grantedAt, grantedAtMicros, source, provider_subject 격리, REVOKED 쓰기)은 명세가 정했다.

**한계**

- 목록 구현이 없어 Finance 자격이 있는 계정은 전부 거부된다. 현재 이관 가능한 Finance 계정은 0건이다.
- 운영 명령 `IdentityTransferOperator`는 회수 목록을 주입하지 않아 항상 "모름"을 쓴다. 따라서 Finance 자격이 있는 계정은 O-28이 구현되기 전까지 옮길 수 없다.
- 목록에만 있고 원천에 Finance 행이 없는 계정의 건수는 `RevocationList.countNotInSource`로만 계산된다. 실행 출력과 결과 객체에는 아직 연결하지 않았다(NOT_WIRED). 목록이 불완전하면 건수는 없음(empty)이다.
- 운영 명령(`IdentityTransferOperator`)의 역변환 비교 최종 판정은 목록 완전성을 읽지 않는다. 목록 없이 "일치"로 끝날 수 없도록 하는 연결은 O-28 구현 때 넣는다. 지금은 Finance 행이 있는 계정이 거부되어 비교가 차이로 남는 것에 기댄다.
- 재비교와 역변환은 모두 기본 "모름"을 쓴다(경로별 표는 작업 보고에 있다). 다른 판정을 쓰는 경로는 없다.
- 실제 DynamoDB·Aurora 대상 시험은 NOT_RUN이다.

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
| T13 | 실행 표식과 되돌리기 (RPL-601) | 표식은 계정 묶음과 같은 쓰기 호출에 있다. 표식이 없거나 값이 다르면 되돌리기는 건너뛴다. 조회와 삭제 사이에 상태 항목의 회수 속성 4개가 생기면 삭제 조건식이 막는다(운영 구현, DynamoDB Local 시험). 묶음 상한: 99항목 계정은 쓰고 101항목 계정은 `GROUP_TOO_LARGE`로 격리한다(DynamoDB Local). 100항목 실계정은 구조상 불가하고, 100 경계는 상한 N과 N-1로 시험한다. **확인 범위 밖**: 조회와 삭제 사이에 새 항목(고아·신규 행)이 생기는 경우는 조건식으로 막지 못한다. 실제 이관 전 쓰기 동결이 필수다(3.7·F7). 상태: 구현, 메모리·DynamoDB Local 시험 통과. 실제 원천·운영 대상 시험은 NOT_RUN. | RPL-601 |
| T14 | 전체 재비교 (RPL-601) | 대상에만 있는 계정은 `TARGET_ONLY_ACCOUNT`로 세고 지우지 않는다. 읽기 전용이다. 대상 열거가 끊기면 예외이고 일치로 답하지 않는다. **확인 범위 밖**: 상태·ACCT# 항목이 없는 고아 항목은 찾지 못한다(3.7). 쓰기 동결 상태에서만 판정한다. 상태: 구현, 메모리 시험 통과. | RPL-601 |
| T15a | 메모리 목록 없이 되돌리기: 메모리 시험 (RPL-601) | `IdentityTransferRunnerTest`의 rr·rec·dy 시험. 표식으로 찾은 이 실행 계정만 지운다. 다른 실행의 계정, 바뀐 계정, 원천에 없는 계정은 남긴다. 묶음 읽기 중단(rec5)과 삭제 뒤 확인 스캔 중단(rec6)은 지운 수와 "완료로 보고하지 않는다"를 확인한다. 빈 실행 번호, 표식 0건은 아무것도 지우지 않고 예외다. 쓰기 실패 뒤 부분 삭제 후 재실행 완료(dy5, t11)와 dry-run의 삭제 호출 0건·체크포인트 유지(dy4)를 포함한다. 상태: 통과. | RPL-601 |
| T15b | 메모리 목록 없이 되돌리기: DynamoDB Local (RPL-601) | `IdentityTransferDynamoLocalTest`. 표식 계정을 목록 페이지가 나뉘어도 전부 찾는다(스캔 1건씩). 실제 대상 시험은 NOT_RUN. 상태: 통과. | RPL-601 |
| T16 | 계정 묶음 읽기, 취소 원인, 멱등 토큰, 응답 유실 (RPL-601 강화) | DynamoDB Local. (a) 되돌리기 드라이런의 scan 2회, query 0회. (b) 키에 계정 UUID가 없고 속성에만 있는 항목이 있으면 그 계정은 "바뀜"으로 남는다. (c) 취소 원인이 조건 실패뿐일 때만 "바뀜", 취소 원인 목록이 비었거나 전부 None이면 그 밖의 원인과 같이 멈춤. (d) 토큰은 32자, 계정 UUID 원문 없음. (e) 계정 UUID 두 개를 가진 항목은 두 계정 묶음에 모두 들어간다. (f) 쓰기·삭제 응답 유실 뒤 재실행은 "이미 같음"·"이미 없음"으로 센다. 실제 DynamoDB의 토큰 중복 제거는 NOT_RUN. 상태: 통과. | RPL-601 |
| T17 | ACCT# 구역 재조회와 확인 스캔 (RPL-601 강화 2) | DynamoDB Local. (a) 스캔 뒤 ACCT# 구역에 새 항목이 생기면 그 계정은 "바뀜"으로 건너뛰고 아무것도 지우지 않는다. (b) 스캔 뒤 키에 계정이 없는 항목이 생기면 삭제는 막지 못하고, 끝난 뒤 확인 스캔이 찾아 `accountsWithLeftoverItems`로 보고하며 완료로 보지 않는다. (c) 적용 뒤 확인 스캔이 실패하면 예외로 끝나고 "이미 지운 계정 수"를 메시지에 적는다. (d) 스캔 횟수는 계정 3개와 10개에서 같다(4회). (e) 앞 되돌리기가 A를 지운 뒤 A의 UUID만 가진 항목 K를 남기고 B 삭제에서 멈추면, 재실행은 A가 원천에 있으므로 K를 잡아 완료로 보지 않는다(`rerunAfterPartialRollback…`). (f) 실행 표식 계정이 0건이어도 원천 계정에 상태 항목 없이 남은 항목이 있으면 그 수를 메시지에 적고 예외로 끝난다(`zeroMarker…`). (a)·(b)는 수정 전 e009679c, (e)·(f)는 수정 전 031f81dd에서 실패를 확인했다. 상태: 통과(DynamoDB Local). | RPL-601 |
| T12 | PostgreSQL 포함 왕복 (RPL-565) | `IdentityTransferDynamoLocalTest.roundTripFromPostgresSourceThroughDynamoLocalAndRollback`: 합성 PostgreSQL 16 원천 → 읽기 전용 스냅샷 → DynamoDB Local 쓰기 → 되돌리기. 통과 기준: 적재 보고서 `complete()`이 참이고 모든 결과가 `WRITTEN`이다. 역변환 결과가 원천과 필드 단위로 같다(이메일은 정규화 값). 되돌리기 뒤 `complete()`가 참이고 대상이 비어 있다. 원천 읽기 시험(`JdbcIdentitySourceIntegrationTest`)은 페이지·스냅샷·필드 값·쓰기 거절(SQLState 25006)·구조 거절·끊김을 포함한다. 상태: 일회용 로컬 PostgreSQL 16.16에서 전체 `identity-transfer-tool` 시험 38개 통과(실패 0, 건너뜀 0). CI: 작업 161051888990(`Test PR source (core)`, HEAD `c665490e`)이 성공했고, 로그에 `:identity-transfer-tool:test` 실행과 `BUILD SUCCESSFUL`이 있다. 로그에는 개별 시험 이름이 없어 Testcontainers 시험 각각의 실행은 이 로그로 확인하지 못했다. 실제 원본 DB 시험은 NOT_RUN. |

통과 기준: T1~T11, T13, T14, T15a, T15b, T16, T17은 모두 통과해야 한다. T12는 Docker 또는 `RPL565_PG_URL` 서버가 있는 환경에서 돌린다. 둘 다 없으면 NOT_RUN이다. T13·T14의 "확인 범위 밖" 항목은 쓰기 동결(3.7)이 있어야 전환 판정에 쓸 수 있다.

## 5. 이 문서의 한계

- 근거 코드는 아직 `dev`에 없다. RPL-559 Epic 병합 뒤 파일:줄이 바뀔 수 있으니 M1 시작 시 다시 확인한다.
- 실제 PostgreSQL 값, 실제 DynamoDB 항목은 읽지 않았다. 모든 시험 값은 합성 값이다.
- 역방향의 공백 허용과 enum 미검사(2.2, 2.3)는 코드 읽기로 확인했다. 실행 재현은 하지 않았다.

**검수 지적 반영(RPL-565 PR 221 이후, 연습 전).** 아래가 위 본문보다 우선한다.

- 점검 판정의 뜻: `switchable`이 참이면 4.4의 첫 조건만 통과한 것이다. 4.4 판정 전체(전체 재비교 `recompare`에서도 차이 0)가 아니다. 점검 출력은 "4.4 첫 조건 통과(전체 재비교가 더 필요하다)"라고 쓴다. 종료 0이어도 `recompare`를 건너뛰면 안 된다.
- 운영 구분의 점검: 적재 전 검사를 통과해도 "적재 가능"이라 쓰지 않는다. "검사 통과(운영 적재는 7.2 전 불가)"라고 쓴다. 운영 적재는 이 도구가 어떤 인자로도 실행하지 않는다.
- 점검의 잠금 확인: 점검 시작에 잠금을 읽는다. 잠금이 있으면 종류와 잡은 시각을 출력하고 판정하지 않는다(종료 1). 판정을 마친 뒤 한 번 더 읽어, 그 사이 잠금이 잡혔으면 그 판정을 쓰지 않는다(종료 1).
- `unlock` 확인: 해제 명령은 조건 실패를 삼키므로(`releaseRunLock`) 해제 뒤 다시 읽는다. 잠금이 없으면 종료 0이다. 남은 잠금의 소유자가 내 값이면 "내 잠금이 남아 있다"로 종료 3이다. 다른 소유자가 잡았으면 "내 잠금은 없다. 지금 잠금은 다른 실행의 것이다. 풀지 않는다"로 종료 6이다(MINOR-2, 위 본문과 같다). 다시 읽기가 실패하면 "확인 불가"로 종료 3이다.
- 되돌리기 뒤 다른 실행의 잠금: 되돌리기가 끝난 뒤 지금 잠금이 다른 실행의 것이면 종료는 그대로 0(또는 되돌리기 결과대로)이고, "지금 잠금: 다른 실행(종류, 잡은 시각). 이 되돌리기의 결과와 별개다"를 한 줄 더 출력한다(MINOR-3). 다시 읽기가 실패하면 "지금 잠금: 확인 불가"다.
- 되돌리기 잠금 확인: 해제가 실패해도 잠금을 다시 읽어 누구의 잠금인지 가린다. 내 잠금이 남으면 `MINE`(되돌리기 완료면 종료 4, 미완료면 종료 5, 출력은 "잠금 남음"). 다시 읽기가 실패하면 `UNKNOWN`(같은 종료 코드, 출력은 "잠금 상태 확인 불가"). 다른 실행의 잠금이면 되돌리기 결과는 그대로 완료(종료 0)다. 이 되돌리기의 잠금은 이미 없다.
- 합성 사본과 0건 검사: 목록에 있는 계정 상태 행은 잔여로 세지 않는다. 목록이 없으면 같은 행이 `STAGING_NOT_EMPTY`로 막는다. 점검과 적재는 같은 목록을 받는다(시험 `syntheticCopyListChangesThePreLoadJudgement`).
- 종료 2의 뜻: 이번 실행이 아무것도 쓰지 않았다는 뜻이다. 재개 실행이면 앞 실행이 쓴 항목은 대상에 남아 있다. 거절 뒤 잠금 해제가 실패하면 그 실패는 출력되지 않을 수 있다(억제된 예외). 이때 잠금이 남으면 다음 실행이 잠금 때문에 거절하고, `status`로 볼 수 있다.
- 되돌리기 중 대상 변경(NOTE 3, MINOR-4): 위치 초기화 전의 확인에서 대상이 다르면 종료 2(`ROLLBACK_TARGET_MISMATCH`, 아무것도 지우지 않음)다. 전체 되돌리기(`rollbackAllRuns`)와 되돌리기 단일 경로(`rollback`) 모두 초기화 전에 확인한다. 운영 명령 경로에는 초기화 뒤 확인을 부르는 곳이 없다. 그 분기(종료 3)는 방어용으로만 남아 있고 지금은 시험으로 닿지 않는다.
- 로그 수준(NOTE 4): 운영 기본 수준은 INFO다. 시험은 접속이 실패해 종료 3이 나오는 것을 먼저 확인한 뒤, 표준 출력, 표준 오류, JDBC 드라이버(`org.postgresql`) 로그를 INFO에서 확인하며 비밀 값이 나오지 않는다(NOTE 3: 종료 코드를 먼저 단언해 아무것도 못 보는 시험이 통과하지 않게 했다). FINE 이하로 올리면 드라이버가 접속 URL(호스트·포트·DB 이름)을 남긴다. 비밀번호는 시험에서 나오지 않았다. 운영자는 로그 수준을 올리지 않는다(한계).
- Error 뒤 잠금(NOTE 6): 실행기는 `RuntimeException`만 잡아 잠금을 푼다. 처리되지 않은 `Error`(JVM)가 나면 종료 3이지만 잠금은 남는다. 그때는 `status`로 잠금을 본 뒤 `unlock`한다. 잠금 소유자 확인 없이 풀지 않는다.
- 실행 절차(NOTE 6): `JAVA_OPTS`와 `IDENTITY_TRANSFER_TOOL_OPTS`를 비운 상태로 실행한다. 시작 스크립트가 이 값을 그대로 넘기므로 로그 설정이나 JVM 옵션으로 점검과 쓰기 거절을 우회할 수 없어야 한다.
- 처리되지 않은 Error(NOTE 7): `runGuarded`가 모든 `Throwable`을 종료 3으로 바꾼다. 출력에는 예외 종류 이름만 쓴다(메시지와 내용은 쓰지 않는다). 시험 `unexpectedErrorExitsThreeWithoutItsMessage`.
- 스캔 횟수(MINOR-6, 코드와 맞춤): 드라이런은 계정 묶음 읽기 1회다(테이블 두 개를 끝까지 스캔, 스캔 2회, 시험 T16). 전체 되돌리기 적용(`rollbackAllRuns`)은 계정 묶음 읽기 3회다(삭제 전 읽기, 잔여 확인, 적용 뒤 확인). 스캔으로는 6회다. 3.8의 "4회"는 `rollback`·`rollbackRun` 경로 기준이라 이 절과 다르다.

### 3.14 준비용 원천과 사본 행 (RPL-565 실제 연습 수단)

연습 절차 3(원천 준비)과 5(사본 행과 키 목록)를 실제 운영자 명령으로 수행한다. 두 명령은 stg 전용이며 운영 환경(`op`)에서는 인자 단계에서 거절한다. 실제 회원 값, 실제 이메일 키, 실제 원천 주소를 쓰지 않는다. 원천 DB 자체는 도구가 만들거나 지우지 않는다. 운영자가 빈 DB를 `identity_rehearsal_src`라는 이름으로 미리 만든다.

**명령.**

| 명령 | 하는 일 | 필요한 인자 |
|---|---|---|
| `rehearsal-source` | 원천 서버 확인 후 Migration V1~V6을 적용하고 합성 계정 300개와 비밀번호 행을 한 트랜잭션으로 넣는다 | `--env stg --rehearsal <번호> --aws-account <12자리> --region <리전> --confirm-rehearsal` |
| `rehearsal-copies` | 원천의 앞 30개 계정을 변환해 스테이징 계정 상태 표에 조건부로 넣고, 키 목록을 새 파일에 쓴다 | 위 인자 + `--out <새 파일 경로>` |

- `--rehearsal` 번호는 숫자 1~4자리다(다른 형식은 거절).
- 원천 접속 값은 명령줄에 쓰지 않는다. 환경 변수 `IDENTITY_TRANSFER_SOURCE_JDBC_URL`, `IDENTITY_TRANSFER_SOURCE_USER`, `IDENTITY_TRANSFER_SOURCE_PASSWORD`로 받는다. 비밀번호는 명령 인자·로그·출력에 나오지 않는다.
- `rehearsal-source`는 AWS에 접속하지 않는다(대상 DynamoDB 표를 열지 않는다). `rehearsal-copies`만 대상 표를 읽고 쓴다.

**서버 확인(`RehearsalSourceGuard.verifyServer`).** 쓰기 전에 원천 서버에 접속해 다음을 확인한다. 하나라도 걸리거나 확인을 끝내지 못하면 거절하고 아무것도 쓰지 않는다.

- 접속한 DB 이름이 주소에 적힌 DB 이름과 같다. 주소의 DB 이름은 `identity_rehearsal_src`여야 한다.
- Aurora 표시: `aurora_version` 함수, `aurora%`·`rds%` 함수, `rds.%` 설정(세션과 데이터베이스·역할 수준), `rds%`·`rdsadmin%` 역할, `aurora_stat_utils`·`rds_tools` 확장.
- `rehearsal-source`만: `identity` 스키마, 사용자 표·뷰, 사용자 함수, 사용자 스키마가 하나라도 있으면 거절한다(빈 DB만 쓴다).
- 확인 중 SQL 오류가 나면 "원천 서버를 확인하지 못했다"로 거절한다.

이 확인이 잡지 못하는 것: 프록시나 이름을 바꾼 서버, 표시가 없는 다른 관리형 DB, 권한 밖에서 숨긴 객체. 주소(루프백 여부)로 판단하지 않는다. 운영 원천을 실제로 가리킬 가능성은 운영자가 주소와 DB 이름을 확인하는 절차가 막는다.

**`rehearsal-copies`의 쓰기 규칙.**

- `--out` 파일이 이미 있으면 아무것도 쓰기 전에 거절한다(덮어쓰지 않는다).
- 체크포인트가 있거나 잠금이 잡혀 있으면 거절한다(첫 적재 전에만 넣는다).
- 행은 `attribute_not_exists(accountId)` 조건으로 넣는다. 값은 변환기의 ACCOUNT_STATUS 결과다.
- 같은 계정에 같은 다섯 값(version·accountStatus·devAiAccess·revokedAfter·mcpRevokedAfter)의 행이 이미 있으면 넣은 것으로 보고 건너뛴다(다시 실행하면 이어 간다). 단 이관 실행 표식(`xferRunId`)이 있는 행은 이관이 쓴 행이므로 같은 값이어도 세지 않고 거절한다(시험 `copiesRefuseARowWrittenByTransferEvenWhenValuesMatch`).
- `rehearsal-copies`는 적재와 동시에 실행하지 않는다. 사본 행을 넣는 동안 적재가 돌면 쓰기 조건이 서로를 막지 않는다. 쓰기 전 검사는 한 번 읽은 값이므로 그 사이의 변경을 잡지 못한다. 연습 절차 5단계는 적재 전에만 한다.
- 사본 행을 넣기 전 확인한 체크포인트·잠금은 한 시점 판정이다. 판정 뒤 다른 실행이 시작되는 것은 막지 않는다.
- 다른 값의 행이 있으면 덮어쓰지 않고 거절한다. 이 실행이 아무것도 넣기 전이면 거절(종료 2), 넣은 뒤면 종료 3이고 넣은 건수를 남긴다.
- 목록 파일은 마지막에 쓴다. 임시 파일(본인만 읽기·쓰기 권한)을 쓴 뒤 하드 링크로 이름을 붙인다. 이름이 이미 있으면 덮어쓰지 않고 실패한다.

**종료 코드 (운영 명령 3.13과 같은 뜻, 준비용 명령에도 적용).**

| 코드 | 뜻 |
|---|---|
| 0 | 완료 |
| 2 | 쓰기 전에 거절(인자, 서버 확인, 목록 파일 이미 있음, 체크포인트·잠금, 다른 값 행) |
| 3 | 오류. 일부 쓰기가 일어났을 수 있다. 복구는 명령별로 다르다(아래) |

- `rehearsal-source`를 두 창에서 동시에 실행하면 Migration은 한 번만 적용되고, 데이터 넣기는 기본 키 충돌로 한쪽이 되돌려진다. 되돌려진 쪽은 종료 3을 내지만 다른 쪽은 정상이다. 손실은 없고, 운영자는 종료 3을 보고 원천 DB 상태를 `rehearsal-source`가 아닌 확인 명령으로 본 뒤 판단한다.
- `rehearsal-source` 종료 3: Migration이 일부만 적용됐거나 데이터 넣기가 실패하면 `identity` 스키마가 남는다. 같은 명령을 다시 실행하면 빈 DB 확인에서 종료 2("identity 스키마가 이미 있다")가 난다. 도구는 DB를 만들거나 지우지 않으므로 운영자가 원천 DB `identity_rehearsal_src`를 지우고 빈 DB로 다시 만든 뒤 명령을 처음부터 다시 실행한다.
- `rehearsal-copies` 종료 3: 같은 명령을 다시 실행하면 같은 값의 행은 건너뛰고 남은 행을 넣는다. 목록 파일은 그때 쓴다.

**적재와의 관계.** `load --env stg`도 쓰기 전에 같은 원천 서버 확인을 거친다. 원천이 Aurora 표시를 보이면 적재를 거절한다.

**AWS 권한(`rehearsal-copies`).** 스테이징 계정 상태 표에 `dynamodb:PutItem`(조건 `attribute_not_exists`)과 `dynamodb:GetItem`(강한 일관성)이 필요하다. `dynamodb:DescribeTable`은 3.13과 같이 ARN 확인에 쓴다. 적재 역할이 이 표에 이미 같은 권한을 갖고 있다는 검수 기록(3.15 권한 문단과 같은 근거, platform-infra `08f35e2b`)은 읽었지만, 이 저장소에서 그 설정을 열어 다시 확인하지 않았다(NOT_RUN). IAM 변경은 운영 세션 티켓 대상이다. `rehearsal-source`는 AWS 권한이 필요 없다.

**한계와 NOT_RUN.**

- 실제 원천 연결 시험(운영 Aurora 또는 실제 스테이징 원천)은 NOT_RUN이다.
- 읽기 전용 역할 시험(`readOnlyRoleRunsCheckLoadAndRecompareButThreeTablesAreRefused`, 로컬 PostgreSQL 16): `identity` 스키마 USAGE, 표 7개와 `flyway_schema_history`의 SELECT만 준 역할로 `check`·`load`·`recompare`가 종료 0으로 통과한다. 표 3개(`refresh_token`, `product_clients`, `flyway_schema_history`)만 준 역할은 `check`가 0이 아닌 종료 코드로 거절한다. 다른 권한(예: CREATE, 다른 표의 SELECT)은 필요하지 않았다. 실제 Aurora의 역할 권한은 NOT_RUN이다.
- 별도 프로세스를 죽이는 시험(쓰기 뒤 체크포인트 저장 전 강제 종료 후 잠금 유지 확인)은 NOT_RUN이다. 같은 프로세스 안의 중단 흉내(쓰기 실패 주입)로 대신한다.
- 역변환 비교(M5)는 3.15의 `reverse-compare`로 수행한다. 연습 절차 2(권한 거부 확인)는 이 도구로 수행할 수 없다(NOT_RUN).
- 로컬 PostgreSQL은 `postgres:16`이다. 운영 Aurora 버전과 같은지는 UNKNOWN이다.
- 두 명령은 운영 도구 배포물(`identity-transfer-tool`의 `installDist`)에 들어 있다. 운영 구분(`op`)은 인자 단계에서 거절하고, `--confirm-rehearsal`을 요구하며, 원천 DB 이름을 고정하고, Aurora 표시가 있으면 쓰기 전에 거절한다. 이 방어는 배포물에 들었다는 사실과 별개로 동작해야 한다.

### 3.15 역변환 비교 (RPL-565 M5, `reverse-compare`)

대상 항목을 전부 읽고, 기존 역변환 코드(`IdentityReverseItemConverter`)로 원천 모양으로 되돌린 뒤 원천 읽기 스냅샷과 계정 단위로 센다. 쓰기는 하지 않는다(대상 표, 진행 기록, 원천 DB 모두). 연습 절차 5단계(설계 11번)에서 쓴다.

**인자.** `reverse-compare --env stg --rehearsal <번호 1~4자리> --aws-account <12자리> --region <리전>`. 원천 접속 값은 환경 변수(`IDENTITY_TRANSFER_SOURCE_JDBC_URL`, `_USER`, `_PASSWORD`)로 받는다. `--confirm-*` 인자는 없다(읽기 전용이다).

**거절 조건.**

| 조건 | 결과 |
|---|---|
| 환경이 `stg`가 아님(`op` 포함) | 인자 단계에서 거절(종료 2). 접속하지 않는다 |
| 원천 서버 확인(3.14 `verifyServer`)에 걸림 | 종료 2. 읽지 않는다 |
| 테이블 ARN 확인 실패 | 종료 2(명령 공통 검사) |

**일치로 답하는 조건(모두 만족해야 종료 0).**

1. 시작할 때 잠금이 없다.
2. 체크포인트가 있다(적재가 시작됐다). 적재가 끝났다는 것을 저장된 기록으로는 알 수 없으므로(완료 여부는 실행 중에만 판정된다), 아래 4번의 정방향 전체 재비교 완료로 대신 확인한다.
3. 대상과 원천을 읽고 정방향 전체 재비교를 끝낸 뒤에도 진행 기록이 처음과 같다. 진행 기록은 잠금, 체크포인트 내용, 체크포인트 버전, 실행 ID 목록이다. 처음 읽기 값으로 잠금과 체크포인트 유무를 판정하며, 바뀌면 "진행 기록이 바뀌었다"로 판정 불가다. 한계: 잠금을 잡았다 풀면서 체크포인트 버전을 바꾸지 않으면 두 시점 사이에서 보이지 않는다. 체크포인트 저장은 버전을 올리므로 실행 한 번의 모양은 잡힌다.
4. 역변환 문제가 없다(`TIME_MISMATCH` 등 역변환 문제는 그 계정을 복원하지 않으므로 차이다).
5. 빠진 행, 남는 행, 값 차이, 자격 증명 차이, 외부 계정 차이, 갱신 시각 차이가 모두 0이다.
6. 정방향 전체 재비교(`recompare`와 같은 판정)가 완료(일치)다.

**출력(건수뿐. 계정 번호·이메일·해시·외부 식별자는 쓰지 않는다).**

- `원천 계정 N건, 대상 계정 M건(역변환 뒤)`
- `빠진 행 a건, 남는 행 b건`: 원천에 있고 대상 역변환에 없음 / 대상 역변환에만 있음
- `값 차이 c건: {상태=…, 이메일=…, 생성 시각=…, 버전=…, 개발 AI 접근=…, 갱신 시각=…}`: 계정별로 항목마다 한 번 센다. "갱신 시각"은 사본 행이 아닌 계정(이관이 만든 계정)의 갱신 시각 차이다. 이메일은 정규화한 값끼리 비교한다(대소문자만 다르면 차이가 아니다. 원문 표기는 되돌릴 수 없다)
- `자격 증명 차이 e건, 외부 계정 차이 f건`
- `사본 행 계정의 갱신 시각 차이 g건(따로 센다. 일치로 보지 않는다)`: 사본 행 계정은 대상 PROFILE의 출처 표식(`xferStatusOrigin`=`COPY`)으로 가려낸다. 역변환은 출처를 버리므로 대상 항목에서 직접 읽는다. 설계(G-9)가 이 차이의 판정 규칙을 아직 정하지 않았으므로 일치로 보지 않는다(운영 규칙은 결정 전)
- `역변환 문제 {코드=건수}` 또는 `없음`
- `되살리지 못하는 것: 이메일 대소문자 원문, 마이크로초 보조 속성이 없는 시각(초 단위로 읽힌다)`
- `정방향 전체 재비교: 완료(일치) 또는 미완료`
- `판정: 일치` 또는 `차이 있음 또는 판정 불가`

**종료 코드.** 0 일치, 1 차이 또는 판정 불가(잠금, 체크포인트 없음, 읽는 동안 바뀜, 역변환 문제 포함), 2 쓰기 전 거절(운영 구분, 원천 확인, ARN, 원천 구조·이력 확인 실패(PARTIAL 등)는 읽기 전에 멈춘다), 3 오류(원천·저장소 예외는 출력하지 않는다).

**되살리지 못하는 것과 비교 한계.**

- 원천 이메일의 대문자 표기는 되돌리지 못한다. 정규화한 값으로 비교한다.
- 마이크로초 보조 속성(`updatedAtMicros`)이 없는 항목의 갱신 시각은 초 단위로 읽힌다. 원천 정밀도가 아니므로 갱신 시각 차이로 센다.
- 갱신 시각의 초 속성과 마이크로초 속성이 어긋나면 역변환이 `TIME_MISMATCH`로 그 계정을 뺀다(일치로 답하지 않는다).
- 비밀번호 해시와 외부 계정 식별자는 값을 비교만 하고 출력하지 않는다.

**권한.** 대상은 두 표를 `scanAllItems`로 전부 읽는다(Scan). 진행 기록은 `GetItem`(잠금·체크포인트·실행 ID 색인)이다. 정방향 재비교(`recompare`)가 이미 같은 Scan과 GetItem을 쓴다. platform-infra `08f35e2b`(main.tf 83-155행)의 적재 역할은 세 표의 DescribeTable, 두 이관 표의 Scan·GetItem, 진행 기록의 GetItem(CHECKPOINT·LOCK·INDEX)을 가진다. 검수 기록은 이 권한으로 충분하다고 읽었다. 이 저장소에서는 그 설정을 열어 다시 확인하지 않았다(검수 6번 근거). 되돌리기 역할은 DeleteItem도 가지므로, 덜 위험한 쪽은 적재 역할이다. 새 AWS 권한은 추가하지 않았다.

**시험.** `IdentityTransferOperatorDynamoLocalTest`: 적재 뒤 일치와 쓰기 0건, 값 하나 변경(버전) 차이 1건, 대상 행 삭제(빠진 행 1건), 원천 계정 삭제(남는 행 1건), 갱신 시각 어긋남(역변환 문제 `TIME_MISMATCH`), 체크포인트 없음, 잠금 보유, 읽는 동안 체크포인트 변경. 연습 시험(`rehearsalProcedureEndToEnd`) 5단계(설계 11번). 버전만 바뀐 경우(같은 내용 재저장)와 읽는 동안 잠금을 잡았다 풀고 체크포인트를 저장한 경우는 "진행 기록이 바뀌었다". 사본 행 계정의 갱신 시각만 다르면 사본 행 차이 1건, 값 차이 0건, 일치 아님. `ReverseComparisonTest`: 건수 규칙(같음, 값 차이, 갱신 시각만 차이, 빠진·남는 행, 이메일 대소문자). 변이 검사: 값 비교 끔, 체크포인트 판정 끔, 읽는 동안 바뀜 판정 끔, 운영 구분 거절 끔, 잠금 판정 끔은 각각 시험이 잡는다.

**NOT_RUN.** 실제 대상 표와 실제 원천을 쓴 M5는 NOT_RUN이다. 정방향 재비교 완료 조건의 변이 검사는 따로 하지 않았다. 역변환 대상 표 전체 읽기의 페이지 경계(대용량)는 NOT_RUN이다.

**메모리 비교 단계라는 한계(M5 범위).** 이 명령은 대상 항목을 메모리에서 역변환해 원천과 비교하는 단계만 한다. 설계 M5 전체(역 Export → 역 Mapping → Aurora staging 반영 → 같은 체크섬)가 아니다. Aurora 반영과 체크섬 검증은 NOT_RUN이다. 이 명령의 "일치"는 전환 조건(Cutover Gate의 "Rollback 역경로가 M5에서 검증되었다")의 근거로 쓰지 않는다. 근거가 되려면 Aurora 반영 시험이 따로 필요하다.

**계정 없는 항목.** 계정 번호가 없는 항목(`EMAIL#`·`LOGIN#` 잠금 중 계정 속성이 없는 것 등)은 역변환이 세지 않는다. 그 항목은 Aurora로 되돌린 결과를 바꾸지 않으므로 "일치"는 틀리지 않는다. 다만 대상이 깨끗하다는 뜻은 아니다. 정방향 재비교도 이런 항목을 찾지 못한다고 적혀 있다.

### 3.16 최종 보강의 실제 결과 (RPL-565, 시험 출력 기준)

이 절은 로컬 DynamoDB Local과 PostgreSQL 16으로 얻은 실제 값이다. 운영 Aurora와 실제 DynamoDB의 값이 아니다.

**재비교 "미완료"의 실제 출력(건수).** 판정 기준은 이 저장소가 아니라 설계 문서(준비·백업 계획 2절)에 있다. 아래는 관찰한 값이며, 설계 기준과 다르면 설계 쪽을 확인한다.

| 상황 | 출력 | 종료 |
|---|---|---|
| 아무것도 쓰지 않음(원천 300계정) | `재비교 미완료: 원천 계정 300건`, 발견 항목마다 300건(`MISSING.ACCOUNT_STATUS/ID/-`, `MISSING.IDENTITY/ACCT#/CRED#`, `MISSING.IDENTITY/ACCT#/PROFILE`, `MISSING.IDENTITY/EMAIL#/OWNER`, `MISSING.IDENTITY/LOGIN#/OWNER`) | 1 |
| 두 번째 쓰기에서 끊김(계정 1개 묶음이 먼저 쓰임) | 같은 다섯 코드, 각 299건 | 1 |
| 사본 행 30개와 목록을 주고 두 번째 쓰기에서 끊김 | `재비교 미완료: 원천 계정 300건`, `MISSING.ACCOUNT_STATUS/ID/-=270`, `MISSING.IDENTITY/ACCT#/CRED#=299`, `MISSING.IDENTITY/ACCT#/PROFILE=299`, `MISSING.IDENTITY/EMAIL#/OWNER=299`, `MISSING.IDENTITY/LOGIN#/OWNER=299`(시험이 이 다섯 건을 정확히 단언하고, 그 밖의 발견 없음을 단언한다). `DIFFERS.*`, `TARGET_ONLY`, `REJECTED`, `VERIFY` 계열 없음. 설계 기준(harness-foundation-docs cde59620, 준비·백업 계획 절의 재비교 판정 기준: DIFFERS.ACCOUNT_STATUS는 0이 정상, 나머지 발견은 비정상)과 맞는다. 시험은 이 건수를 정확히 단언한다 | 1 |

**회수 시각이 있는 사본 행(실제 결과, 목록과 함께 적재).** 사본 행 30개 중 0번은 `revokedAfter`만, 1번은 `mcpRevokedAfter`만, 2번은 둘 다, 나머지는 없음으로 두고 목록(`ACCOUNT_STATUS\t<계정>\t-`)을 주고 적재한다. `load`는 종료 0이고, 다섯 값(version·accountStatus·devAiAccess·revokedAfter·mcpRevokedAfter)과 나머지 속성이 적재 전과 같다. `recompare`는 종료 0(완료 일치), `reverse-compare`는 종료 0(판정 일치, 값 차이 0건), 전체 되돌리기 `rollback`은 종료 0이다. 되돌린 뒤 사본 행은 같은 값으로 남고 identity 항목은 0건이다. 목록 없이 적재하면 `load`는 `PRELOAD_CHECK_FAILED`로 종료 2(쓰기 0건)이고, 원인 사유는 `check`가 `STAGING_NOT_EMPTY`로 보인다. 회수 시각이 없는 사본 행도 같은 결과다. 이전 판의 "적재 전 점검이 회수 시각이 있는 행을 PRELOAD_CHECK_FAILED로 거절한다"는 틀린 결론이었다. 원인은 목록 없이 적재한 것이며 회수 시각과 무관하다(설계 4.3과 계약 3.6은 회수 시각을 비교하지 않는다).

**구조 확인의 거절 종류.** 계획의 최소 권한(회원 표 3개와 이력 표, USAGE)만 가진 역할로 `check`를 돌리면 원천 구조 확인이 `PARTIAL`로 멈춘다. 이 판정은 원천을 여는 단계(`JdbcIdentitySource.open`, 읽기와 쓰기 전)에서 일어나므로 종료 2(쓰기 전 거절, 출력은 고정 사유 코드 `SOURCE_STRUCTURE_MISMATCH`만이다. 상태 이름 PARTIAL은 출력하지 않는다)다. `load`도 같은 코드로 종료 2다. 쓰기 0건. 접속이나 구조 조회 자체가 실패한 경우(`원천 구조 확인 실패`)는 종료 3으로 남긴다(접속 오류와 구분하지 않는 보수적 분류).

**읽기 전용 역할(전체 권한).** `rehearsal-copies`(종료 0), 적재(종료 0, 사본 목록 사용), `reverse-compare`(종료 0, `판정: 일치`)가 모두 통과한다.

**Aurora 표시.** `reverse-compare`는 Aurora 표시가 있으면 읽기 전에 종료 2로 거절하며, 건수 출력이 없다.

**한계와 NOT_RUN.**
- 별도 프로세스를 강제 종료한 시험은 NOT_RUN이다. 같은 프로세스 안에서 두 번째 쓰기를 실패시켜 흉내 냈다(사본 행 30개와 목록을 준 실제 모양).
- 실제 Aurora와 실제 DynamoDB에서의 값은 NOT_RUN이다.
- 회수 시각 사본 행의 적재·재비교·되돌리기 뒤 값 보존은 목록과 함께 적재한 시험으로 확인했다(위 문단). 실제 Aurora와 실제 DynamoDB에서는 NOT_RUN이다.
- 출처 분리(사본 행 계정의 갱신 시각 차이)의 변이 검사는 NOT_RUN이다.

### 3.18 대상 전용 계정 목록과 재비교 (RPL-565 G-5)

설계 근거: `identity-migration-staging-and-backup-plan.md` §10 G-5, §4.2, §4.3, §5.2. 운영 테이블에는 회원 서비스가 만든, 원천에 없는 계정이 있을 수 있다. 전체 재비교는 그 계정 하나만 있어도 거짓 실패가 된다. 이 절은 적재 전에 그 계정들을 목록으로 남기고, 재비교가 목록과 정확히 같은 계정만 정상으로 보게 한다.

**목록을 만드는 때.** 첫 적재(`load`, 진행 기록이 없을 때)의 쓰기 전이다. 순서는 다음과 같다.
1. 적재 전 점검(`preloadCheck`)을 먼저 한다. 통과하지 못하면 목록을 쓰지 않고 쓰기 전에 거절한다.
2. 원천 계정 번호 집합과 대상 계정 번호 집합(상태 표·대상 표 전체 읽기)을 읽는다. 대상 계정 번호 중 원천에 없는 것을 대상 전용 계정으로 한다.
3. 대상 전용 계정마다 요약값을 만든다(아래). 실행 표식(`xferRunId`)이 붙은 계정이 하나라도 있으면 목록을 쓰지 않고 `TARGET_ONLY_RUN_MARKED`로 쓰기 전에 거절한다(방어 1).
4. 진행 기록 표에 목록 조각을 쓴 뒤 머리 항목을 마지막에 한 번 쓴다. 머리 항목이 이미 있으면 덮어쓰지 않는다(조건부 쓰기).
5. 머리와 조각을 다시 읽어 계정 번호·요약값 집합이 쓴 것과 같을 때만 적재를 시작한다. 같지 않으면 `TARGET_ONLY_LIST_NOT_SAVED`로 쓰기 전에 거절한다.
- 이미 머리 항목이 있고 진행 기록(체크포인트)이 없으면(앞 시도가 목록만 남기고 멈춤), 다시 계산한 목록이 저장된 목록과 같을 때만 진행하고 다르면 `TARGET_ONLY_LIST_DIFFERS`로 거절한다.
- 진행 기록이 있는 재개는 목록을 새로 만들지 않는다. 저장된 목록을 그대로 쓴다.
- 준비용 첫 적재의 대상 전용 계정은 쓰기 전에 거절된다. 세 경로로 막는다. (1) 사본 목록에 없는 대상 전용 계정은 원천 밖의 잔여 항목이므로 0건 검사(`STAGING_NOT_EMPTY`)에 걸린다. (2) 사본 목록에 있는 원천 밖 계정은 `COPY_NOT_IN_SOURCE`로 거절된다(MAJOR-1 (b)). (3) 그래도 대상 전용 계정이 남으면 목록을 쓰기 전에 `TARGET_ONLY_IN_STAGING`(종료 2)으로 거절한다(MAJOR-1 (a)). 따라서 준비용에서 저장되는 목록은 항상 비어 있다. 저장 함수 수준의 시험은 한 건짜리 목록도 그대로 쓴다(함수 수준 계약). 운영 적재는 §7.2가 정해지기 전까지 거절한다.
- 재비교 쪽 이중 방어(준비용 재비교에서 저장 목록이 비어 있지 않으면 실패로 세기)는 넣지 않았다. 저장 함수 수준 시험(`aSavedTargetOnlyListWithOneAccountMatchesTheRecheckOnTheLoadedState`)이 한 건짜리 목록에서 재비교 완료를 확인하므로 두 시험이 부딪힌다. 대신 저장 자체를 (1)~(3)으로 막는다.

**저장 위치와 키(진행 기록 표 안, 실행 기록과 겹치지 않는 파티션).**
| 항목 | 키 | 내용 |
|---|---|---|
| 머리 | `pk = RUN#TARGET_ONLY`, `sk = HEAD` | `targetId`(identity·account-status 표 이름), `count`(계정 수), `chunks`(조각 수), `writeId` |
| 조각 | `pk = RUN#TARGET_ONLY`, `sk = LIST#<writeId>#nnnnnn` | `entries`: `계정 번호|요약값` 문자열 목록. 조각당 최대 `chunkSize`건(기본 100) |

- 실행 ID는 UUID다. 실행 기록 파티션 `RUN#<실행 ID>`는 `TARGET_ONLY`와 같은 값이 될 수 없어 겹치지 않는다. 실행 기록을 `RUN#` 접두로 훑는 코드는 없다(실행 기록은 실행 ID를 지정해 읽는다). 목록 읽기는 `RUN#TARGET_ONLY` 파티션에서 머리의 `writeId`를 접두로 가진 조각만 읽는다.
- `writeId`는 저장 시도마다 새 UUID다. 앞 시도가 남긴 조각은 다른 `writeId`라 읽히지 않으므로 다음 저장을 막지 않는다. 머리 항목만 조건부로 한 번 쓴다.
- 읽을 때는 머리의 `writeId` 조각 수가 `chunks`와 맞고, `count`가 맞고, 형식이 맞고, 계정 번호가 중복되지 않고, 요약값이 `RUN_MARKED`가 아닐 때만 목록이다. 하나라도 어긋나면 목록이 없는 것으로 보고 재비교는 실패한다(fail-closed).
- `targetId`가 지금의 대상 표 이름과 다르면 다른 대상의 목록이므로 실패한다.
- 실행 기록 표의 키 제한: 이전 버전의 파티션 `TONLY`는 실행 기록 키 조건(`dynamodb:LeadingKeys`: `CHECKPOINT`, `LOCK`, `INDEX`, `RUN#*`) 밖이라 쓰기가 거절되어 적재가 시작되지 못했다. 키를 `RUN#TARGET_ONLY`로 바꿔 이 조건 안에 넣었다. IAM은 바꾸지 않았다.
- 시험: 적재 흐름이 쓴 실행 기록 표의 모든 파티션 키가 `CHECKPOINT`, `LOCK`, `INDEX`, `RUN#<...>` 중 하나인지 확인한다(`everyRunStorePartitionWrittenByTheLoadFlowIsAnAllowedShape`). 요청을 가로채는 시험이 아니라 쓰기 뒤 표를 훑는 시험이다.

**요약값.** 계정 하나에 속한 대상 항목(계정 묶음, `scanAccountGroups`)을 다음 정규형으로 적고, 이메일 색인 키 함수(`EmailIndexKeyer.indexKey`, HMAC, 비밀 키 사용)에 도메인 접두 `target-only-digest`를 붙여 넣는다. 결과는 값 자체를 담지 않는 요약값이며 목록에도 값은 없다.
- 정규형: 항목마다 표 이름·키·속성 이름 순(정렬)으로 적는다. 모든 문자열은 `길이:내용`으로 적어 구분자(`|`, `=`)나 줄바꿈이 값에 있어도 다른 항목과 섞이지 않게 한다. 값 앞에는 종류 글자를 붙인다: `S` 문자열, `N` 숫자, `B` 불리언, `Z` 없음(null), `O` 그 밖(toString). 그래서 문자열 `"1"`과 숫자 `1`, 문자열 `"true"`와 불리언 `true`는 다른 요약값이 된다. 항목 줄은 정렬하고 줄 수를 앞에 적는다.
- 시험: `theTargetOnlyDigestDoesNotCollideAcrossSeparatorsNewlinesOrValueTypes`(구분자, 줄바꿈, 종류 차이), `theTargetOnlyDigestChangesWithContentAndIsRunMarkedWhenMarked`(내용 변화, 표식).
- 한계 1: 키 함수 이름이 이메일 색인용이므로 전용 함수보다 의미가 흐리다. 전용 함수는 identity 어댑터 변경이 필요해 이번에는 보류했다.
- 한계 2: `O` 종류는 toString에 의존한다. 지금 항목 종류(문자열·숫자·불리언·없음)에서는 안정적이다. 바이트 배열 같은 값이 생기면 종류를 추가해야 한다.
- **표식(`RUN_MARKED`).** 표식 속성 세 개(`xferRunId`, `xferWrittenVersion`, `xferStatusOrigin`) 중 하나라도 있으면 표식 계정이다. 실행기의 상수를 그대로 쓴다. 속성마다 시험이 있다(`aTargetOnlyAccountWithOnlyTheRunIdMarkerIsRunMarked`, `...WrittenVersionMarker...`, `...StatusOriginMarker...`). 이전 버전은 `xferRunId`만 봤다(MINOR-1).
- **표식 정정(이전 버전).** 이전 버전은 "저장된 요약값은 HMAC이라 표식 계정과 절대 같지 않다"고 적었다. 이는 틀렸다. 표식 계정의 요약값은 저장 때와 재계산 때 모두 `RUN_MARKED`로 같아서 통과할 수 있었다. 그래서 두 방어로 막는다.
  - 방어 1(저장 시): 표식 계정이 있으면 목록을 쓰지 않고 거절한다. 목록에 `RUN_MARKED`가 들어가는 것도 막는다.
  - 방어 2(재비교 시): 표식 계정은 목록 값과 상관없이 항상 `TARGET_ONLY_RUN_MARKED`로 실패한다. 저장된 목록에 `RUN_MARKED`가 있으면 읽을 때 깨진 목록으로 본다(목록 없음 처리).
  - 시험: 방어 1은 `aRunMarkedTargetOnlyAccountIsRefusedBeforeTheListIsWritten`, 방어 2는 식별자 수준 `aRunMarkedTargetOnlyAccountFailsEvenWhenTheListHoldsTheSameDigest`. 변이 검사: 방어 1을 끄면 앞 시험이, 방어 2를 끄면 뒤 시험이 실패했다(각 변이 뒤 파일을 원래 바이트로 복원해 확인했다).

**재비교 판정(`recompare`, `reverse-compare`의 정방향 재비교).**
- 목록이 없거나, 깨졌거나, 다른 대상의 것이면 `TARGET_ONLY_LIST_MISSING`으로 실패한다. 대상 전용 계정이 하나도 없어도 실패다.
- 목록이 있으면 대상 전용 계정을 다음으로 나눈다. 계정 하나는 한 번만 센다.
  - 표식이 붙은 계정: 목록과 상관없이 `TARGET_ONLY_RUN_MARKED`(실패).
  - 목록의 계정이고 요약값이 같다: 정상(발견 없음).
  - 목록에 없는 대상 전용 계정이다: `TARGET_ONLY_ACCOUNT`(실패). 늘어난 계정.
  - 목록의 계정인데 요약값이 다르다: `TARGET_ONLY_CHANGED`(실패). 바뀐 계정.
  - 목록의 계정인데 대상 전용이 아니다(없어졌거나 원천 계정이 됐다): `TARGET_ONLY_MISSING`(실패). 줄어든 계정.
- 원천 계정의 누락, 값 차이, 추가 항목은 지금처럼 실패한다.
- 한계 3: 정지 중에도 정상적으로 바뀔 수 있는 항목(예: 만료 삭제)이 있으면 그 계정은 `TARGET_ONLY_CHANGED`로 실패한다. 이 도구는 추측하지 않고 엄격하게 실패시킨다. 이 경우 사람이 확인하고 판단한다.
- 한계 4: 요약값은 계정 묶음 안의 항목 변화만 본다. 계정 묶음 밖에 새로 생긴 항목은 `scanAccountGroups`가 계정을 묶지 못하므로 목록 비교로 잡히지 않는다(§5.2의 고아 항목 한계와 같다).

**첫 적재 전 목록과 잠금(순서 분석).** 목록 저장은 적재 잠금(`LOCK`) 획득 전에 한다. 잠금은 실행기가 쓰기 직전에 잡는다. 분석 결과는 다음과 같다.
- 두 적재가 동시에 시작되는 경우: 둘 다 목록을 계산한다. 먼저 쓴 쪽의 목록을 나중 쪽이 비교한다. 먼저 쓴 쪽이 쓰는 것은 원천 계정 복사뿐이라 목록 밖이므로 요약값이 그대로다. 그래서 나중 쪽도 목록 비교를 통과할 수 있고, 그 뒤 잠금에서 한쪽만 잡힌다(기존 잠금 규칙). 목록이 잘못 통과하는 경로는 없다. 대상 전용 계정이 바뀌면 재비교가 실패한다.
- 목록 저장과 다른 실행의 종료가 겹치는 경우: 종료하는 실행이 쓰는 것도 원천 계정 복사뿐이라 목록 대상 밖이다. 목록이 낡아도 재비교가 실패로 닫힌다(fail-closed). 목록 저장 뒤 첫 쓰기 전에 생긴 대상 전용 계정은 쓰기 전에 거절되지 않고 재비교에서 실패한다.
- 결론: 잘못된 목록으로 거짓 성공이 나는 경로는 찾지 못했다. 남은 한계는 위의 "쓰기 전이 아니라 재비교에서 잡힌다"이다. 잠금 안으로 목록 저장을 옮기면 이 간격도 없어지지만, 실행기 구조 변경이 필요해 이번 변경에서는 하지 않았다. 후속 후보로 남긴다.
- 동시 적재 시험은 하지 않았다(NOT_RUN). 위 분석은 코드 읽기 기준이다.

**되돌리기 뒤 재적재.** 되돌리기는 진행 기록(체크포인트)을 지우지만, 대상 전용 목록(`RUN#TARGET_ONLY`)은 건드리지 않는다(기존 규칙 유지). 그래서 되돌린 뒤 다시 `load`를 하면 진행 기록이 없으므로 첫 적재 경로를 탄다.
- 저장된 목록과 지금 계산한 목록이 같으면 그대로 진행한다.
- 다르면 `TARGET_ONLY_LIST_DIFFERS`로 쓰기 전에 거절한다(종료 2). 쓰인 것은 없다.
- 운영자 조치: 거절되면 목록을 손으로 고치거나 지우지 않는다. 이 도구에는 목록을 지우는 명령이 없고, 이 저장 위치에는 삭제 권한이 없다(아래 권한). 차이의 원인(대상 전용 계정이 생겼는지, 사라졌는지, 바뀌었는지)을 확인하고 Owner에게 보고해 결정을 받는다. 목록을 새로 만드는 절차는 Owner가 승인한 방법으로만 한다. 이 변경에는 그런 명령이 없다.

**되돌리기.** 전체 되돌리기가 대상 전용 계정을 건드리지 않는 기존 규칙은 그대로다. 되돌린 뒤 목록과 같은지 확인하는 읽기 단계는 이번 변경에 넣지 않았다(NOT_RUN, 구조를 바꾸지 않았다).

**추가 비용(코드 읽기 기준, 측정하지 않았다).**
- 첫 적재 한 번에 추가되는 것: 적재 전 점검이 두 번 돈다(목록 저장 전 1회, 실행기 안 1회). 원천 계정 전체 읽기 1회(`readAllSource`), 대상 계정 묶음 전체 스캔 1회(`scanAccountGroups`), 대상 계정 번호 전체 스캔 1회(`listAccountIds`, 상태 표와 대상 표), 저장 뒤 읽기 확인 1회(머리 1건과 조각 쿼리).
- 재비교·역방향 재비교: 목록 읽기(머리 1건과 조각 쿼리 한 번 이상)가 추가된다. 기존 전체 스캔에는 변화가 없다.
- 실제 호출 수와 시간은 측정하지 않았다(NOT_RUN).

**권한.** 이 변경은 새 AWS 권한을 추가하지 않고 인프라 코드를 바꾸지 않았다. 검증한 사실은 platform-infra `08f35e2b`의 `environments/dev/identity-transfer-staging/main.tf`다.
- 실행 기록 표의 키 조건(`dynamodb:LeadingKeys`)은 `CHECKPOINT`, `LOCK`, `INDEX`, `RUN#*`이다(줄 39, 76).
- 쓰기·조회 허용(GetItem, PutItem, Query, UpdateItem)은 그 조건 안에 있다(줄 104, 143). 그래서 `RUN#TARGET_ONLY`의 머리·조각 쓰기와 읽기는 허용 범위다.
- 삭제(DeleteItem)는 `LOCK`(줄 112), `LOCK`과 `CHECKPOINT`(줄 153) 조건뿐이다. 그래서 목록 항목을 지우는 권한은 없다. 이 변경은 목록을 지우는 코드를 넣지 않았다.
- 실제 정책 시뮬레이션(`simulate-principal-policy`)은 하지 않았다(NOT_RUN). 위 내용은 파일을 읽은 결과다.

**시험(완료 기준별).**
- 기준 1(목록을 쓰기 전에 저장하고 저장 확인 뒤에만 적재): 적재 뒤 머리와 목록이 있고 대상 전용 계정은 0건이다(`theTargetOnlyListIsSavedBeforeTheFirstLoadAndHoldsNoValues`). 머리가 없으면 재비교가 실패한다(`aMissingTargetOnlyListMakesRecompareFail`). 머리가 이미 있으면 덮어쓰지 않는다(`aSavedTargetOnlyListIsNeverOverwritten`).
- 기준 2(목록과 정확히 같으면 정상, 늘거나 줄거나 바뀌면 실패): 식별자 수준 시험 5개와 도구 수준 시험(`aTargetOnlyAccountAfterLoadMakesRecompareFail`). 저장 함수와 재비교를 실제로 잇는 시험(`aSavedTargetOnlyListWithOneAccountMatchesTheRecheckOnTheLoadedState`)이 있다.
- 기준 3(표식 계정은 목록에 있어도 실패, 목록이 없거나 깨졌거나 다른 대상이면 실패, 원천 차이는 그대로 실패): 표식은 저장 시 방어와 재비교 방어 시험이 있다(위). 깨진 목록은 `aBrokenTargetOnlyListMakesRecompareFail`, 다른 대상은 `aTargetOnlyListOfAnotherTargetMakesRecompareFail`이다.
- 기준 4(준비용 거절 유지, 운영 적재·되돌리기 거절 유지): 기존 시험이 그대로 통과한다.
- 기준 5(되돌리기 기존 규칙): 기존 시험이 그대로 통과한다.
- 조각 쓰기 식별자: `leftoverTargetOnlyChunksDoNotBlockTheNextSave`(남은 조각이 있어도 다음 저장과 재비교가 된다). 이 시험은 `writeId` 필터를 끄면 실패한다는 것을 추론으로만 확인했다(변이 검사는 하지 않았다).
- 키 모양: `everyRunStorePartitionWrittenByTheLoadFlowIsAnAllowedShape`.

**운영자가 알아야 할 고정 상태(N2, N3).**
- N2: 목록 머리는 표마다 하나이고 지울 권한이 없다(설계상 의도). 두 경우는 같은 연습 번호로 회복되지 않는다. (가) `TARGET_ONLY_LIST_DIFFERS`가 한 번 나면 이후 적재가 계속 거절된다. (나) 목록 없이 시작된 옛 버전 체크포인트를 이어 쓰면 재비교가 계속 `TARGET_ONLY_LIST_MISSING`으로 실패한다. 둘 다 실패로 닫히므로 안전 문제는 아니다. 운영자 할 일: (가) 되돌리기 판정이 허용하는 경우 되돌리고, Owner가 승인한 새 연습 번호(표 이름이 달라짐)로 처음부터 다시 한다. (나) 옛 체크포인트를 이어 쓰지 않는다. 되돌리고 새 번호로 다시 적재한다. 어느 경우도 목록을 손으로 고치거나 지우지 않는다. 지우기 권한은 이 표에 없다.
- N3: 요약값에는 키 식별자(`keyId#`)가 앞에 붙는다. 키를 회전하면 목록의 모든 계정이 `TARGET_ONLY_CHANGED`로 실패한다(실패로 닫힘). 운영자 할 일: 회전이 있었으면 그 목록으로 재비교하지 않는다. 같은 번호로 다시 적재하지 않고 N2의 절차를 따른다.
- 이 절의 키 변경(`TONLY` → `RUN#TARGET_ONLY`)으로 이전 버전이 만든 목록은 같은 번호에 남지 않는다. 이전 버전으로 시작한 연습 번호는 N2(나)와 같이 다룬다.

**변이 검사 결과(이번 라운드, 파일은 원래 바이트로 복원 확인).**
- (b) `COPY_NOT_IN_SOURCE` 끄기: 실패 확인(aCopyListNamingAnAccountOutsideTheSourceIsRefusedBeforeAnyWrite). 파일 원래 바이트로 복원 확인.
- (a) 준비용 거절 본문 끄기: 실패 확인(aStagingFirstLoadWithATargetOnlyAccountIsRefusedBeforeTheListIsWritten). 복원 확인.
- (a) 준비용 거절 호출 제거: 잡히지 않음(NOT_DETECTED). 전체 DynamoLocal 시험 클래스가 모두 통과했다. 이유: 이 상황은 (b)와 0건 검사가 먼저 막으므로 도구 수준에서 (a)만 단독으로 일어나지 않는다. 함수 단위 시험은 본문만 본다. 후속 후보: 목록 쓰기 함수에 준비용 여부를 넘겨 호출 자체를 시험한다(미구현).
- 조각 writeId 필터 끄기: 실패 확인(leftoverTargetOnlyChunksDoNotBlockTheNextSave). 복원 확인.

**결과 표기.** 이 절의 시험 개수와 변이 검사 결과는 구현 보고(작업 보고와 PR 본문)에 적는다. 이 계약에는 실제 실행 결과를 적지 않는다.
