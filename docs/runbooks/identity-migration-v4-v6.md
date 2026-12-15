# platform-services Core DB V4~V6 적용·복구 계획 (초안, 미적용)

- 대상: identity 모듈 Flyway(`identity` Schema, `docs/runbooks/identity-schema-ownership.md`), DEV Aurora PostgreSQL. PROD 아님.
- 상태: 초안. 실제 적용은 Owner Gate. 이 문서로 적용하지 않는다. V4·V5 는 #94, V6 은 #96 이 병합되기 전에는 dev 에 없다.
- 근거 코드: platform-services `claude/rpl-464-signup-disconnect-core`(a6d5740)의 `platform-core/identity/src/main/resources/db/migration/V4~V6`, dev `.github/workflows/dev-ecs-release.yml:136-140`.
- 아래 SQL 은 모두 `identity.` Schema 를 명시한다.

## 0. 필수 선행 조건: 백업·복구 지점 (MUST)
이 절을 통과하기 전에는 migrate 하지 않는다.
1. 적용 직전 수동 스냅샷(Aurora 클러스터 스냅샷)을 만들고, 스냅샷 ID 와 생성 시각을 작업 기록에 남긴다. 자동 백업만 믿지 않는다.
2. 스냅샷 상태가 `available` 인지 확인한다.
3. 복원 가능 여부를 검증한다: 같은 스냅샷을 임시 클러스터로 복원하거나(권장), 최소한 Point-in-Time 복원 가능 시간 범위(`LatestRestorableTime`)가 적용 시각 직전을 포함하는지 확인한다. 임시 클러스터를 썼다면 `identity.flyway_schema_history` 와 `identity.platform_accounts` 행 수가 원본과 같은지 보고 삭제한다.
4. 1~3 중 하나라도 확인하지 못하면 중단하고 Owner 에게 보고한다.

## 1. 적용 순서
1. #94 병합(V4 `account_status_lifecycle`, V5 `dev_ai_access_eligibility`).
2. #96 병합(V6 `shared_signup`). V6 은 V4·V5 뒤 번호라 Flyway 가 순서대로 적용한다.
3. 적용 방식: Core 기동 시 Flyway 자동 적용이 아니라, 승인된 실행자가 dev 병합 SHA 로 Flyway migrate 를 실행한다(현재 CD 는 적용하지 않고 "미적용이면 배포 건너뜀" 게이트만 있음, §5).
4. 적용 뒤 `DB_APPLIED_SHA_CORE` 갱신 → 그 다음 Core 배포.
- 추천: 두 단계로 나눈다. 단계 A = V4·V5(#94 병합 SHA, `-target=5`), 단계 B = V6(#96 병합 SHA). 단계마다 §3.1 상태 재조회와 §5 기준점 갱신을 따로 한다.

### 1.1 금지 명령 (MUST NOT)
- `flyway clean`, Schema 초기화·재생성, `baseline` 재실행.
- `flyway repair`, `identity.flyway_schema_history` 행 직접 수정·삭제.
- 검증 우회: `validateOnMigrate=false`, `ignoreMigrationPatterns` 확대, `outOfOrder=true`, checksum 강제 맞춤.
- 위가 필요해 보이면 이 런북의 범위를 벗어난 사고다. 작업을 멈추고 §6 으로 넘긴다.

## 2. 잠금 시간과 영향
| 문 | 잠금 | 시간 |
|---|---|---|
| V4 `ADD COLUMN version bigint NOT NULL DEFAULT 0` | ACCESS EXCLUSIVE | PG 11+ 이면 상수 기본값이라 메타데이터만 바뀜(재작성 없음), 수 ms |
| V4 `DROP CONSTRAINT` / `ADD CONSTRAINT ... CHECK (status IN 4개)` | ACCESS EXCLUSIVE | CHECK 추가는 `NOT VALID` 가 없어 `platform_accounts` 전체를 스캔. 행 수에 비례 |
| V5 `ADD COLUMN dev_ai_access varchar(16)` | ACCESS EXCLUSIVE | 기본값 없음, 수 ms |
| V5 `ADD CONSTRAINT ... CHECK` | ACCESS EXCLUSIVE | 새 열이 전부 NULL 이라 통과하지만 스캔은 일어남. 행 수에 비례 |
| V6 `CREATE TABLE`/`FUNCTION`/`TRIGGER` | 새 객체, `platform_accounts` 에는 FK 참조용 SHARE ROW EXCLUSIVE 짧게 | 수 ms |
- 영향: 잠금 동안 `platform_accounts` 읽기·쓰기 전부 대기(로그인, 토큰 갱신, 가입). DEV 계정 수가 적으면 1초 미만 예상이나 실측 없음(UNKNOWN).
- 더 위험한 것은 잠금 "대기": 긴 트랜잭션이 테이블을 잡고 있으면 ALTER 가 줄을 서고, 그 뒤 모든 요청이 막힌다. 그래서 `lock_timeout` 을 짧게 둔다(§3).
- 큰 테이블 대비 대안(이번 범위 아님): CHECK 를 `NOT VALID` 로 추가하고 별도 `VALIDATE CONSTRAINT` 로 나누는 것. 이미 검수된 migration 을 바꾸는 일이라 PROD 전에 판단.

## 3. 사전 점검 SQL (읽기 전용)
```sql
-- 버전: 11 이상이어야 V4 ADD COLUMN DEFAULT 가 재작성 없이 끝난다
SHOW server_version;
-- 적용 이력: 단계 A 전에는 V1~V3 만, 단계 B 전에는 V1~V5 만 success 여야 하고 실패 행이 0 이어야 한다
SELECT version, description, checksum, success, installed_on
  FROM identity.flyway_schema_history ORDER BY installed_rank;
-- 크기: 잠금 시간 추정
SELECT count(*) FROM identity.platform_accounts;
SELECT pg_size_pretty(pg_total_relation_size('identity.platform_accounts'));
-- V4 CHECK 위반 행이 없어야 한다(있으면 migrate 실패)
SELECT status, count(*) FROM identity.platform_accounts GROUP BY status;
-- 이름 충돌이 없어야 한다
SELECT column_name FROM information_schema.columns
 WHERE table_schema = 'identity' AND table_name = 'platform_accounts'
   AND column_name IN ('version', 'dev_ai_access');
SELECT c.conname FROM pg_constraint c JOIN pg_namespace n ON n.oid = c.connamespace
 WHERE n.nspname = 'identity'
   AND c.conname IN ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
SELECT to_regclass('identity.shared_signup'), to_regproc('identity.shared_signup_guard_update');
-- 긴 트랜잭션: 잠금 대기 원인. query 원문은 출력하지 않는다(개인정보·비밀값이 섞일 수 있음)
SELECT pid, state, wait_event_type, now() - xact_start AS age
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;
```
- 실행 세션 설정: `SET lock_timeout = '3s'; SET statement_timeout = '60s';` (Flyway 는 `-initSql` 또는 연결 파라미터로 전달).
- 기대값(단계 A 전): `platform_accounts_status_check` 는 있어야 함(V4 가 DROP 함), `dev_ai_access_check`·`shared_signup` 은 없어야 함.

### 3.1 버전별 적용 상태 재조회 (MUST, migrate 직후와 실패 직후 매번)
```sql
SELECT version, checksum, success, installed_on FROM identity.flyway_schema_history
 WHERE version IN ('4', '5', '6') ORDER BY installed_rank;
SELECT count(*) AS failed FROM identity.flyway_schema_history WHERE success = false;
SELECT column_name FROM information_schema.columns
 WHERE table_schema = 'identity' AND table_name = 'platform_accounts'
   AND column_name IN ('version', 'dev_ai_access');
SELECT c.conname, pg_get_constraintdef(c.oid) FROM pg_constraint c
  JOIN pg_namespace n ON n.oid = c.connamespace
 WHERE n.nspname = 'identity'
   AND c.conname IN ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
SELECT to_regclass('identity.shared_signup');
```
- 버전마다 "이력 행 success=t" 와 "실제 객체 존재"가 둘 다 맞아야 적용으로 본다. 둘이 어긋나면 중단하고 보고한다.
- Flyway 는 버전마다 따로 커밋한다. 그래서 일부 버전만 적용될 수 있다(예: V4 성공, V5 실패). 실패 뒤에는 반드시 버전별로 다시 조회해 무엇이 적용됐는지 기록한다. 실패했다고 해서 전체가 그대로라고 가정하지 않는다.

## 4. forward-fix 절차 (되돌리기 대신 앞으로 고치기)
- 원칙: 적용된 V4~V6 파일은 지우지 않는다. 코드 revert 만 하면 Flyway validate 가 "적용됐는데 파일 없음"으로 실패해 Core 가 못 뜬다.
- 실패한 버전만 다룬다. 이미 success 인 버전은 건드리지 않는다. §1.1 금지 명령은 쓰지 않는다.
  1. 어떤 버전이 실패(잠금 시간 초과 등): §3.1 로 버전별 상태를 기록한다. PostgreSQL 은 DDL 이 트랜잭션이라 실패한 버전의 변경만 롤백되고 앞 버전은 남는다. 실패 이력 행이 없고(`failed = 0`) 원인이 잠금 대기처럼 일시적이면, 원인 해소 뒤 같은 SHA 로 migrate 를 다시 실행한다(실패 버전부터 이어서 적용). 실패 이력 행이 남아 있으면 재실행하지 않고 §6 으로 넘긴다.
  2. 스키마 자체가 틀림: 새 번호(V7~)로 고치는 migration 을 만들어 PR·검수·적용. 기존 V 파일 수정 금지(checksum 불일치).
  3. 앱만 문제: §4.1 조건을 만족할 때만 앱 이미지를 이전 것으로 되돌리고 스키마는 둔다.

### 4.1 이전 이미지 롤백 선행 조건 (MUST)
- 데이터 상태 호환: 이전 코드는 `status` 값 `ACTIVE`·`INACTIVE` 만 안다(V1 CHECK). 롤백 전에 아래 결과가 0 이어야 한다. 0 이 아니면 롤백하지 않고 forward-fix 한다.
  ```sql
  SELECT count(*) FROM identity.platform_accounts WHERE status IN ('SUSPENDED', 'WITHDRAWN');
  ```
- Flyway 호환: 이전 이미지가 V4~V6 이 적용된 이력에서 기동하는지(`validateOnMigrate`/future migration 처리) 확인한다. 확인 안 되면 롤백하지 않는다(UNKNOWN). 이를 위해 검증 우회 설정을 켜지 않는다(§1.1).
- 새 열(`version`, `dev_ai_access`)과 `shared_signup` 테이블은 이전 코드가 쓰지 않으므로 남겨 둔다.

## 5. DB_APPLIED_SHA_CORE 갱신 절차
- 의미: "이 SHA 까지의 Core migration 이 DEV DB 에 적용됐다." dev-ecs-release 는 이 SHA 이후 `platform-core/identity/src/main/resources/db/migration/` 이 바뀌었으면 Core 배포를 건너뛴다(publish 는 함). 자동 적용은 없고, 파괴적 변경 검사도 없다.
- 단계별 기대값:

| 단계 | migrate 에 쓴 SHA | 기대 버전 집합(success) | 기준점 기대값 |
|---|---|---|---|
| A (V4·V5) | #94 를 dev 에 병합한 커밋 | {1,2,3,4,5} | #94 병합 커밋 SHA(#96 병합 전이어야 함) |
| B (V6) | #96 을 dev 에 병합한 커밋 | {1,2,3,4,5,6} | #96 병합 커밋 SHA |
- #96 이 이미 병합된 뒤에 단계 A 만 적용했다면 기준점을 #96 병합 커밋으로 올리면 안 된다(V6 미적용). 단계 B 까지 끝낸 뒤 올린다.
- 갱신 전 확인(MUST, 모두 통과해야 함):
  1. migrate 에 쓴 정확한 dev 커밋 SHA 를 기록한다(전체 40자).
  2. `identity.flyway_schema_history` 의 success 버전 집합이 위 기대 집합과 정확히 같다.
  3. 실패 행이 0 이다(§3.1 `failed = 0`).
  4. 각 버전의 checksum 이 그 SHA 의 migration 파일 checksum 과 같다(Flyway `info` 출력으로 확인).
  5. 같은 SHA 로 `flyway validate` 가 성공한다.
- 그다음 Owner(또는 위임된 운영 세션)가 저장소 변수 `DB_APPLIED_SHA_CORE` 를 그 SHA 로 바꾼다. 저장소 설정 변경이므로 운영 세션만 한다(RPL-400). 마지막으로 `dev-ecs-release` 를 다시 돌려 Core 배포가 건너뛰지 않고 진행되는지 확인한다.
- 기준점을 확인 전에 먼저 올리면 미적용 스키마로 배포된다.

## 6. 사고 복구 (이 런북 범위 밖)
- 다음은 이 런북으로 하지 않는다: 실패 이력 행 정리, `flyway_schema_history` 수정, 열·제약·테이블 삭제, 스냅샷 복원.
- 이런 조치가 필요하면 작업을 멈추고 Owner 에게 보고한다. 별도 사고 복구 계획(대상 버전, 실행자, 데이터 손실 범위, §0 스냅샷 사용 여부)을 쓰고 Owner 승인을 받은 뒤에만 실행한다.

## UNKNOWN
- DEV PG 버전, `platform_accounts` 행 수, 현재 `DB_APPLIED_SHA_CORE` 값, 실제 Flyway 실행 주체·방법.
- 그 밖: 이전 이미지의 Flyway validate 동작, 스냅샷 복원 소요 시간.
