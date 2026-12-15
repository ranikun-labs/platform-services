# platform-services Core DB V4~V6 적용·복구 계획 (초안, 미적용)

- 대상: identity 모듈 Flyway, DEV Aurora PostgreSQL. PROD 아님.
- 상태: 초안. 실제 적용은 Owner Gate. 이 문서로 적용하지 않는다. V4·V5 는 #94, V6 은 #96 이 병합되기 전에는 dev 에 없다.
- 근거 코드: platform-services `claude/rpl-464-signup-disconnect-core`(a6d5740)의 `platform-core/identity/src/main/resources/db/migration/V4~V6`, dev `.github/workflows/dev-ecs-release.yml:136-140`.

## 0. 필수 선행 조건: 백업·복구 지점 (MUST)
이 절을 통과하기 전에는 migrate 하지 않는다.
1. 적용 직전 수동 스냅샷(Aurora 클러스터 스냅샷)을 만들고, 스냅샷 ID 와 생성 시각을 작업 기록에 남긴다. 자동 백업만 믿지 않는다.
2. 스냅샷 상태가 `available` 인지 확인한다.
3. 복원 가능 여부를 검증한다: 같은 스냅샷을 임시 클러스터로 복원하거나(권장), 최소한 Point-in-Time 복원 가능 시간 범위(`LatestRestorableTime`)가 적용 시각 직전을 포함하는지 확인한다. 임시 클러스터를 썼다면 `flyway_schema_history` 와 `platform_accounts` 행 수가 원본과 같은지 보고 삭제한다.
4. 1~3 중 하나라도 확인하지 못하면 중단하고 Owner 에게 보고한다.

## 1. 적용 순서
1. #94 병합(V4 `account_status_lifecycle`, V5 `dev_ai_access_eligibility`).
2. #96 병합(V6 `shared_signup`). V6 은 V4·V5 뒤 번호라 Flyway 가 순서대로 적용한다.
3. 적용 방식: Core 기동 시 Flyway 자동 적용이 아니라, 승인된 실행자가 dev 병합 SHA 로 Flyway migrate 를 실행한다(현재 CD 는 적용하지 않고 "미적용이면 배포 건너뜀" 게이트만 있음, §5).
4. 적용 뒤 `DB_APPLIED_SHA_CORE` 갱신 → 그 다음 Core 배포.
- 추천: 두 단계로 나눈다. 단계 A = V4·V5(#94 병합 SHA, `-target=5`), 단계 B = V6(#96 병합 SHA). 단계마다 §3.1 상태 재조회와 §5 기준점 갱신을 따로 한다.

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
- 큰 테이블 대비 대안(이번 범위 아님): CHECK 를 `NOT VALID` 로 추가하고 별도 `VALIDATE CONSTRAINT`(SHARE UPDATE EXCLUSIVE, 읽기·쓰기 허용)로 나누는 것. 이미 검수된 migration 을 바꾸는 일이라 PROD 전에 판단.

## 3. 사전 점검 SQL (읽기 전용)
```sql
-- 버전: 11 이상이어야 V4 ADD COLUMN DEFAULT 가 재작성 없이 끝난다
SHOW server_version;
-- 적용 이력: 단계 A 전에는 V1~V3 만, 단계 B 전에는 V1~V5 만 success 여야 한다
SELECT version, description, success, installed_on FROM flyway_schema_history ORDER BY installed_rank;
-- 크기: 잠금 시간 추정
SELECT count(*) FROM platform_accounts;
SELECT pg_size_pretty(pg_total_relation_size('platform_accounts'));
-- V4 CHECK 위반 행이 없어야 한다(있으면 migrate 실패)
SELECT status, count(*) FROM platform_accounts GROUP BY status;
-- 이름 충돌이 없어야 한다
SELECT column_name FROM information_schema.columns
 WHERE table_name = 'platform_accounts' AND column_name IN ('version', 'dev_ai_access');
SELECT conname FROM pg_constraint WHERE conname IN
 ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
SELECT to_regclass('shared_signup'), to_regproc('shared_signup_guard_update');
-- 긴 트랜잭션: 잠금 대기 원인. query 원문은 출력하지 않는다(개인정보·비밀값이 섞일 수 있음)
SELECT pid, state, wait_event_type, now() - xact_start AS age
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;
```
- 실행 세션 설정: `SET lock_timeout = '3s'; SET statement_timeout = '60s';` (Flyway 는 `-initSql` 또는 연결 파라미터로 전달).
- 기대값(단계 A 전): `platform_accounts_status_check` 는 있어야 함(V4 가 DROP 함), `dev_ai_access_check`·`shared_signup` 은 없어야 함.

### 3.1 버전별 적용 상태 재조회 (MUST, migrate 직후와 실패 직후 매번)
```sql
SELECT version, success, installed_on FROM flyway_schema_history
 WHERE version IN ('4', '5', '6') ORDER BY installed_rank;
SELECT column_name FROM information_schema.columns
 WHERE table_name = 'platform_accounts' AND column_name IN ('version', 'dev_ai_access');
SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint
 WHERE conname IN ('platform_accounts_status_check', 'platform_accounts_dev_ai_access_check');
SELECT to_regclass('shared_signup');
```
- 버전마다 "이력 행 success=t" 와 "실제 객체 존재"가 둘 다 맞아야 적용으로 본다. 둘이 어긋나면 중단하고 보고한다.
- Flyway 는 버전마다 따로 커밋한다. 그래서 일부 버전만 적용될 수 있다(예: V4 성공, V5 실패). 실패 뒤 "아무것도 바뀌지 않았다"고 가정하지 않는다.

## 4. forward-fix 절차 (되돌리기 대신 앞으로 고치기)
- 원칙: 코드 revert 만 하면 Flyway validate 가 "적용됐는데 파일 없음"으로 실패해 Core 가 못 뜬다. 그래서 적용된 V4~V6 파일은 지우지 않는다.
- 실패한 버전만 다룬다. 이미 success 인 버전은 건드리지 않는다.
  1. migrate 도중 어떤 버전이 실패(잠금 시간 초과 등): §3.1 로 버전별 상태를 다시 본다. PostgreSQL 은 DDL 이 트랜잭션이라 실패한 그 버전의 변경만 롤백된다. 앞 버전은 적용된 채로 남는다. 실패 버전에 `success=f` 이력 행이 남았으면 `flyway repair` 로 그 실패 행만 정리하고(성공 행은 남음), 원인 해소 뒤 다시 migrate 하면 실패 버전부터 이어서 적용된다.
  2. 적용은 됐지만 앱 문제: 새 열·테이블은 추가형이라 기존 코드(dev 이전 SHA)가 무시한다. 앱만 이전 이미지로 되돌리고 스키마는 둔다. 이전 코드도 같은 Flyway 위치를 보면 validate 에 V4~V6 파일이 없어 실패하므로, 되돌릴 이미지에서 `validateOnMigrate`/`ignoreMigrationPatterns=*:future` 가 허용되는지 먼저 확인(UNKNOWN).
  3. 스키마 자체가 틀림: 새 번호(V7~)로 고치는 migration 을 만들어 PR·검수·적용. 기존 V 파일 수정 금지(checksum 불일치).
- 이 절에는 파괴적 SQL 이 없다. 열·제약·테이블 삭제와 `flyway_schema_history` 행 삭제는 §6 별도 절차로만 한다.

## 5. DB_APPLIED_SHA_CORE 갱신 절차
- 의미: "이 SHA 까지의 Core migration 이 DEV DB 에 적용됐다." dev-ecs-release 는 이 SHA 이후 `platform-core/identity/src/main/resources/db/migration/` 이 바뀌었으면 Core 배포를 건너뛴다(publish 는 함). 자동 적용은 없고, 파괴적 변경 검사도 없다.
- 단계별 기대값:

| 단계 | migrate 에 쓴 SHA | 적용 뒤 이력 | 기준점 기대값 |
|---|---|---|---|
| A (V4·V5) | #94 를 dev 에 병합한 커밋 | V4·V5 success | #94 병합 커밋 SHA(#96 병합 전이어야 함) |
| B (V6) | #96 을 dev 에 병합한 커밋 | V4·V5·V6 success | #96 병합 커밋 SHA |
- #96 이 이미 병합된 뒤에 단계 A 만 적용했다면 기준점을 #96 병합 커밋으로 올리면 안 된다(V6 미적용). 이때는 단계 B 까지 끝낸 뒤 올린다.
- 순서:
  1. migrate 에 쓴 정확한 dev 커밋 SHA 를 기록한다(전체 40자).
  2. §3.1 로 해당 단계 버전이 모두 success 이고 객체가 있는지 확인한다.
  3. Owner(또는 위임된 운영 세션)가 저장소 변수 `DB_APPLIED_SHA_CORE` 를 그 SHA 로 바꾼다. 저장소 설정 변경이므로 운영 세션만 한다(RPL-400).
  4. `dev-ecs-release` 를 다시 돌려 Core 배포가 건너뛰지 않고 진행되는지 확인한다.
- 주의: 기준점을 적용 전에 먼저 올리면 미적용 스키마로 배포된다. 반드시 2 → 3 순서.

## 6. 파괴적 복구 절차 (Owner 승인 필수, 별도 실행)
- 쓰는 경우: forward-fix 로 해결할 수 없고 스키마를 이전 상태로 되돌려야 할 때만. 데이터 손실이 있다.
- 선행: Owner 의 명시 승인(대상 버전, 실행자, 시각). §0 스냅샷이 유효한지 다시 확인.
- 우선 검토: §0 스냅샷으로 복원하는 것이 역방향 SQL 보다 안전한지 먼저 판단한다(적용 뒤 쓰인 데이터가 없으면 복원 추천).
- 역방향 SQL(대상 버전만, 역순): V6 → `DROP TRIGGER shared_signup_guard_update_trigger`, `DROP FUNCTION shared_signup_guard_update`, `DROP TABLE shared_signup`. V5 → 제약 `platform_accounts_dev_ai_access_check` 와 열 `dev_ai_access` 삭제. V4 → 바뀐 status CHECK 를 V3 이전 정의로 복구, 열 `version` 삭제.
- 그다음 해당 버전의 `flyway_schema_history` 행만 삭제하고 §3.1 로 확인한다.
- 기준점(`DB_APPLIED_SHA_CORE`)을 되돌린 상태에 맞는 SHA 로 다시 맞춘다.

## UNKNOWN
- DEV PG 버전, `platform_accounts` 행 수, 현재 `DB_APPLIED_SHA_CORE` 값, 실제 Flyway 실행 주체·방법.
- 그 밖: 이전 이미지의 validate 설정, 스냅샷 복원 소요 시간.
