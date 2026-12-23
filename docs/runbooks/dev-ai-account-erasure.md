# Dev AI 계정 삭제 운영자 Runbook (RPL-626)

이용자가 삭제를 요청했을 때 Dev AI 계정의 행을 빠뜨리지 않고 지우고 0건을 확인하는 절차다.

상태: 도구와 DynamoDB Local 시험만 있다. **실제 데이터 실행과 권한 부여는 승인되지 않았다.** 둘은 각각 Owner 승인을 따로 받는다.
도구: `scripts/dev_ai_account_erasure.py` (Python 3.11 이상, `boto3==1.40.0`)

## 1. 하는 일과 하지 않는 일

| 지우는 행 | 지우지 않는 행 | 이유 |
|---|---|---|
| 외부 AI 연결의 토큰·동의·허가·세션·진행 기록 | 계정 상태 행(`account-status`) | 현재 인증 계약이 삭제를 금지한다. 계약 발효 뒤 처리한다. 켜는 스위치도 없다 |
| 로그인 유지 토큰과 로그인 묶음 | 다른 계정의 이력에 적힌 이 계정 번호 | 다른 사람의 행이다. `other_account_mentions`로 건수만 알린다 |
| 이메일·아이디·Google 잠금(이 계정이 주인일 때만) | 새 가입자가 가져간 이메일·아이디 잠금 | 새 가입자의 것이다 |
| 비밀번호 해시, 인증번호, 이력, 회수·부여 표식, 이메일 정보 | 계정 번호가 없는 짧은 수명의 행(접속 제한, 동의 확인 토큰, Google 로그인 시작) | 계정과 이을 값이 없다. TTL로 사라진다 |

백업, 로그, 메일 발송 서비스의 수신 거부 목록, Core·Finance·Carelog 계정은 이 도구의 범위가 아니다.

## 2. 실행 전

1. 본인 확인을 마치고 접수 번호(`DSR-YYYYMMDD-NNNN`)를 만든다. 접수 번호에 개인정보를 넣지 않는다.
2. [`dev-ai-access-operator.md`](dev-ai-access-operator.md) §3-1의 `revoke --execute`를 실행한다. 종료 코드 0 또는 5여야 한다.
   **이메일 인증 전 계정도 실행한다.** 삭제 도중 인증이 끝나도 이용 자격이 생기지 않게 하기 위해서다.
3. `set +o history`로 셸 이력을 끈다. 계정 번호는 명령행에 적지 않고 물어볼 때 입력한다(표준 입력).
4. 대장 파일은 삭제 대상 테이블 밖의 보호된 위치에 둔다. 모든 접수에 같은 파일을 쓴다. 잠금 때문에 동시에 하나만 실행된다.

공통 인자(값은 이 문서에 적지 않는다): `--region`, `--identity-table`, `--account-status-table`, `--handoff-table`, `--oauth-table`, `--aws-account-id`.
SSM 고정 경로 `/dev/platform/devai-grant/`의 값과 다르면 거부한다. 연결 테이블 이름은 코드에 고정돼 있다.

## 3. 순서

```bash
T=scripts/dev_ai_account_erasure.py
python3 $T inventory <공통 인자>                                              # 읽기만
python3 $T plan      <공통 인자> --ticket <접수 번호> --plan <새 파일>         # 읽기만. plan_hash와 confirm을 출력
python3 $T execute   <공통 인자> --ticket <접수 번호> --plan <파일> --plan-hash <값> \
                     --ledger <대장> --confirm "ERASE <접수 번호> <건수>" --execute
python3 $T verify    <공통 인자> --ticket <접수 번호> --plan <파일> --plan-hash <값> --ledger <대장>
```

- `other_accounts_with_same_email`이 0이 아니면 같은 이메일로 가입한 다른(대개 옛 미인증) 계정이 있다. 도구는 번호를 출력하지 않는다. 이 계정을 지우기 **전에** 번호를 확인해 계정마다 따로 처리한다.
- 계획은 30분 뒤 만료된다. `execute`는 끝에 `verify`를 자동으로 한 번 실행한다.
- `verify`의 `remaining`이 0(종료 코드 0)일 때만 완료로 통지한다. 계정 상태 행이 남는다는 점도 함께 알린다.
- 완료 뒤 계획 파일을 지운다.

## 4. 멈췄을 때

| 종료 코드 | 뜻 | 조치 |
|---|---|---|
| 1 | 저장소 오류 | 같은 `execute`를 다시 실행한다. 이미 지운 행은 건너뛴다 |
| 2 | 입력 오류 | 인자를 고친다 |
| 3 | 거부. `stopped`에 이유 | `ACCOUNT_NOT_REVOKED`·`REVOKE_NOT_FINISHED`는 `revoke`를 다시 실행한다. `UNKNOWN_ROWS_FOUND`는 도구가 모르는 행이다. 지우지 말고 개발 세션에 알린다 |
| 4 | 지울 행이 없음 | 계정 번호를 확인한다 |
| 7 | 계획 뒤 행·주인·계정 상태가 바뀜 | 새 파일 이름으로 `plan`부터 다시 한다 |
| 8 | 확인에서 행이 남음 | `plan`부터 다시 한다. 완료로 통지하지 않는다 |

같은 접수에서 3회 실패하면 멈추고 Owner에게 알린다. 회수 상태는 풀지 않는다.

## 5. 만료된 연결 진행 기록 정리 (`cleanup`)

로그인을 끝내지 않은 연결 시작 기록(`LoginInteraction#`)에는 자동 삭제 값이 없다. 만료 뒤 1시간이 지났고 계정과 이어지지 않은 행만 지운다.

```bash
python3 $T cleanup <공통 인자>                       # 건수만 확인
python3 $T cleanup <공통 인자> --ticket <접수 번호> --ledger <대장> --confirm "CLEANUP <건수>" --execute
```

## 6. 최소 권한 (적용하지 않음)

| 동작 | 대상 |
|---|---|
| `dynamodb:Scan`, `dynamodb:DeleteItem` | identity, identity-handoff, oauth-state 테이블(색인 제외) |
| `dynamodb:GetItem`, `dynamodb:ConditionCheckItem` | account-status 테이블 |
| `ssm:GetParameter` | `/dev/platform/devai-grant/`의 `aws-account-id`, `region`, `identity-table`, `account-status-table`, `handoff-table` |

- 계정 번호 색인이 없는 행이 있어 `Scan`이 필요하다. 이 권한은 모든 이용자의 행을 읽을 수 있으므로 상시 역할에 붙이지 않고 승인된 실행 동안만 준다.
- 확인만 할 때는 `DeleteItem`과 `ConditionCheckItem`이 필요 없다.
- account-status에는 `DeleteItem`·`UpdateItem`·`PutItem`을 주지 않는다.

## 7. 시험

```bash
docker run --rm -d -p 127.0.0.1:8000:8000 amazon/dynamodb-local:2.5.2
DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
```

서비스 코드가 identity 테이블에 새 종류의 행을 쓰면 이 시험이 실패한다. 연결 서버(oh-my-ai)의 새 행은 저장소가 달라 시험으로 잡지 못한다. 대신 실행 때 `UNKNOWN_ROWS_FOUND`로 멈추며, 계정 번호가 없는 새 행은 알 수 없다. 연결 서버의 키가 바뀌면 이 도구도 함께 고친다.
