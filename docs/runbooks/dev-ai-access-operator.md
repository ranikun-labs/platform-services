# Dev AI 이용 자격 운영자 Runbook (O-18, DEC-136)

상태: 부여 CLI 구현(RPL-447, PR #100). 실행 주체 허용 역할과 DEV 대상 값은 SSM Parameter Store의 고정 경로 7개에서 읽는다. 경로는 CLI 코드에 고정되어 있고 환경 변수로 바꿀 수 없다. 값을 읽지 못하거나 없거나 비어 있으면 모든 실행을 거부한다. 값의 소유와 쓰기는 운영 세션의 Terraform이 맡는다. 운영자 인가 계약은 아직 미결이다(아래 "미결"). 회수 CLI(`revoke`)는 §3-1에 있다.
정본: `harness-foundation-docs` `docs/contracts/backend-service-foundation/platform-v2-auth-contract.md` §3.10, §3.6.

## 1. 범위

- 운영자 HTTP API는 만들지 않는다. 이 runbook은 승인된 절차로 Core 메서드를 호출할 때의 순서와 확인 항목만 정한다.
- Open Beta(RPL-446, 2026-12-22 Owner 결정): 새 Dev AI 계정은 이메일 인증 완료 또는 Google 신규 가입 때 자격을 자동으로 받는다. 운영자 부여는 필요 없다.
  - 값이 이미 있거나(`REVOKED` 등) 미완료 회수 표식이 열려 있으면 이메일 인증만 완료되고 자격은 생기지 않는다.
  - 운영자 부여가 필요한 경우는 두 가지다: Open Beta 이전에 인증을 마쳐 값이 없는 계정, 회수 뒤 재부여할 계정. 이전 계정은 자동으로 소급하지 않으므로 §2-2로 계정마다 부여한다.
  - Carelog·Finance 가입 계정에는 자격이 자동으로 생기지 않는다.
- 부여 대상 메서드: `DevAiAccessService.grant(accountId)`. 운영자 CLI `grant --account-id`로만 호출한다.
- 운영자 회수는 `revoke` 명령(§3-1)으로 실행한다. 서버 쪽 쓰기는 `AccountStatusCommandService.revokeDevAiByOperator` 한 곳이다.
- 운영자 호출은 모두 감사 기록(`identity.dev-ai-audit` 로거, §4)을 남긴다.
- 기능은 기본 OFF다. 판정은 사본의 `devAiAccess`가 정확히 `GRANTED`일 때만 허용한다.

## 2. 부여 (grant)

1. 대상 계정이 Aurora `ACTIVE`인지 확인한다. 계정 차단 상태에서는 부여가 거부된다.
2. `grant(accountId)`를 1회 호출한다. 자동 재시도하지 않는다.
3. 결과별 조치:

| 결과 (감사 기록의 outcome) | 의미 | 조치 |
|---|---|---|
| `COMPLETED` | Aurora와 사본이 모두 `GRANTED` | 없음 |
| `REFUSED` | 전제 불충족(Aurora 비활성, 사본 행 없음, 미완료 회수) | 원인을 확인한다. 미완료 회수면 §3로 회수를 먼저 종결한다. 부여를 반복 호출하지 않는다 |
| `REFUSED_MIRROR_ONLY_GRANTED` | 사본만 `GRANTED`이고 Aurora는 아님(상태 불일치). 쓰기 0건 | 부여를 재실행하지 않는다. 같은 계정의 사본·Aurora 상태를 대조하고 재조정 결과를 확인한 뒤 Owner에게 보고한다 |
| `ALERT_MIRROR_NOT_GRANTED` | Aurora는 `GRANTED`, 사본 쓰기 조건 실패 | 경보로 기록한다. 같은 `grant`를 1회 재실행하거나 재조정을 기다린다. 두 번 이상 실패하면 중단하고 보고한다 |

부여 전 확인: 같은 계정에 미해결 회수 경보가 있으면 부여를 쓰지 않는다. 회수 API를 다시 실행해 종결한다(DEC-127).

### 2-1. CLI 실행 전제 (`dev-ai-grant-cli`)

부여는 운영자 CLI `grant --account-id <UUID>`로만 실행한다. 값은 이 문서에 적지 않는다. 설정은 실행 세션에 주입한다.

- 실행 전 확인: 실행 세션의 셸 히스토리를 끄고, accountId를 공유 채널에 붙이지 않는다.
- 필수 설정 변수(이름만 기록):
  - `PLATFORM_ENVIRONMENT`: 정확히 `dev`. 다른 값·미설정은 모두 거부한다.
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED`: 정확히 `true`. 아니면 거부한다.
  - `PLATFORM_IDENTITY_STORE`(선택): 미설정 또는 `jpa`면 Aurora 경로, `dynamodb`면 §2-2 경로다.
  - 실행 주체 허용 역할과 DEV 대상(AWS 계정 ID, Aurora 호스트·DB, DynamoDB 리전·테이블)은 환경 변수가 아니라 SSM Parameter Store에서 읽는다. 경로는 `/dev/platform/devai-grant/` 아래 7개이며 CLI 코드(`TrustedDevTarget`)에 고정되어 있다. 모두 `String`이고 복호화 없이 읽는다. 읽기 실패·누락·빈 값은 `DENIED_CONFIG`(종료 코드 3)로 거부하며, STS 호출과 부여는 하지 않는다.
  - SSM 리전은 `ap-northeast-2`로 코드에 고정한다. 엔드포인트나 리전을 재지정하는 환경 변수(`AWS_ENDPOINT_URL*`, `AWS_REGION`, `AWS_DEFAULT_REGION`)와 시스템 프로퍼티(`aws.*endpoint*`, `aws.region`)가 있으면 SSM 클라이언트를 만들기 전에 거부한다. 셸에 `AWS_REGION`이 설정된 운영자는 실행 전에 그 값을 해제해야 한다.
  - 아래 설정 값(Aurora URL, DynamoDB 리전·테이블)은 SSM에서 읽은 DEV 대상과 같아야 한다. 다르면 연결 전에 거부한다(종료 코드 3).
  - 실행 주체 대조 규칙: SSM `operator-role-arn`(IAM role ARN, path는 무시하고 RoleName만 본다)과 caller의 STS assumed-role 세션 ARN은 partition·계정·RoleName이 모두 같을 때만 허용한다. 세션 이름에 `/`는 들어갈 수 없다.
  - `PLATFORM_IDENTITY_REDIS_HOST`, `PLATFORM_IDENTITY_REDIS_PORT`, `PLATFORM_IDENTITY_REDIS_KEY_PREFIX`
  - `PLATFORM_IDENTITY_REDIS_USERNAME`, `PLATFORM_IDENTITY_REDIS_PASSWORD`: ACL을 쓰는 환경에서만. 값은 비밀 저장소에서 주입하고 기록하지 않는다.
  - `PLATFORM_IDENTITY_REDIS_CLUSTER_NODES`: 클러스터 구성일 때만.
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_REGION`, `PLATFORM_IDENTITY_ACCOUNT_STATUS_ACCOUNT_STATUS_TABLE`, `PLATFORM_IDENTITY_ACCOUNT_STATUS_HANDOFF_TABLE`, `PLATFORM_IDENTITY_ACCOUNT_STATUS_CLOCK_SKEW_SECONDS`: 기동 검증에 필요한 사본(DynamoDB) 설정이다. 키 이름은 `IdentityAccountStatusProperties`의 `platform.identity.account-status.*`에서 Spring 관계형 바인딩으로 바뀐 것이다. 실제 기동 시 필요 여부는 UNKNOWN(시험 미실행).
  - Aurora 접속 설정(`platform.identity.datasource.url`, `username`, `password`에 대응하는 환경 변수): 이름은 Spring 관계형 바인딩 규칙을 따른다. 운영 세션 기준 실제 목록은 UNKNOWN이다.
    - 비밀번호 전달 방식: 비밀번호는 기존 Secrets Manager의 지정 secret 하나에서 읽는다. secret 이름은 Infra가 정한 이름 규칙(DEV 전용)을 따르며 실제 이름은 이 문서에 적지 않는다.
    - CLI 전용 역할은 그 secret에 대한 `GetSecretValue` 권한만 가진다.
    - 절차 예시(서브셸 안에서):
      - `set +o history`로 셸 이력을 끈다.
      - 비밀번호는 `export`하지 않는 지역 변수에 담는다.
      - 그 변수를 `VAR=... java -jar ...`처럼 CLI 프로세스에만 넘긴다.
      - 실행이 끝나면 `unset`한다.
    - 금지: 비밀번호를 명령행 인자로 넘기지 않는다. 로그, 임시 파일, Git에도 남기지 않는다.
    - 금지: DB 관리자 계정과 PROD secret은 쓰지 않는다.
    - 범위 밖: IAM DB 인증 전환은 이번 범위가 아니다.
- 사본 접속: 실행 주체 역할이 사본 테이블에 쓸 권한을 가져야 한다. 권한은 이 문서 밖에서 정한다(§6).
- 종료 코드: `0`은 `COMPLETED` 또는 `NO_OP`일 때만이다. `1`은 `REFUSED`·`REFUSED_MIRROR_ONLY_GRANTED`·`ALERT_*`·실행 예외다. `2`는 인자 오류, `3`은 거부(주체·계정·설정·환경·기능 OFF·대상 불일치, 감사 결과 `DENIED_*`)다. `1` 이상이면 GRANTED로 보고하지 않는다.

### 2-2. DynamoDB 모드 실행 (`PLATFORM_IDENTITY_STORE=dynamodb`)

서비스의 `platform.identity.store=dynamodb`와 같은 저장소 설정이다. DynamoDB 계정 항목이 원장이 되고 Aurora에는 접속하지 않는다.
Aurora 행이 없는 Dev AI 이메일 가입 계정은 이 모드로만 부여할 수 있다(RPL-446 후속). 신규 시스템이나 테이블은 없다.

- 모드 선택: `PLATFORM_IDENTITY_STORE`가 미설정이면 기존 Aurora 경로(`jpa`)다. `dynamodb`일 때만 이 모드다. 다른 값(대소문자 포함)은 `DENIED_CONFIG`(종료 코드 3)로 거부하고 SSM을 읽지 않는다.
- 필수 환경 변수(이름만 기록, 값은 실행 세션에 주입):
  - `PLATFORM_ENVIRONMENT`: `dev`
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED`: `true`
  - `PLATFORM_IDENTITY_STORE`: `dynamodb`
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_REGION`: SSM `region`과 같은 값
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_ACCOUNT_STATUS_TABLE`: SSM `account-status-table`과 같은 값
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_HANDOFF_TABLE`: SSM `handoff-table`과 같은 값
  - `PLATFORM_IDENTITY_ACCOUNT_STATUS_CLOCK_SKEW_SECONDS`: 서비스와 같은 O-2 값(미설정 시 기본 10, 허용 10~30; 범위 밖이면 기동 실패)
  - `PLATFORM_IDENTITY_DEV_AI_AUTH_IDENTITY_TABLE`: SSM `identity-table`과 같은 값
- SSM 경로(`/dev/platform/devai-grant/` 아래 6개, 모두 String, 복호화 없이 읽음): `aws-account-id`, `operator-role-arn`, `region`, `account-status-table`, `handoff-table`, `identity-table`. 이 모드는 `aurora-host`, `aurora-database`를 읽지 않는다. 새로 필요한 경로는 `identity-table` 하나다.
  - 기존 JPA 모드 경로 7개는 그대로 둔다. 같은 SSM 경로 계층을 쓴다.
- 실행 명령(운영 세션, 값은 주입): `<dev-ai-grant-cli 실행 파일> grant --account-id <UUID>`. 종료 코드 0은 `COMPLETED` 또는 `NO_OP`(이미 부여됨)다.
  - 실행 파일 이름은 이 저장소 빌드 산출물 이름을 확인해야 한다(UNKNOWN). 인자 형식은 기존과 같다.
- 실행 조건 확인(서버 쪽 조건식 기준): 계정 항목 `accountStatus`=ACTIVE, `version`이 읽은 값과 같아야 한다. 값이 없거나 `REVOKED`일 때만 쓴다. 회수 미완료 표식(`REVOKE_PENDING#`)이 열려 있으면 쓰지 않는다. 이 경우 종료 코드 1로 끝나고 재실행 전에 회수를 먼저 종결한다.
- 감사: 부여 Transact 안에서 identity 테이블에 `action=DEV_AI_GRANT` 항목이 함께 쓰인다. 부여가 쓰이지 않았으면 감사 항목도 없다.
- 실패 처리: 버전 경합이나 조건 실패는 쓰지 않은 것이다. 같은 명령을 1회 재실행해도 된다. 두 번 이상 실패하면 중단하고 보고한다.

필요 IAM 권한(운영자 역할, 리소스는 DEV 테이블·파라미터 ARN으로 한정):
- `ssm:GetParameter`: 위 SSM 경로 6개(복호화 불필요이므로 KMS 권한은 없음)
- `dynamodb:GetItem`: account-status 테이블, identity 테이블(회수 표식 확인과 원장 읽기는 강한 일관 읽기)
- `dynamodb:TransactWriteItems`(그 안의 `UpdateItem` on account-status, `ConditionCheckItem`과 `PutItem` on identity)
- `sts:GetCallerIdentity`: 권한 정책 불필요(호출자 확인용)

### 2-3. 이메일로 계정 찾기 (`find-account`, 읽기 전용, RPL-537)

부여 전에 accountId를 알아내는 용도다. 이메일 원문은 저장되지 않으므로 서비스와 같은 HMAC 색인 키로 계산해 찾는다. 쓰기는 없다.

- 실행: `<dev-ai-grant-cli 실행 파일> find-account --email <이메일>`. 실행 세션의 셸 이력을 끈 뒤 실행한다(`set +o history`). 이메일은 명령행 인자로 넘어가므로 공유 채널에 붙이지 않는다.
- 출력: `accountId`, `accountStatus`(ACTIVE 등, 상태 행이 없으면 `none`), `devAiGranted`(GRANTED 여부), `emailVerified`(이메일 인증 여부). 이메일·HMAC 키·토큰은 출력하지 않는다.
- 종료 코드: 0 찾음, 1 조회 실패, 2 인자 오류, 3 거부(주체·계정·환경·설정), 4 없음.
- 추가 설정(이름만 기록, 값은 실행 세션에 주입): `PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYSECRETID`(이메일 HMAC 키 Secret ID 또는 ARN, 값 아님), `PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYID`(색인 키 id). 둘 중 하나라도 없으면 거부(3). 값을 SSM 고정 경로에 넣는 것은 운영 세션 Terraform 소관이며 아직 없다(UNKNOWN, 미결).
- 필요 IAM(운영자 역할, 추가 권한): `secretsmanager:GetSecretValue`를 이메일 HMAC 키 Secret ARN 하나로 한정. 기존 `dynamodb:GetItem`(identity 테이블, account-status 테이블)으로 충분하다. 쓰기 권한은 추가하지 않는다. 이 권한 부여는 운영 세션에서 한다(이 저장소는 IAM을 바꾸지 않는다).
- 감사: 찾았을 때만 `LOOKUP` 감사 줄을 남긴다(accountRef 해시만, 이메일 없음). 찾지 못한 경우는 감사하지 않는다.
- 제한: 이 명령은 DynamoDB 모드(`PLATFORM_IDENTITY_STORE=dynamodb` 환경의 계정)만 본다. 실제 DEV 실행과 IAM 부여는 NOT_RUN이다.

## 3. 회수 (revoke)

1. 회수는 §3-1의 `revoke` 명령으로 실행한다. 확인 모드(기본)로 대상과 현재 상태를 먼저 본다.
2. 실제 쓰기는 `--execute`를 붙였을 때만 한다. 확인 모드 결과가 맞을 때만 실행한다.
3. `--execute` 실행의 종료 코드 0(`REVOKED`)과 5(이미 회수됨)만 회수가 기록된 상태를 뜻한다. 그 밖은 회수 완료로 보고하지 않는다.
   - 6은 아무것도 기록하지 않았다는 뜻이다. 지금은 자격이 없지만 회수된 것은 아니다.
   - 이메일 인증 전이라 값이 없는 Dev AI 계정도 회수할 수 있다. 회수가 기록되면 이후 인증해도 자격이 생기지 않는다.
4. 실패(1)나 경합(7)은 같은 명령을 다시 실행해 종결한다. 재실행은 멱등이다.
5. 회수 중에는 다른 자격 전이를 시작하지 않는다.

### 3-1. 운영자 회수 CLI (`revoke`, RPL-611)

운영자가 승인된 절차로 계정의 Dev AI 자격(GRANTED)을 회수하거나, 아직 값이 없는 Dev AI 가입 계정에 회수를 미리 기록하는 CLI 경로다. 서버의 `AccountStatusCommandService.revokeDevAiByOperator`만 호출한다.

- 확인 모드(기본): `<dev-ai-grant-cli 실행 파일> revoke --account-id <UUID> --reason <사유>`. 계정 ID, `accountStatus`, `devAiGranted`를 출력한다. 아무것도 쓰지 않는다.
- 실행: 같은 명령 끝에 `--execute`를 붙인다. 이때만 DynamoDB에 쓴다. 확인 모드 출력을 보고 대상이 맞는지 확인한 뒤 실행한다.
- 실행 전 권한: 아래 권한을 갖춘 뒤에만 `--execute`를 쓴다. 권한이 없으면 `--execute`를 쓰지 않는다.
  - account-status 테이블: `dynamodb:GetItem`, `dynamodb:UpdateItem`, `dynamodb:ConditionCheckItem`
  - identity 테이블: `dynamodb:PutItem`, `dynamodb:ConditionCheckItem`, `dynamodb:UpdateItem`
  - 두 테이블 쓰기는 한 트랜잭션(`dynamodb:TransactWriteItems`)으로 묶인다. 권한 경계는 운영 세션 IAM 소관이며 이 저장소는 IAM을 바꾸지 않는다.
- 셸 이력: §2-1과 같이 실행 세션의 셸 이력을 끈 뒤 실행한다(`set +o history`).
- 실행 전제: §2-2와 같은 DynamoDB 모드 환경 변수와 SSM 고정 경로, 운영자 역할, `PLATFORM_ENVIRONMENT=dev`, `PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED=true`.
- 사유: 1~200자. `@`, 줄·문단 구분 문자, 글자 방향 제어 문자는 쓸 수 없다(종료 코드 2). 사유는 출력하지 않으며 감사 기록에만 남는다.
- 종료 코드(실행):
  - 0 회수됨(GRANTED였거나, 값이 없던 Dev AI 가입 계정)
  - 1 실패(저장소 장애, 같은 명령 재실행 가능)
  - 2 입력 오류
  - 3 거부(주체·계정·환경·설정·대상 불일치)
  - 4 대상 없음
  - 5 이미 회수됨
  - 6 회수를 기록하지 않음(Dev AI 가입 기록이 없는 다른 제품 계정, 또는 자격 값이 알 수 없는 값)
  - 7 경합으로 실패(쓰기 미성립, 재실행 안전)
- 종료 코드(확인 모드, 쓰지 않음): 0 회수 대상(GRANTED), 3 거부, 4 대상 없음, 5 이미 회수됨, 6 부여 기록 없음, 1 상태 확인 실패. 확인 모드의 6은 회수할 수 없다는 뜻이 아니다. 값이 없는 Dev AI 가입 계정은 `--execute`로 회수를 기록할 수 있다(실행 결과 0).
- 멱등: 이미 회수된 계정은 5로 끝나고 감사 기록을 늘리지 않는다. 이때 이전 회수가 남긴 미완료 회수 표식이 있으면 함께 닫는다.
- 표식 종결 실패: 회수는 성립했는데 미완료 표식 종결만 실패하면 새 표식을 만들지 않는다. 기존 표식은 열린 채 남고 경보가 기록된다. 같은 명령을 다시 실행하면 닫힌다.
- 감사: 실제 회수가 성립하면 identity 테이블에 `action=DEV_AI_REVOKE` 항목이 같은 쓰기에서 남는다. 항목에는 검증된 실행 주체 ARN과 사유가 들어간다. 계정은 UUID로만 식별하고 이메일은 넣지 않는다. 확인 모드, 이미 회수됨, 대상 없음, 기록하지 않음(6)은 감사 항목을 남기지 않는다.
- 실행 결과 줄: `--execute` 실행 결과는 `dev_ai_audit` 형식 한 줄로도 남는다(`operation=REVOKE`, outcome은 `COMPLETED`·`NO_OP`·`NOT_GRANTED`·`NOT_FOUND`·`CONFLICT`·`FAILED`). 사유와 이메일은 들어가지 않는다. 대상 불일치와 권한 거부는 `DENIED_*` 줄로 남는다.
- 되돌리기(재부여): 회수된 계정은 §2 `grant --account-id <UUID>`를 다시 실행해 부여한다. 재부여는 계정이 ACTIVE이고 REVOKED일 때만 쓴다. 미완료 회수 표식이 열려 있으면 거부(종료 코드 1)되므로, 회수 명령을 한 번 더 실행해 표식을 닫은 뒤 재부여한다.
- 재부여 직후 주의: 회수는 `mcpRevokedAfter`를 현재 시각 + O-2 이상으로 올린다. 그래서 재부여 직후 로그인이 시계 오차(O-2)만큼 거부될 수 있다. 잠시 뒤 다시 시도하거나 거부 원인을 확인한다.
- 회수가 바꾸는 것: 계정 항목의 `devAiAccess`를 REVOKED로 바꾸고 `mcpRevokedAfter` 마커를 현재 시각 + O-2 이상으로 올린다. 마커 값은 줄어들지 않는다. `accountStatus`와 `revokedAfter`는 바꾸지 않는다.
- 토큰: 이미 발급된 access 토큰은 최대 30분 유효하지만, 동의와 MCP 호출은 매번 자격을 다시 확인해 거부한다. refresh 토큰 family는 회수 명령이 닫지 않는다. 다음 갱신 때 거부된다.

### 3-2. 계정 정지, 정지 해제, 탈퇴 처리 CLI (`suspend`, `unsuspend`, `withdraw`, RPL-626)

회수(§3-1)는 Dev AI 자격만 거둔다. 이 명령은 계정 상태를 바꿔 로그인까지 막는다. 실행 전제, 셸 이력, 사유 규칙, 실행 주체 확인은 §3-1과 같다. **DEV 실행도 건별 승인을 받는다.**

| 명령 | 바꾸는 것 | 되돌리기 |
|---|---|---|
| `suspend` | `ACTIVE` → `SUSPENDED`, `revokedAfter`와 `mcpRevokedAfter`를 올린다 | `unsuspend` |
| `unsuspend` | `SUSPENDED` → `ACTIVE`. 두 시각은 그대로 둔다. 이용자는 다시 로그인하고 AI를 다시 연결해야 한다 | `suspend` |
| `withdraw` | `ACTIVE`·`SUSPENDED` → `WITHDRAWN`, 자격 회수, 두 시각 상향, `withdrawnAt` 기록을 한 번에 쓴다 | **없음** |

```bash
<dev-ai-grant-cli 실행 파일> suspend   --account-id <UUID> --reason <사유> [--execute]
<dev-ai-grant-cli 실행 파일> unsuspend --account-id <UUID> --reason <사유> [--execute]
<dev-ai-grant-cli 실행 파일> withdraw  --account-id <UUID> --reason <사유> [--execute --version <확인 모드에서 본 version>]
```

- `--execute`가 없으면 확인 모드다. 상태, 자격, `version`과 실행했을 때의 결과만 보이고 쓰지 않는다.
- 실행 전에 이 컴퓨터의 시계가 동기화됐는지 확인한다(`timedatectl`의 `System clock synchronized: yes`). 탈퇴 시각과 폐기 시각을 이 시계로 쓴다.
- `withdraw`는 삭제 요청 처리의 한 단계다. 먼저 [`dev-ai-account-erasure.md`](dev-ai-account-erasure.md) §4의 `start`로 대장에 접수를 남긴 뒤 실행한다. 확인 모드 뒤 `version`이 바뀌면 7로 끝나고 쓰지 않는다.
- 종료 코드: 0 변경함(확인 모드: 변경할 수 있음), 1 저장소 장애(결과를 모를 수 있다. 같은 명령을 다시 실행한다), 2 입력 오류, 3 거부, 4 대상 없음, 5 이미 그 상태, 6 할 수 없는 변경, 7 경합 또는 `version` 불일치.
  - 6은 인증 전(`INACTIVE`) 계정, `WITHDRAWN` 계정의 정지·해제, Dev AI 가입 기록이 없는 다른 제품 계정이다. 쓰지 않는다.
- **백업을 탈퇴 전 시점으로 복원한 계정에만** 끝에 `--restored --ticket <접수 번호> --withdrawn-at <대장의 처음 withdrawn_at>`을 붙인다(확인 모드와 실행 모두). 셋을 함께 붙여야 하고 지난 시각만 받는다. `withdrawnAt`만 처음 값으로 쓰고, 두 폐기 시각은 평소처럼 올리며 낮추지 않는다. 이미 `withdrawnAt`이 있는 계정에는 쓰지 않는다. 확인 모드가 보여 주는 시각을 대장과 비교한 뒤 실행한다. 감사 동작은 `DEV_AI_WITHDRAW_RESTORED`이고 사유 앞에 `복원 재적용 <접수 번호>`가 붙는다.
- `withdraw`를 다시 실행하면 5로 끝나고, 남아 있던 미완료 회수 표식을 닫는다.
- 감사: 상태와 같은 트랜잭션으로 `DEV_AI_SUSPEND`·`DEV_AI_UNSUSPEND`·`DEV_AI_WITHDRAW` 항목을 남긴다. 실행 주체 ARN과 사유가 들어간다. `dev_ai_audit` 줄의 operation은 `SUSPEND`·`UNSUSPEND`·`WITHDRAW`다.
- 권한은 §3-1과 같다. 새 권한은 없다.
- 이미 발급된 웹 access 토큰은 회수하지 않으며 최대 30분 뒤 만료된다. 그 사이에도 동의, 연결 해제, MCP 사용은 거부된다.

## 4. 감사 기록

- 자동 부여는 이 로거에 남지 않는다. identity 테이블의 계정 감사 항목(`action=EMAIL_VERIFIED` 또는 `DEV_AI_GOOGLE_SIGNUP`)에 `reason=OPEN_BETA_AUTO_GRANT`로 남는다. `reason`이 없는 `EMAIL_VERIFIED`는 자격을 주지 않은 인증이다. 운영자 부여는 `action=DEV_AI_GRANT`다.
- 형식: `dev_ai_audit operationId=<uuid> operation=<GRANT|REVOKE|RECONCILE_REVOKE|SUSPEND|UNSUSPEND|WITHDRAW> accountRef=<32자 hex> outcome=<결과> operator=<검증된 AWS 주체 ARN 또는 ->`.
- 원본 accountId는 로그에 남지 않는다. `accountRef`는 계정 UUID(소문자 정규형)의 SHA-256 앞 32자다. 키 없는 해시라서 후보 UUID를 가진 쪽은 같은 값을 계산해 대조할 수 있다(알려진 한계).
- `operationId`는 호출마다 새로 만든 UUID다. 한 번의 부여·회수 호출을 로그 줄 단위로 추적할 때 쓴다.
- 로그에는 nonce, bindSecret, 토큰을 남기지 않는다.
- 감사 기록은 운영 로그 경보와 함께 본다. 실패 결과(`FAILED`, `REFUSED`, `ALERT_*`)는 1건씩 확인한다.

## 5. 재조정과의 관계

- 재조정은 막는 방향(사본 `GRANTED`, Aurora 아님)을 자동 회수한다. 감사 기록은 `RECONCILE_REVOKE`다.
- 여는 방향(Aurora `GRANTED`, 사본 아님)은 경보만 낸다. 재조정이 사본을 `GRANTED`로 쓰지 않는다. 운영자가 §2 부여를 재실행해 닫는다.

## 6. 미결 (Owner 결정 필요)

- 호출 경로: 부여는 운영자 전용 CLI `grant --account-id <uuid>`(모듈 `dev-ai-grant-cli`, PR #100)로만 실행한다. 서비스 이미지에는 들어가지 않는다. 시작 시 SSM Parameter Store의 고정 경로 7개를 먼저 읽는다. 실행 주체는 AWS STS로 확인하고 SSM에서 읽은 운영자 역할과 대조한다. STS 계정과 Aurora·DynamoDB 대상도 SSM 값과 대조한다. 실행 환경 표시는 `dev`만 허용한다. 회수 CLI는 §3-1에 있다.
- 운영자 인증·인가 계약은 없다(H.3). 호출 권한은 이 runbook 밖에서 정해야 한다.
- 감사 로그의 보존 기간과 저장 위치(현재는 Core 로그 한 곳)는 미정이다.
