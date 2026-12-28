# platform-services Core DB V4~V6 적용·복구 계획 (초안, 미적용)

- 대상: identity 모듈 Flyway(`identity` Schema, `docs/runbooks/identity-schema-ownership.md`), DEV Aurora PostgreSQL. PROD 아님.
- 상태: 초안. 실제 적용은 Owner 승인 게이트. 이 문서로 적용하지 않는다. 적용 방법 자체가 Owner 결정 전이다(§0.2).
- 현재 전제: V4(`account_status_lifecycle`), V5(`dev_ai_access_eligibility`), V6(`shared_signup`)은 모두 dev 에 병합되어 있다. 적용은 한 번에 V4 → V5 → V6 순서로 진행한다.
- 근거 코드: `platform-core/identity/src/main/resources/db/migration/V4~V6`, `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/jdbc/HistoryProfile.java`(기대 checksum), `platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/persistence/IdentityRuntimeSchemaPrivileges.java`, `platform-core/app/docs/identity-runtime-db.md`(migration 단계 계약), `.github/workflows/dev-ecs-release.yml`(`DB_APPLIED_SHA_CORE` 게이트), platform-infra `environments/dev/platform/services.tf:80`(DEV Core 환경 값).
- 아래 SQL 은 모두 `identity.` Schema 를 명시한다. 개인정보(이메일·전화번호 등) 원문은 조회하지 않고 집계만 쓴다.
- `<runtime_role>` 은 Owner 가 알려 주는 런타임 계정 이름이다. 비밀값·host 는 이 문서에 쓰지 않는다.

## 0. 필수 선행 조건: 백업·복구 지점 (MUST)
이 절을 통과하기 전에는 migrate 하지 않는다.
1. 적용 직전 수동 스냅샷(Aurora 클러스터 스냅샷)을 만들고, 스냅샷 ID 와 생성 시각을 작업 기록에 남긴다. 자동 백업만 믿지 않는다.
2. 스냅샷 상태가 `available` 인지 확인한다.
3. 복원 가능 여부를 검증한다: 같은 스냅샷을 임시 클러스터로 복원하거나(권장), 최소한 Point-in-Time 복원 가능 시간 범위(`LatestRestorableTime`)가 적용 시각 직전을 포함하는지 확인한다. 임시 클러스터를 썼다면 `identity.flyway_schema_history` 와 `identity.platform_accounts` 행 수가 원본과 같은지 보고 삭제한다.
4. 1~3 중 하나라도 확인하지 못하면 중단하고 Owner 에게 보고한다.
- 스냅샷 복원은 최후 수단이다. 새 클러스터를 만들고, Carelog·Finance 데이터도 함께 과거 시점으로 돌아간다. identity 만 되돌리는 방법이 아니므로 §4 의 forward-fix 로 해결되지 않을 때만 §6 으로 넘겨 Owner 가 판단한다.

## 0.1 실행 주체와 도구
- 이 저장소에는 V4~V6 적용 실행 도구(check·migrate 명령)가 없다. platform-infra 에 기본 꺼짐 1회 작업(check/migrate)을 준비 중이며, 병합·승인 전에는 실행하지 않는다.
- 준비 전까지 실행 주체는 "미정"이다. 임의로 `flyway` 명령, 앱 기동, 스크립트로 적용하지 않는다.
- 실행자·도구·명령 확정은 Owner 승인 사항이다. 확정되면 이 절을 실제 값으로 바꾸고 다시 리뷰한다.

## 0.2 적용 방법 Owner 결정 (실행 금지 상태)
적용 방법은 아직 정해지지 않았다. Owner 가 고르기 전에는 어떤 방법으로도 적용하지 않는다. 이 문서는 결정을 지어내지 않는다.
- 방법 A: Java 경로 유지. migration 단계를 `IdentityLegacySchemaGuard` → Flyway migrate → `IdentityRuntimeSchemaPrivileges.reconcile` 순서로 실행한다. `platform-core/app/docs/identity-runtime-db.md` 의 계약과 일치한다. 전제: 실행 계정과 런타임 계정이 **다른** 계정이어야 한다(§1.2). 같은 계정이면 reconcile 이 자기 이력 표 권한을 회수해 다음 검증이 실패한다(`IdentityV4V6SameRolePrivilegeTest` 로 재현). 이 경우 방법 A 는 쓸 수 없다.
- 방법 B: Flyway CLI 적용. 이 경로는 `IdentityLegacySchemaGuard` 와 reconcile 을 둘 다 건너뛴다. 따라서 위 계약 문서와 다르다. 계약 문서를 고치거나 예외를 승인해야 한다. 대신 guard 가 보던 조건은 §3 의 사전 점검 SQL 로 같은 조건을 직접 확인한다. 실행 계정이 런타임 계정과 같으면 실행 계정이 표 소유자이므로 추가 권한 부여 없이 DML 이 가능하다(§1.2). 다른 계정이면 런타임 계정 권한을 부여해야 하며, 부여 방법(DEFAULT PRIVILEGES 또는 직접 GRANT)과 그 승인 경로는 Owner 가 정한다. 이 런북은 권한 부여를 실행하지 않는다.
- 어느 방법이든 Owner 결정을 받은 뒤 이 문서의 해당 부분을 확정하고 다시 리뷰한다.

## 1. 적용 순서
1. 적용 SHA: dev 의 V4~V6 을 포함한 커밋(전체 40자 SHA)을 기록한다. 이 SHA 의 migration 파일만 쓴다.
2. 적용 방식: §0.2 의 Owner 결정 전에는 실행하지 않는다. 자동 적용에 기대지 않는다.
3. 사전 점검(§3) 전 항목 통과, 계정 관계 판정(§1.2)과 guard 조건 확인이 끝나야 한다. 다른 계정이면 권한 부여가 필요하므로 적용 전에 중단하고 Owner 에게 묻는다.
4. 적용 뒤 §3.1 로 버전별 상태를 확인하고, 통과하면 §5 의 기준점을 갱신한 뒤 Core 를 배포한다.

### 1.1 금지 명령 (MUST NOT)
- `flyway clean`, Schema 초기화·재생성, `baseline` 재실행.
- `flyway repair`, `identity.flyway_schema_history` 행 직접 수정·삭제.
- 검증 우회: `validateOnMigrate=false`, `ignoreMigrationPatterns` 확대, `outOfOrder=true`, checksum 강제 맞춤.
- 위가 필요해 보이면 이 런북의 범위를 벗어난 사고다. 작업을 멈추고 §6 으로 넘긴다.

### 1.2 실행 계정 판정과 중단 조건 (단일 기준)
- 이 판정은 적용 **전** §3 에서 한다. 적용 뒤에 판정하지 않는다(적용 뒤에는 DB 가 이미 바뀌었다).
- DEV Core 는 서버용과 migration용 접속 정보가 같은 계정을 가리키는 것이 읽기 조회로 확인되었다. 따라서 "같은 계정이면 무조건 중단"은 쓰지 않는다. 계정 관계에 따라 아래처럼 나눈다.
- 공통 중단 조건(해당하면 적용하지 않고 Owner 에게 보고):
  1. 실행 계정(`current_user`)이 `identity.platform_accounts` 소유자 또는 그 구성원이 아니다.
  2. 실행 계정이 `identity.flyway_schema_history` 를 읽을 수 없다.
  3. §3 의 guard 조건(legacy public 상태) 중 하나라도 해당한다.
- 같은 계정(`same_account = true`):
  - 방법 A(Java 경로) 금지. reconcile 이 자기 이력 표 권한을 회수한다.
  - 방법 B(CLI)만 후보다. 실행 계정이 표 소유자이므로 DML 권한 부여가 필요 없다는 것이 근거다. 적용 뒤 §3.2 로 항목별 확인한다. 이 경우 `history_select` 는 소유자라 `true` 가 정상이다.
- 다른 계정(`same_account = false`):
  - 런타임 계정 권한 부여가 별도로 필요하다. 권한 부여 방법과 승인이 정해지기 전에는 적용 전 중단하고 Owner 에게 묻는다.
- 두 경우 모두 적용 뒤 §3.2 의 런타임 계정 권한을 항목별로 확인하고, 하나라도 없으면 기준점(§5)을 갱신하지 않는다.
- Flyway 버전: Flyway core **12.4.0** (`./gradlew -p platform-core :identity:dependencies --configuration runtimeClasspath` 로 확인, Spring Boot 4.1.1 BOM 이 관리). CLI 를 쓸 경우 같은 버전을 쓴다.

## 2. 잠금 시간과 영향
| 문 | 잠금 | 시간 |
|---|---|---|
| V4 `ADD COLUMN version bigint NOT NULL DEFAULT 0` | ACCESS EXCLUSIVE | PG 11+ 이면 상수 기본값이라 메타데이터만 바뀜(재작성 없음), 수 ms |
| V4 `DROP CONSTRAINT` / `ADD CONSTRAINT ... CHECK (status IN 4개)` | ACCESS EXCLUSIVE | CHECK 추가는 `NOT VALID` 가 없어 `platform_accounts` 전체를 스캔. 행 수에 비례 |
| V5 `ADD COLUMN dev_ai_access varchar(16)` | ACCESS EXCLUSIVE | 기본값 없음, 수 ms |
| V5 `ADD CONSTRAINT ... CHECK` | ACCESS EXCLUSIVE | 새 열이 전부 NULL 이라 통과하지만 스캔은 일어남. 행 수에 비례 |
| V6 `CREATE TABLE`/`FUNCTION`/`TRIGGER` | 새 객체, `platform_accounts` 에는 FK 참조용 SHARE ROW EXCLUSIVE 짧게 | 수 ms |
- 영향: 잠금 동안 `platform_accounts` 읽기·쓰기 전부 대기(로그인, 토큰 갱신, 가입). DEV 계정 수가 적으면 1초 미만 예상이나 실측 없음(UNKNOWN).
- 더 위험한 것은 잠금 "대기": 긴 트랜잭션이 테이블을 잡고 있으면 ALTER 가 줄을 서고, 그 뒤 모든 요청이 막힌다. 그래서 `lock_timeout` 을 3초로 둔다(§3).
- 큰 테이블 대비 대안(이번 범위 아님): CHECK 를 `NOT VALID` 로 추가하고 별도 `VALIDATE CONSTRAINT` 로 나누는 것. 이미 검수된 migration 을 바꾸는 일이라 PROD 전에 판단.

## 3. 사전 점검 SQL (읽기 전용, 적용 전)
```sql
-- 세션 설정: 잠금 대기 3초 초과 시 실패(줄 서기 방지), 문장 시간 60초
SET lock_timeout = '3s';
SET statement_timeout = '60s';
-- 버전: 11 이상이어야 V4 ADD COLUMN DEFAULT 가 재작성 없이 끝난다
SHOW server_version;
SELECT current_user AS exec_role;
```
```sql
-- 실행 계정 판정(§1.2). can_migrate·can_read_history 가 false 면 중단. same_account 는 경로를 고르는 값이다(true: 방법 B 만 후보, false: 권한 부여 필요해 중단하고 Owner 에게 묻는다)
SELECT current_user = '<runtime_role>' AS same_account;
SELECT pg_has_role(current_user, tableowner, 'MEMBER') AS can_migrate
  FROM pg_tables WHERE schemaname = 'identity' AND tablename = 'platform_accounts';
SELECT has_table_privilege(current_user, 'identity.flyway_schema_history', 'SELECT') AS can_read_history;
```
```sql
-- guard 조건(IdentityLegacySchemaGuard 코드와 같은 조건). CLI 는 guard 를 건너뛰므로 직접 확인한다.
-- 기대값: 모두 0 행. 1 행 이라도 있으면 중단하고 Owner 에게 보고한다
SELECT relation.relname FROM pg_catalog.pg_class relation
  JOIN pg_catalog.pg_namespace n ON n.oid = relation.relnamespace
 WHERE n.nspname = 'public' AND relation.relkind IN ('r', 'p')
   AND relation.relname IN ('platform_accounts', 'password_credentials', 'external_identities',
                            'refresh_token', 'product_clients', 'carelog_registration_operation', 'shared_signup');
SELECT version, description FROM public.flyway_schema_history
 WHERE (version = '1' AND lower(trim(description)) = 'identity schema')
    OR (version = '2' AND lower(trim(description)) = 'refresh session single account');
```
- 두 번째 쿼리는 `public.flyway_schema_history` 가 있을 때만 실행한다(없으면 "없음"으로 본다). 첫 번째는 public 스키마의 Identity 표 7개 목록이다.
```sql
-- 적용 이력: V1~V3 만 success 여야 하고, 실패 행이 0 이어야 한다
SELECT version, description, checksum, success, installed_on
  FROM identity.flyway_schema_history ORDER BY installed_rank;
SELECT count(*) AS failed FROM identity.flyway_schema_history WHERE success = false;
```
```sql
-- 크기와 집계(잠금 시간 추정). 원문 조회 없음
SELECT count(*) FROM identity.platform_accounts;
SELECT pg_size_pretty(pg_total_relation_size('identity.platform_accounts'));
SELECT status, count(*) FROM identity.platform_accounts GROUP BY status;
-- V4 CHECK 위반 행이 없어야 한다: 상태값은 ACTIVE·INACTIVE 만 있어야 한다(위 집계로 확인)
-- 이름 충돌이 없어야 한다(0 행)
SELECT column_name FROM information_schema.columns
 WHERE table_schema = 'identity' AND table_name = 'platform_accounts'
   AND column_name IN ('version', 'dev_ai_access');
-- 제약 정의와 검증 상태(convalidated). 적용 전에는 status_check 만 있어야 한다
SELECT c.conname, pg_get_constraintdef(c.oid) AS definition, c.convalidated
  FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
 WHERE n.nspname = 'identity'
   AND c.conname IN ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
-- 신규 객체 존재 여부(적용 전: 모두 NULL)
SELECT to_regclass('identity.shared_signup'), to_regproc('identity.shared_signup_guard_update');
```
```sql
-- 긴 트랜잭션. 권한 한계: pg_read_all_stats 가 없으면 다른 계정 세션의 state·wait_event 는 NULL 로 보인다. query 원문은 출력하지 않는다
SELECT pid, state, wait_event_type, now() - xact_start AS age
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;
-- 표를 잡고 있거나 기다리는 세션(pg_locks 기준). 원문 없음
SELECT l.pid, l.mode, l.granted, now() - a.xact_start AS age
  FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
 WHERE l.relation = 'identity.platform_accounts'::regclass
 ORDER BY age DESC NULLS LAST;
```
- 긴 트랜잭션이나 대기 세션이 있으면 중단하고 원인이 끝날 때까지 기다린다. 강제 종료는 Owner 승인 뒤에만 한다.
- `lock_timeout` 3초는 Flyway 연결 파라미터(`-initSql` 등)로도 걸어 migrate 세션에 같이 적용한다.

### 3.0 기대 checksum (HistoryProfile.java 값, Flyway CRC 정수)
| 버전 | 파일 | 기대 checksum |
|---|---|---|
| 1 | V1__identity_schema.sql | -1454289175 |
| 2 | V2__refresh_session_single_account.sql | 1506915702 |
| 3 | V3__carelog_registration_operation.sql | 1006919839 |
| 4 | V4__account_status_lifecycle.sql | -388694971 |
| 5 | V5__dev_ai_access_eligibility.sql | 855838378 |
| 6 | V6__shared_signup.sql | 2019566057 |

### 3.1 버전별 적용 상태 재조회 (MUST, 적용 직후와 실패 직후 매번)
이력 표를 직접 읽는다. `flyway info` 출력에 기대지 않는다.
```sql
-- 기대 checksum 과 이력 표를 행마다 대조한다. match 가 false 거나 success 가 NULL 이면 중단
SELECT e.version, h.success, h.installed_on, (h.checksum = e.expected) AS match
  FROM (VALUES ('1', -1454289175), ('2', 1506915702), ('3', 1006919839),
               ('4', -388694971), ('5', 855838378), ('6', 2019566057)) AS e(version, expected)
  LEFT JOIN identity.flyway_schema_history h
    ON h.version = e.version AND h.success
 ORDER BY e.version;
SELECT count(*) AS failed FROM identity.flyway_schema_history WHERE success = false;
```
```sql
-- 새 열, 새 제약, 새 표(적용 완료 기대값: 열 2개, 제약 2개 모두 convalidated = true, shared_signup 존재)
SELECT column_name FROM information_schema.columns
 WHERE table_schema = 'identity' AND table_name = 'platform_accounts'
   AND column_name IN ('version', 'dev_ai_access');
SELECT c.conname, pg_get_constraintdef(c.oid) AS definition, c.convalidated
  FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
 WHERE n.nspname = 'identity'
   AND c.conname IN ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
SELECT to_regclass('identity.shared_signup'), to_regproc('identity.shared_signup_guard_update');
```
- 판정: 6행 모두 `success = true` 이고 `match = true`, `failed = 0`, 새 열·제약·표가 기대값과 같아야 적용 완료로 본다. 하나라도 어긋나면 기준점을 올리지 않고 보고한다.
- 버전마다 "이력 행 success"와 "실제 객체 존재"가 둘 다 맞아야 한다. 둘이 어긋나면 중단한다.
- Flyway 는 버전마다 따로 커밋한다. 일부만 적용될 수 있으므로(§4.1) 실패 뒤에는 이 조회로 버전별 상태를 기록한다.

### 3.2 런타임 계정 권한 확인 (적용 직후, 기준점 갱신 전 MUST)
`has_table_privilege` 는 쉼표로 나열한 권한 중 **하나라도** 있으면 true 를 돌려준다. 그래서 권한마다 따로 본다. 기대값과 다르면 기준점을 올리지 않는다.
```sql
SELECT
  has_schema_privilege('<runtime_role>', 'identity', 'USAGE') AS schema_usage,
  has_table_privilege('<runtime_role>', 'identity.platform_accounts', 'SELECT') AS accounts_select,
  has_table_privilege('<runtime_role>', 'identity.platform_accounts', 'INSERT') AS accounts_insert,
  has_table_privilege('<runtime_role>', 'identity.platform_accounts', 'UPDATE') AS accounts_update,
  has_table_privilege('<runtime_role>', 'identity.platform_accounts', 'DELETE') AS accounts_delete,
  has_table_privilege('<runtime_role>', 'identity.shared_signup', 'SELECT') AS signup_select,
  has_table_privilege('<runtime_role>', 'identity.shared_signup', 'INSERT') AS signup_insert,
  has_table_privilege('<runtime_role>', 'identity.shared_signup', 'UPDATE') AS signup_update,
  has_table_privilege('<runtime_role>', 'identity.shared_signup', 'DELETE') AS signup_delete,
  has_table_privilege('<runtime_role>', 'identity.flyway_schema_history', 'SELECT') AS history_select;
```
- 기대값: 스키마 USAGE 와 나머지 DML 9개는 모두 `true`. `history_select` 는 다른 계정이면 `false`, 같은 계정이면 소유자라 `true` 가 정상이다.
- 하나라도 기대와 다르면 **기준점 갱신 금지**(§5). 권한 부여는 이 런북 범위 밖이며 Owner 결정이다.
- 현재 기능은 OFF 라 `shared_signup` 쓰기는 즉시 장애를 내지 않는다. 그래도 기준점 조건은 그대로 적용한다.

## 4. 실패 처리: forward-fix 절차 (되돌리기 대신 앞으로 고치기)
- 원칙: 적용된 V4~V6 파일은 지우지 않는다. 코드 revert 만 하면 Flyway 가 "적용됐는데 파일 없음"을 문제 삼을 수 있다.
- 실패한 버전만 다룬다. 이미 success 인 버전은 건드리지 않는다. §1.1 금지 명령은 쓰지 않는다.

### 4.1 중간 실패별 상태와 이어서 실행
Flyway 는 버전마다 별도 트랜잭션으로 적용한다. PostgreSQL DDL 은 트랜잭션이라 실패한 버전의 변경만 롤백되고, 앞 버전은 남는다.

| 실패 지점 | 남는 상태 | 다음 행동 |
|---|---|---|
| V4 실패 | V1~V3 success, V4·V5·V6 객체 없음 | §3.1 로 확인. 원인이 잠금 대기 같은 일시 원인이고 실패 행이 0 이면 같은 SHA 로 migrate 를 다시 실행한다(V4 부터 이어서) |
| V5 실패 | V1~V4 success, V4 효과(`version` 열, 새 `status` CHECK) 남음, V5·V6 없음 | 같은 방식. V5 부터 이어서 적용한다 |
| V6 실패 | V1~V5 success, V6 객체 없음 | 같은 방식. V6 부터 이어서 적용한다 |
- 공통 규칙: 실패 행(`success = false`)이 남아 있으면 재실행하지 않는다(재실행하려면 이력 복구가 필요하고 그것은 금지다). §6 으로 넘긴다.
- 이어서 실행할 때도 §1.2 판정과 §3 사전 점검을 다시 한다.
- Flyway 가 실패 시 이력에 실패 행을 남기는지, 남을 때 다음 실행이 어떻게 막히는지는 이 저장소에서 실제로 확인하지 않았다(UNKNOWN). 실패가 나면 §3.1 로 실제 상태를 먼저 기록한다.

1. 스키마 자체가 틀림: 새 번호(V7~)로 고치는 migration 을 만들어 PR·검수·적용. 기존 V 파일 수정 금지(checksum 불일치).
2. 앱만 문제: §4.2 조건을 만족할 때만 앱 이미지를 이전 것으로 되돌리고 스키마는 둔다.

### 4.2 이전 이미지 롤백 선행 조건 (MUST)
- 데이터 상태 호환: 이전 코드는 `status` 값 `ACTIVE`·`INACTIVE` 만 안다. 롤백 전에 아래 결과가 0 이어야 한다. 0 이 아니면 롤백하지 않고 forward-fix 한다.
  ```sql
  SELECT count(*) FROM identity.platform_accounts WHERE status IN ('SUSPENDED', 'WITHDRAWN');
  ```
- 시험으로 확인한 것: 새 열이 있는 상태에서 옛 형태의 INSERT·상태 UPDATE 는 동작하고 기존 행이 유지된다(`IdentityV4V6OldCoreCompatibilityTest`). 이 시험의 UPDATE 는 옛 Hibernate SQL 원문과 같지 않다. 새 열을 참조하지 않는다는 점만 확인했다.
- 확인하지 않은 것(UNKNOWN): 옛 이미지의 기동 자체(Hibernate validate 포함), 옛 이미지의 Flyway 검증 동작.
- 검증 우회 설정(§1.1)은 롤백을 위해서도 켜지 않는다.
- 새 열(`version`, `dev_ai_access`)과 `shared_signup` 테이블은 이전 코드가 쓰지 않으므로 남겨 둔다.

## 5. DB_APPLIED_SHA_CORE 갱신 절차
- 의미: "이 SHA 까지의 Core migration 이 DEV DB 에 적용됐다." `dev-ecs-release` 는 이 SHA 이후 `platform-core/identity/src/main/resources/db/migration/` 이 바뀌었으면 Core 배포를 건너뛴다(publish 는 함). 자동 적용은 없다.
- 갱신 전 확인(MUST, 모두 통과해야 함). 하나라도 실패하면 기준점을 올리지 않는다:
  1. 적용에 쓴 정확한 dev 커밋 SHA 를 기록한다(전체 40자).
  2. §3.1 의 6행 모두 `success = true`, `match = true` 이다.
  3. 실패 행이 0 이다(§3.1 `failed = 0`).
  4. 새 열·새 제약(convalidated = true)·`shared_signup` 이 §3.1 기대값과 같다.
  5. §3.2 의 런타임 계정 권한이 모두 기대값과 같다. 권한이 없으면 기준점 갱신 금지.
  6. 같은 SHA 를 대상으로 한 검증(validate)이 성공했다. 방법은 §0.2 에서 Owner 가 정한 방식을 따른다.
- 그다음 Owner(또는 위임된 운영 세션)가 저장소 변수 `DB_APPLIED_SHA_CORE` 를 그 SHA 로 바꾼다. 저장소 설정 변경이므로 운영 세션만 한다(RPL-400).
- 기준점을 확인 전에 먼저 올리면 미적용 또는 권한 미비 스키마로 배포된다. 순서를 바꾸지 않는다.

### 5.1 Core 배포
- DEV Core 는 platform-infra `environments/dev/platform/services.tf:80` 에서 `SPRING_FLYWAY_ENABLED = "false"` 로 고정되어 있다(기동 때 migration 을 하지 않는다). 그래서 적용은 §0.2 의 별도 경로로만 한다.
1. dev 최신 SHA 로 Core 를 수동 배포한다.
2. ECS 서비스 desired count 가 0 이면 작업 정의만 등록되고 실제 기동은 없다. 1대 이상을 실제로 띄운다.
3. 띄운 1대에서 로그인 확인을 한다(테스트 계정으로, 개인정보 원문을 로그에 남기지 않는다).
4. 로그인 확인이 실패하면 §4 로 돌아가 원인을 확인하고, 기준점은 그대로 둔다.

## 6. 사고 복구 (이 런북 범위 밖)
- 다음은 이 런북으로 하지 않는다: 실패 이력 행 정리, `flyway_schema_history` 수정, 열·제약·테이블 삭제, 스냅샷 복원, 런타임 계정 권한 부여.
- 이런 조치가 필요하면 작업을 멈추고 Owner 에게 보고한다. 별도 사고 복구 계획(대상 버전, 실행자, 데이터 손실 범위, §0 스냅샷 사용 여부)을 쓰고 Owner 승인을 받은 뒤에만 실행한다.

## 7. F3 근거 확인 결과: DEV Flyway 설정
- 확인한 사실(platform-infra `environments/dev/platform/services.tf:80`): `core_container_environment` 에 `SPRING_FLYWAY_ENABLED = "false"` 가 리터럴로 고정되어 있다. 주석도 "Migrations run separately from app start" 이다.
- 확인한 사실(이 저장소 `platform-core/app/docs/identity-runtime-db.md`): runtime-only 배포는 `SPRING_FLYWAY_ENABLED=false` 와 `PLATFORM_IDENTITY_RUNTIME_ONLY=true` 를 요구한다. 코드(`IdentityPersistenceConfiguration.validateRuntimeOnly`)도 같은 조건을 강제한다.
- 따라서 DEV Core 는 기동 때 Flyway 검증으로 실패하지 않는다. 이 전제로 "검증 실패로 Core 가 못 뜬다"는 가정을 쓰지 않는다.
- 앱 롤백 조건은 §4.2 의 `SUSPENDED`·`WITHDRAWN` 0건 하나로 둔다.

## UNKNOWN
- DEV PG 버전, `platform_accounts` 행 수, 현재 `DB_APPLIED_SHA_CORE` 값, 실행 계정·런타임 계정의 실제 이름과 소유 관계, 적용 방법 자체(§0.2 Owner 결정 전).
- Flyway 실패 시 이력 행 남김 방식과 재실행 차단 동작(§4.1).
- 옛 이미지의 기동·Flyway 검증 동작(§4.2).
- 긴 트랜잭션 세션의 상세 상태(권한에 따라 NULL 로 보일 수 있음, §3).
- 스냅샷 복원 소요 시간, 잠금 실측 시간.
