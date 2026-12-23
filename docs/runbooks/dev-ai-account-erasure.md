# Dev AI 계정 삭제 운영자 Runbook (RPL-626)

이용자가 삭제를 요청했을 때 Dev AI 가입 정보를 지우고 0건을 확인하는 절차다.

상태: 도구와 DynamoDB Local 시험만 있다. **실제 데이터 실행과 권한 부여는 승인되지 않았다.** 둘은 각각 Owner 승인을 따로 받고, 실행은 건별로 승인받는다.
도구: `scripts/dev_ai_account_erasure.py` (Python 3.11 이상, `boto3==1.40.0`)
기준: 인증 계약 부록 N(제안, 발효 전)의 기록 종류별 표. 발효 전에는 계정 상태 행을 지우지 않는다.

## 1. 기록별 처리

| 구분 | 기록 | 처리 |
|---|---|---|
| 지금 삭제 (`rows`) | 이메일·아이디·Google 잠금(이 계정이 주인일 때만), 프로필, 비밀번호 해시, 인증 코드, 로그인 실패 횟수, 외부 계정 역참조. 미인증 계정은 종결된 회수·부여 표식도 포함 | 한 트랜잭션으로 삭제 |
| 상태 행 단계로 미룸 (`deferred`) | 계정 상태 행, 이력, 로그인 묶음, 종결된 회수·부여 표식, 연결 해제 기록, 이 계정의 로그인 시작 기록 | 건수만 보고. 계약이 발효되고 정해진 기간이 지난 뒤 처리한다. 이 도구에는 그 단계가 없다 |
| 보존 (`retained`) | 외부 AI 연결의 동의·허가·이력·토큰·폐기 표식·세션, 로그인 유지 토큰, 이메일별 횟수 | 지우지 않고 건수만 보고. `ttl`로 만료된다. 폐기 재시도 표식은 기존 예약 실행이 끝낸다 |
| 정해지지 않음 (`undecided`) | 일반 로그인 세션(`GSESS#`)과 그 토큰 기록(`GSESS_TOKEN#`), Finance 이용 자격(`ENT#FINANCE_HARNESS`, 회수된 것 포함) | 하나라도 있으면 아무것도 지우지 않고 `PRODUCT_RECORDS_FOUND`로 멈춘다 |

- `undecided`는 삭제할 때의 처리를 계약이 정하지 않은 기록이다. 다른 제품의 이용 정보가 있는 계정은 이 절차의 대상이 아니다.
  이용 자격은 회수 사실을 남겨야 하는지와 회수 목록의 보관 위치(O-28)를 먼저 정해야 한다.
- 이메일별 횟수는 이메일 잠금으로만 이을 수 있다. 그래서 `inventory`와 `plan`에서만 세고, 삭제 뒤 `verify`에는 나오지 않는다.
- `status_row_stage_blockers`는 상태 행 단계를 시작할 수 없는 이유다. `contract_not_in_force`를 뺀 나머지가 모두 0이어야 한다.
- 백업, 로그, 메일 발송 서비스의 수신 거부 목록은 이 도구의 범위가 아니다.

## 2. 실행 전 확인

1. 본인 확인을 마치고 접수 번호(`DSR-YYYYMMDD-NNNN`)를 만든다. 접수 번호에 개인정보를 넣지 않는다.
2. **대상에서 빼는 계정인지 확인한다.** 아래에 해당하거나 판단할 수 없으면 실행하지 않는다. 도구는 Aurora를 읽지 않으므로 사람이 확인한다.
   - Aurora에 원천 기록이 있는 계정
   - Core·Finance·Carelog 등 다른 제품의 이용 정보가 있는 계정
   - 가입 처리가 진행 중인 계정
3. **요청 전에 이미 정지되거나 회수된 이용자의 요청은 Owner에게 확인받는다.**
4. 계정 상태를 확인한다.

| 계정 | 조건 | 아니면 |
|---|---|---|
| 인증된 계정 | `accountStatus`가 `SUSPENDED`이고 자격이 회수됨 | 거부. 정지 수단이 준비되기 전에는 처리하지 않는다 |
| 인증 전 계정 | `accountStatus`가 `INACTIVE`이고 자격 값·회수 시각·연결 기록이 없음. `revoke`를 실행하지 않는다 | 거부. 별도 검토로 넘긴다 |

5. `set +o history`로 셸 이력을 끈다. 계정 번호는 명령행에 적지 않고 물어볼 때 입력한다(표준 입력).

공통 인자(값은 이 문서에 적지 않는다): `--region`, `--identity-table`, `--account-status-table`, `--handoff-table`, `--oauth-table`, `--aws-account-id`.
SSM 고정 경로 `/dev/platform/devai-grant/`의 값과 다르면 거부한다. 연결 테이블 이름은 코드에 고정돼 있다.

## 3. 삭제 대장

백업을 복원하면 지운 계정이 다시 나타난다. 대장은 그때 다시 지울 계정을 찾는 유일한 기록이다.

- 계정 테이블과 복원 대상 밖, 접근이 제한된 위치에 한 파일만 둔다. 처음 한 번 `install -m 600 /dev/null <대장>`으로 만든다. 도구는 만들지 않는다.
- 파일이 없거나, 쓸 수 없거나, 형식이 틀리거나, 권한이 `0600`이 아니면 실행을 거부한다.
- 남기는 것: 접수 번호, 계정 번호, 대상 종류, 기준 시각(계획을 만든 시각), 단계와 시각, 결과 코드, 건수, 실행 역할, 승인 근거, 도구 버전.
- 남기지 않는 것: 이메일, 로그인 아이디, 그 해시, 토큰, 요청 원문.
- 계정 번호가 들어 있으므로 채팅·Jira·저장소에 붙이지 않는다. 보관 위치와 기간은 Owner가 정한다.
- 미룬 기록을 모두 지우고 백업 보존 기간이 지날 때까지 계정 번호를 지우지 않는다. 미인증 계정의 상태 행과 감사 행도 계약 발효 전이라 남긴다.
- 복원 뒤에는 서비스를 열기 전에 대장의 계정마다 §2부터 다시 한다.
- 복원 절차가 회수 시각을 올린 미인증 계정은 `UNVERIFIED_ACCOUNT_NEEDS_REVIEW`로 멈춘다. 지우지 않고 별도로 검토한다. 계약 발효 뒤에는 그 값이 대장에 적힌 복원의 값과 같을 때만 허용하는 예외를 구현할 예정이다. 지금은 없다.

## 4. 순서

```bash
T=scripts/dev_ai_account_erasure.py
python3 $T inventory <공통 인자>                                              # 읽기만
python3 $T plan      <공통 인자> --ticket <접수 번호> --plan <새 파일>         # 읽기만. plan_hash와 confirm을 출력
python3 $T execute   <공통 인자> --ticket <접수 번호> --plan <파일> --plan-hash <값> \
                     --ledger <대장> --approval <승인 Jira 키[:코멘트 번호]> \
                     --confirm "ERASE <접수 번호> <건수>" --execute
python3 $T verify    <공통 인자> --ticket <접수 번호> --plan <파일> --plan-hash <값> \
                     --ledger <대장> --approval <승인 Jira 키[:코멘트 번호]>
```

- `other_accounts_with_same_email`이 0이 아니면 같은 이메일로 가입한 다른 계정이 있다. 이 계정을 지우기 **전에** 확인해 계정마다 따로 처리한다.
- 계획은 30분 뒤 만료된다. `execute`는 끝에 `verify`를 자동으로 한 번 실행한다.
- `verify`의 `remaining`이 0(종료 코드 0)이면 가입 정보 삭제가 끝난 것이다. `retained`와 `deferred`는 남아 있다. **모든 정보를 지웠다고 통지하지 않고** 남은 정보와 기간을 함께 알린다.
- 완료 뒤 계획 파일을 지운다.

## 5. 멈췄을 때

| 종료 코드 | 뜻 | 조치 |
|---|---|---|
| 1 | 저장소 오류 또는 결과를 모름 | 같은 `execute`를 다시 실행한다. 이미 지워졌으면 확인만 한다 |
| 2 | 입력 오류 | 인자를 고친다 |
| 3 | 거부. `stopped`에 이유 | 아래 표를 본다 |
| 4 | 지울 행이 없음 | 계정 번호를 확인한다 |
| 7 | 계획 뒤 행·주인·계정 상태가 바뀜 | 새 파일 이름으로 `plan`부터 다시 한다 |
| 8 | 확인에서 행이 남음 | `plan`부터 다시 한다. 완료로 통지하지 않는다 |

| `stopped` | 조치 |
|---|---|
| `ACCOUNT_NOT_SUSPENDED`, `ACCOUNT_NOT_REVOKED` | 계정이 아직 차단되지 않았다. 차단을 확인하기 전에는 진행하지 않는다 |
| `ACCESS_CHANGE_NOT_FINISHED` | 회수·부여가 끝나지 않았다. [`dev-ai-access-operator.md`](dev-ai-access-operator.md) §3으로 종결한다 |
| `UNVERIFIED_ACCOUNT_NEEDS_REVIEW`, `UNVERIFIED_HAS_CONNECTION_RECORDS` | 인증 전 계정의 조건과 맞지 않는다. 지우지 않고 사람이 확인한다 |
| `UNKNOWN_ROWS_FOUND` | 이 계정 번호가 든 모르는 종류의 기록이다. 지우지 않고 개발 세션에 알린다 |
| `PRODUCT_RECORDS_FOUND` | 다른 제품의 이용 기록이 있다. `inventory`의 `undecided`로 종류를 확인하고 Owner에게 알린다. 손으로 지우고 다시 실행하지 않는다 |
| `TOO_MANY_ROWS` | 한 트랜잭션에 담을 수 없다. 나누지 않고 사람이 확인한다 |
| `LEDGER_UNREADABLE` | 대장의 형식이 맞지 않는다. 줄을 지우거나 고치지 말고 사본을 보존한 뒤 Owner에게 알린다 |
| `OTHER_REQUEST_IN_PROGRESS` | 같은 계정의 끝나지 않은 접수가 있다. 그 접수 번호로 이어서 한다 |

같은 접수에서 3회 실패하면 멈추고 Owner에게 알린다. 차단은 풀지 않는다.

## 6. 만료된 연결 시작 기록 정리 (`cleanup`)

로그인을 끝내지 않아 계정과 이어지지 않은 만료된 시작 기록(`LoginInteraction#`)을 정리한다. 만료 뒤 1시간이 지난 것만 지운다.

```bash
python3 $T cleanup <공통 인자>                       # 건수만 확인
python3 $T cleanup <공통 인자> --ticket <접수 번호> --ledger <대장> --approval <승인> --confirm "CLEANUP <건수>" --execute
```

## 7. 최소 권한 (적용하지 않음)

| 동작 | 대상 | 조건 |
|---|---|---|
| `dynamodb:Scan` | identity, identity-handoff, oauth-state 테이블(색인 제외) | 없음 |
| `dynamodb:DeleteItem` | identity 테이블 | `dynamodb:LeadingKeys`를 `ACCT#*`, `EMAIL#*`, `LOGIN#*`, `EXT#google#*`, `REVOKE_PENDING#*`, `GRANT_PENDING#*`로 제한 |
| `dynamodb:DeleteItem` | oauth-state 테이블 | `dynamodb:LeadingKeys`를 `LoginInteraction#*`로 제한. `DisconnectOp#*`은 상태 행 단계를 열 때만 더한다. 그 밖의 접두사는 주지 않는다 |
| `dynamodb:GetItem`, `dynamodb:ConditionCheckItem` | account-status 테이블 | 없음 |
| `ssm:GetParameter` | `/dev/platform/devai-grant/`의 `aws-account-id`, `region`, `identity-table`, `account-status-table`, `handoff-table` | 없음 |

- `LeadingKeys` 조건은 `ForAllValues:StringLike`와 `Null`(`false`)을 함께 써서 키가 없는 요청이 통과하지 않게 한다.
- `Scan`은 모든 이용자의 행을 읽을 수 있다. 상시 역할에 붙이지 않고 승인된 실행 동안만 준다.
- 확인만 할 때는 `DeleteItem`과 `ConditionCheckItem`이 필요 없다.
- account-status에는 `DeleteItem`·`UpdateItem`·`PutItem`을 주지 않는다.

## 8. 시험

```bash
docker run --rm -d -p 127.0.0.1:8000:8000 amazon/dynamodb-local:2.5.2
DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
```

서비스 코드가 identity 테이블에 새 종류의 행을 쓰면 이 시험이 실패한다. 연결 서버(oh-my-ai)의 키가 바뀌면 도구를 함께 검토한다.
