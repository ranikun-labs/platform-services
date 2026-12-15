# platform-services Core DB V4~V6 적용·복구 계획 (초안, 미적용)

- 대상: identity 모듈 Flyway, DEV Aurora PostgreSQL. PROD 아님.
- 상태: 초안. 실제 적용은 Owner Gate. 이 문서로 적용하지 않는다. V4·V5 는 #94, V6 은 #96 이 병합되기 전에는 dev 에 없다.
- 근거 코드: platform-services `claude/rpl-464-signup-disconnect-core`(a6d5740)의 `platform-core/identity/src/main/resources/db/migration/V4~V6`, dev `.github/workflows/dev-ecs-release.yml:136-140`.

## 1. 적용 순서
1. #94 병합(V4 `account_status_lifecycle`, V5 `dev_ai_access_eligibility`).
2. #96 병합(V6 `shared_signup`). V6 은 V4·V5 뒤 번호라 Flyway 가 순서대로 적용한다.
3. 적용 방식: Core 기동 시 Flyway 자동 적용이 아니라, 승인된 실행자가 dev 병합 SHA 로 Flyway migrate 1회 실행(현재 CD 는 적용하지 않고 "미적용이면 배포 건너뜀" 게이트만 있음, §5).
4. 적용 뒤 `DB_APPLIED_SHA_CORE` 갱신 → 그 다음 Core 배포.
- 셋을 한 번에 적용해도 되지만, 문제 지점을 좁히려면 V4·V5(#94 SHA)와 V6(#96 SHA)을 두 번에 나눠 적용하고 각각 기준점을 갱신하는 것을 추천한다.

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
-- 적용 이력: V1~V3 만 success 여야 한다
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
-- 긴 트랜잭션: 잠금 대기 원인
SELECT pid, state, now() - xact_start AS age, left(query, 80)
  FROM pg_stat_activity WHERE xact_start IS NOT NULL ORDER BY age DESC LIMIT 10;
```
- 실행 세션 설정: `SET lock_timeout = '3s'; SET statement_timeout = '60s';` (Flyway 는 `-initSql` 또는 연결 파라미터로 전달). 시간 초과면 아무것도 바뀌지 않고 실패하므로 재시도 가능.
- 기대값: `platform_accounts_status_check` 는 있어야 함(V4 가 DROP 함), `dev_ai_access_check`·`shared_signup` 은 없어야 함.

## 4. forward-fix 절차 (되돌리기 대신 앞으로 고치기)
- 원칙: 코드 revert 만 하면 Flyway validate 가 "적용됐는데 파일 없음"으로 실패해 Core 가 못 뜬다. 그래서 적용된 V4~V6 파일은 지우지 않는다.
- 실패 유형별:
  1. migrate 도중 실패(잠금 시간 초과 등): PostgreSQL 은 DDL 이 트랜잭션이라 해당 버전은 롤백되고 `flyway_schema_history` 에 실패 행이 남을 수 있다. `flyway repair` 로 실패 행만 지우고 원인 해소 뒤 다시 migrate.
  2. 적용은 됐지만 앱 문제: 새 열·테이블은 추가형이라 기존 코드(dev 이전 SHA)가 무시한다. 앱만 이전 이미지로 되돌리고 스키마는 둔다. 이전 코드도 같은 Flyway 위치를 보면 validate 에 V4~V6 파일이 없어 실패하므로, 되돌릴 이미지에서 `validateOnMigrate`/`ignoreMigrationPatterns=*:future` 가 허용되는지 먼저 확인(UNKNOWN).
  3. 스키마 자체가 틀림: 새 번호(V7~)로 고치는 migration 을 만들어 PR·검수·적용. 기존 V 파일 수정 금지(checksum 불일치).
- 완전 제거가 필요하면(마지막 수단, Owner 승인): 역방향 SQL(`DROP TRIGGER/FUNCTION/TABLE shared_signup...`, `DROP CONSTRAINT`, `DROP COLUMN`, V4 CHECK 를 이전 값으로 복구) + `flyway_schema_history` 해당 행 삭제. 데이터 손실이 있으므로 DEV 에서도 승인 필요.

## 5. DB_APPLIED_SHA_CORE 갱신 절차
- 의미: "이 SHA 까지의 Core migration 이 DEV DB 에 적용됐다." dev-ecs-release 는 이 SHA 이후 `platform-core/identity/src/main/resources/db/migration/` 이 바뀌었으면 Core 배포를 건너뛴다(publish 는 함). 자동 적용은 없고, 파괴적 변경 검사도 없다.
- 순서:
  1. migrate 에 쓴 정확한 dev 커밋 SHA 를 기록한다(병합 커밋, 전체 40자).
  2. 적용 확인: `SELECT version, success FROM flyway_schema_history WHERE version IN ('4','5','6');` 모두 `t`.
  3. Owner(또는 위임된 운영 세션)가 저장소 변수 `DB_APPLIED_SHA_CORE` 를 그 SHA 로 바꾼다. 저장소 설정 변경이므로 운영 세션만 한다(RPL-400).
  4. `dev-ecs-release` 를 다시 돌려 Core 배포가 건너뛰지 않고 진행되는지 확인한다.
- 주의: 기준점을 적용 전에 먼저 올리면 미적용 스키마로 배포된다. 반드시 2 → 3 순서.

## UNKNOWN
- DEV PG 버전, `platform_accounts` 행 수, 현재 `DB_APPLIED_SHA_CORE` 값, 실제 Flyway 실행 주체·방법, 이전 이미지의 validate 설정.
