# Dev AI 계정 삭제 운영자 Runbook (RPL-626)

이용자가 탈퇴·삭제를 요청했을 때, 또는 이메일 인증을 마치지 않은 가입이 7일을 넘겼을 때 정보를 지우고 0건을 확인하는 절차다.

상태: 도구와 DynamoDB Local 시험만 있다. **실제 계정 삭제, 권한 부여, 자동 실행은 승인되지 않았다.** 각각 Owner 승인을 따로 받는다.
도구: `scripts/dev_ai_account_erasure.py` (Python 3.11 이상, `boto3==1.40.0`)
기준: 인증 계약 부록 N. 기간 중 7일과 40일은 잠정값이다. 탈퇴한 계정의 마지막 기록은 탈퇴 91일 뒤부터 지우고 100일을 넘기지 않는다(상한은 Owner 승인 2026-12-23).
100일은 계정 번호와 상태 등 최소 보안 기록(`finish_rows`)의 상한이다. 가입 정보의 보관 기간이 아니다. 가입 정보, 로그인 묶음, 감사 행은 그보다 먼저 `execute`에서 지운다.

## 1. 기록별 처리

| 출력 | 기록 | 탈퇴한 계정 | 인증 전 계정 |
|---|---|---|---|
| `rows` | 이메일·아이디·Google 잠금(이 계정이 주인일 때만), 프로필, 비밀번호 해시, 인증 코드, 가입 표식(아이디 없이 가입한 계정만), 로그인 실패 횟수, 외부 계정 역참조, 연령 확인·약관 동의 기록(버전별 전부) | `execute`에서 한 트랜잭션으로 삭제 | `history_rows`와 상태 행까지 한 트랜잭션으로 삭제 |
| `history_rows` | 로그인 묶음, 종결된 회수·부여 표식, 감사 행 | 가입 정보 0건을 확인한 뒤 같은 `execute`에서 삭제. 묶음이 먼저다 | 위에 포함. 로그인 묶음이 있으면 거부 |
| `finish_rows` | 연결 해제 요청 기록, 로그인 연결 기록, 계정 상태 행 | 91일 뒤 `finish`에서 삭제. 상태 행이 마지막이다 | 연결 기록이 있으면 거부 |
| `retained` | 외부 AI 연결의 동의·허가·이력·토큰·폐기 표식·세션, 로그인 유지 토큰, 이메일별 횟수, 재설정 코드·연결 확인 등 단기 기록 | 지우지 않는다. `ttl`로 만료된다. 폐기 재시도 표식은 기존 예약 실행이 끝낸다 | 이메일별 횟수만 남는다 |

- 문서 허브의 글, 카테고리, 사용량, 요청 횟수는 §1-1을 따른다.
- 이메일별 횟수는 이메일 잠금으로만 이을 수 있어 삭제 뒤 `verify`에는 나오지 않는다.
- 약관 동의 기록의 키는 `ACCT#<accountId>` 아래 `CONSENT_TERMS#<버전>`이다(도구의 `TERMS_CONSENT_PREFIX`). **이 기록의 저장보다 이 도구를 먼저 준비한다.** 저장하는 쪽의 이름이 바뀌면 도구도 함께 바꾼다.
- 메일 발송 서비스(SES)의 수신 거부 목록은 운영자가 §4-1로 먼저 정리하고, 도구에는 결과만 넘긴다.
- 백업과 로그는 이 도구의 범위가 아니다.

### 1-1. 문서 허브

기준은 문서 허브 계약 §10.2와 인증 계약 부록 N.10이다. **N.10은 발효 전 제안이다.** 문서 허브 표를 만든 뒤에는 모든 명령에 `--document-hub-table <표 이름>`을 붙인다.

| 순서 | 하는 일 | 명령 |
|---|---|---|
| 1 | 접근 차단을 확인한 뒤 사용량의 `status`를 `CLOSED`로 바꾼다. 없으면 만든다. 이때부터 새 저장이 모두 거부된다 | `execute` |
| 2 | 이 계정의 글, 본문, 카테고리, 이름, 중복 방지 기록, 요청 횟수, 지움 표시를 지운다. `ttl`을 기다리지 않는다 | `execute` |
| 3 | 네 파티션을 다시 읽어 0건을 확인하고 대장에 종류별 건수와 남은 건수를 남긴다 | `execute` |
| 4 | 91일 뒤 요청 횟수를 한 번 더 지우고 0건을 확인한다. 그다음 `CLOSED`와 계정 상태 행을 한 거래로 지운다 | `finish` |

- **`CLOSED`를 지우는 때(DH-8)는 확정되지 않았다.** 도구는 제안 값인 91일을 상태 행과 같은 조건으로 건다. 설정이나 인자로 앞당길 수 없다. 확정하기 전에는 문서 허브 표를 준 `finish`를 `--execute`로 실행하지 않는다.
- 가입 정보는 2와 3을 기다리지 않는다. 문서 허브에서 멈춰도 가입 정보는 지우고, 이력 삭제부터 멈춘다. 원인을 없앤 뒤 `plan`과 `execute`를 다시 한다.
- 표가 없는 환경에서는 인자를 붙이지 않는다. 출력과 대장에 `"document_hub": "NOT_CHECKED"`가 남는다. **확인하지 않았다는 뜻이며 지웠다는 뜻이 아니다.**
- 표가 있는데 인자를 빼먹으면 모든 명령이 `DOCUMENT_HUB_TABLE_REQUIRED`로 거부된다. 표가 있는지 확인하지 못해도 거부된다.
- 표를 만들기 전에 `execute`를 마친 계정은 `finish` 전에 `plan`과 `execute`를 한 번 더 해야 한다(`finish_blockers`의 `document_hub_rows`).
- 계정 번호가 정확히 같은 파티션만 읽는다. 표 전체를 훑지 않고, 제목과 본문은 읽지 않는다.
- 지우기는 조건을 건 항목만 요청한다. 조건이 맞지 않으면 그 행을 같은 항목 묶음으로 다시 읽는다. 행이 남아 있으면 멈추고, 없으면 이미 지워진 것으로 계속한다. 행의 내용은 출력과 대장에 남지 않는다.
- 이메일 인증을 마치지 않은 계정에는 문서 허브 기록이 생길 수 없다. 있으면 지우지 않고 `UNVERIFIED_HAS_CONNECTION_RECORDS`로 멈춘다.

## 2. 실행 전 확인

1. 본인 확인을 마치고 접수 번호(`DSR-YYYYMMDD-NNNN`)를 만든다. 접수 번호에 개인정보를 넣지 않는다.
2. **대상에서 빼는 계정인지 확인한다.** 아래에 해당하거나 판단할 수 없으면 실행하지 않는다. 도구는 Aurora를 읽지 않으므로 사람이 확인한다.
   - Aurora에 원천 기록이 있는 계정
   - Core·Finance·Carelog 등 다른 제품의 이용 정보가 있는 계정
   - 가입 처리가 진행 중인 계정
3. 취소는 탈퇴 처리(`withdraw`) 전에만 받는다. 그 뒤에는 되돌릴 수 없다.
4. `set +o history`로 셸 이력을 끈다. 계정 번호는 명령행에 적지 않고 물어볼 때 입력한다(표준 입력). 운영자 CLI의 `--account-id`는 예외다.

공통 인자(값은 이 문서에 적지 않는다): `--region`, `--identity-table`, `--account-status-table`, `--handoff-table`, `--oauth-table`, `--aws-account-id`. 문서 허브 표가 있으면 `--document-hub-table`도 넣는다(§1-1).
SSM 고정 경로 `/dev/platform/devai-grant/`의 값과 다르면 거부한다. 연결 테이블 이름은 코드에 고정돼 있다.

아래 예에서 `<기록>`은 `--ticket <접수 번호> --ledger <대장> --approval <승인 Jira 키[:코멘트 번호]>`다.

## 3. 삭제 대장

백업을 복원하면 지운 계정이 다시 나타난다. 대장은 그때 다시 지울 계정을 찾는 기록이다.

- 계정 테이블과 복원 대상 밖, 접근이 제한된 위치에 한 파일만 둔다. 처음 한 번 `install -m 600 /dev/null <대장>`으로 만든다. 도구는 만들지 않는다.
- 파일이 없거나, 쓸 수 없거나, 형식이 틀리거나, 권한이 `0600`이 아니면 실행을 거부한다.
- 남기는 것: 접수 번호, 계정 번호, 대상 종류, `withdrawnAt`, 단계와 시각, 결과 코드(수신 거부 목록 확인 결과 포함), 건수, 실행 역할, 승인 근거, 도구 버전, 문서 허브를 확인했는지(`document_hub`).
- 남기지 않는 것: 이메일, 로그인 아이디, 그 해시, 토큰, 요청 원문, 문서의 제목·본문·번호, 카테고리의 이름·번호.
- 계정 번호가 들어 있으므로 채팅·Jira·저장소에 붙이지 않는다. 보관 위치는 Owner가 정한다.
- 계정 번호는 마지막 삭제 뒤 40일까지 둔다. 백업 보존 35일보다 짧게 두지 않는다. 복원해서 다시 지웠으면 그날부터 다시 센다.
- 한 계정에 진행 중인 접수는 하나다. `completed`가 남아야 끝난 접수다.

**복원 뒤.** 아래를 순서대로 한다(계약 부록 N.5). 한 단계라도 끝나지 않으면 다음으로 넘어가지 않고 서비스를 열지 않는다.

1. **대장을 읽을 수 있는지 확인한다.** `jq -es length <대장>`이 0보다 큰 줄 수를 출력해야 한다. 아니면 Owner에게 알린다.
2. **트래픽을 닫는다.** 가입, 로그인, refresh, 핸드오프, OAuth, MCP, Snapshot 모두다. 문서 허브가 있으면 웹과 AI 도구의 문서 요청도 닫는다.
3. **`identity`, `account-status`, `oauth-state`, 문서 허브 표(있으면)를 같은 시점으로 복원한다.** 문서 허브 표만 복원했을 때도 5번과 6번을 한다. 일부만 복원했으면 서비스를 열기 전에 따로 검토를 받는다.
4. **차단을 다시 적용한다.**
   - 기존 행의 `revokedAfter`와 `mcpRevokedAfter`를 올린다([`account-status-pitr-restore.md`](account-status-pitr-restore.md) §3). 올린 두 값을 대장에 남긴다.

     ```bash
     printf '{"accountId":null,"step":"restore_markers_raised","ticket":"<복원 작업 Jira 키>","at":"%s","revokedAfter":<값>,"mcpRevokedAfter":<값>}\n' "$(date -u +%FT%TZ)" >> <대장>
     ```
   - 복원 시점 뒤에 한 정지와 회수를 작업 기록에서 찾아 다시 적용한다([`dev-ai-access-operator.md`](dev-ai-access-operator.md) §3-1, §3-2).
   - 탈퇴 처리 전 시점으로 복원된 계정은 `start` 뒤에 `withdraw`를 복원용 입력과 함께 다시 한다(같은 문서 §3-2). 시각은 대장에서 이 계정의 줄 가운데 `withdrawn_at`이 비어 있지 않은 **첫 줄**의 값이다. 91일과 100일은 그 시각부터 센다. 그 값이 한 번도 없으면 임의로 정하지 않고 Owner에게 알린다.
5. **대장의 완료 계정과 진행 중 계정을 모두 다시 지운다.** 계정마다 `start`, §4-1, `plan`, `execute` 순서로 하고, 91일이 지났으면 `finish`까지 한다. `plan`이 `NOTHING_TO_ERASE`로 끝나면 `execute`는 건너뛴다. 대장에 `completed`가 있는 계정이 `STATUS_ROW_MISSING`으로 멈추면 복원 시점에 이미 지워진 계정이므로 6번으로 간다. 인증 전 계정은 §5-2로 한다. 회수 시각이 올라간 인증 전 계정은 `UNVERIFIED_ACCOUNT_NEEDS_REVIEW`로 멈춘다. 지우지 않고 사람이 확인한다.
   - 문서 허브 표만 복원해 `completed` 계정의 문서가 되살아났으면 `finish` 미리보기가 확인 문자열을 출력한다. 그 문자열로 `finish --execute`를 실행한다. 대장에 `completed`가 있고 다른 기록이 하나도 없을 때만 지운다.
6. **대장의 계정마다 0건을 확인한 뒤에 트래픽을 연다.** 5번에서 지운 계정은 마지막 출력의 `remaining`이 0이어야 한다. 이미 지워져 있어 5번을 건너뛴 계정은 `inventory`(읽기만)로 확인한다.

   | 대장의 상태 | `inventory`에서 확인할 값 |
   |---|---|
   | `completed` | `account_status`가 `null`, `rows`·`history_rows`·`finish_rows`가 모두 비어 있고 `unknown_rows`가 0. `document_hub`의 `rows`가 비어 있고 `usage_status`가 `null` |
   | 진행 중(91일을 기다리는 탈퇴 계정) | `account_status`가 `WITHDRAWN`, `rows`와 `history_rows`가 비어 있고 `unknown_rows`가 0. `finish_rows`는 남아 있는 것이 맞다. `document_hub`의 `rows`가 비어 있고 `usage_status`가 `CLOSED` |

   하나라도 다르면 열지 않고 5번부터 다시 한다. `unknown_rows`가 0이 아니면 지우지 않고 개발 세션에 알린다.
   문서 허브 표가 있는 환경에서 `document_hub`가 `NOT_CHECKED`면 확인한 것이 아니다. 이용자의 사용량과 문서 수를 실제 항목으로 다시 세는 일, 복원으로 되살아난 문서(이용자가 하나씩 지운 것)를 다시 지우는 일(DH-9)은 이 도구에 없다. 이 도구는 삭제하는 계정의 지움 표시(`DEL`)만 지운다. 두 가지를 정하기 전에는 복원한 문서 허브를 열지 않는다.
7. **연결 해제는 끈 채로 둔다.** 백링크 점검이 PASS한 뒤에만 켠다.

## 4. 탈퇴한 계정

```bash
T=scripts/dev_ai_account_erasure.py
python3 $T inventory <공통 인자>                                   # 읽기만
python3 $T start     <공통 인자> <기록>                            # 대장에 접수(W1)
<dev-ai-grant-cli 실행 파일> withdraw ...                          # 탈퇴 처리(W2). dev-ai-access-operator.md §3-2
python3 $T start     <공통 인자> <기록>                            # 다시 실행해 탈퇴 시각을 대장에 남긴다
python3 $T plan      <공통 인자> --ticket <접수 번호> --plan <새 파일>   # 읽기만. plan_hash와 confirm을 출력
python3 $T execute   <공통 인자> <기록> --plan <파일> --plan-hash <값> \
                     --mail-suppression <not-listed|deleted|failed> \
                     --confirm "ERASE <접수 번호> <건수>" --execute     # W3부터 W5-1까지. §4-1을 먼저 한다
python3 $T verify    <공통 인자> <기록> --plan <파일> --plan-hash <값>   # 다시 확인할 때

# 91일이 지난 뒤
python3 $T finish    <공통 인자> <기록>                            # 미리보기
python3 $T finish    <공통 인자> <기록> --confirm "FINISH <접수 번호> <건수>" --execute   # W6, W7
```

- `withdraw` 뒤의 `start`가 `"withdrawal_time_recorded": true`를 출력해야 다음으로 간다. 여러 번 실행해도 시각은 한 줄만 남는다.
- `other_accounts_with_same_email`이 0이 아니면 같은 이메일로 가입한 다른 계정이 있다. 이 계정을 지우기 **전에** 확인해 계정마다 따로 처리한다.
- 계획은 30분 뒤 만료된다. `execute`는 끝에 확인을 한 번 한다. `remaining`이 0이면 가입 정보와 이력 삭제가 끝난 것이다. **모든 정보를 지웠다고 통지하지 않고** 남은 정보와 기간을 함께 알린다.
- 완료 뒤 계획 파일을 지운다.
- 계정마다 탈퇴 91일째에 알림을 걸고, 그날부터 9일 안에 `finish`를 실행한다.
- `finish`는 `finish_blockers`가 모두 0일 때만 실행된다. 91일이 지나면 상한을 기다리지 않고 실행한다.
- 91일은 동의 재사용 8시간, 로그인 유지 토큰의 절대 수명 90일, 10초를 더해 날 단위로 올린 값이다.
- 백업에는 각 삭제 뒤 최대 35일 동안 남는다. 문서 허브의 글도 같다(DH-7). 이 기간은 상한 100일에 더하지 않고 따로 안내한다.

| `finish_blockers` | 조치 |
|---|---|
| `days_until_allowed` | 남은 날수다. 기다린다 |
| `earlier_stage_rows` | 가입 정보나 이력이 새로 생겼다. `plan`과 `execute`를 다시 한다 |
| `open_markers` | 끝나지 않은 회수 표식이다. `withdraw`를 다시 실행해 닫는다. 부여 표식이면 사람이 확인한다 |
| `revoke_retry` | 폐기 재시도가 끝나지 않았다. 기존 예약 실행을 기다리고, 줄지 않으면 개발 세션에 알린다 |
| `live_tokens` | 만료되지 않은 토큰이 있다. 만료를 기다린다 |
| `unknown_rows` | 모르는 종류의 기록이다. 개발 세션에 알린다 |
| `document_hub_rows` | 문서 허브를 닫지 않았거나 지울 행이 남았다. `plan`과 `execute`를 다시 한다 |

`past_upper_bound`가 `true`면 100일을 넘긴 것이다. 끝나지 않은 폐기 재시도(`revoke_retry`) 때문이어도 Owner에게 알린다. 상한을 넘겨도 `finish_blockers`를 건너뛰지 않는다.

100일을 넘긴 계정은 다음과 같이 한다.

- Owner에게 막힌 이유를 알린다. `finish_blockers`의 이름과 건수만 적고 계정 번호는 적지 않는다.
- 매주 `finish` 미리보기로 다시 확인한다.
- `finish_blockers`가 모두 0이 되는 날 바로 `finish`를 실행한다. 상한을 넘었다는 이유로 막히지 않는다.
- 그동안 탈퇴 상태와 접근 차단은 유지한다.

### 4-1. 메일 수신 거부 목록 정리 (`execute` 전)

SES 계정 수준 수신 거부 목록에 이용자의 주소가 있으면 지운다. **`execute` 뒤에는 이 계정의 주소를 알 수 없으므로 반드시 먼저 한다.**

본인 확인 때 확인한 가입 이메일을 쓴다. 주소는 명령행에 적지 않고 숨김 입력으로 받아 표준 입력으로만 넘긴다. 아래는 결과 한 단어만 출력한다(bash, `jq` 필요, `set -x`를 쓰지 않는다).

```bash
suppression() {   # get-suppressed-destination | delete-suppressed-destination
  local out
  if out=$(printf '%s' "$ADDR" | jq -Rs '{EmailAddress: .}' \
           | aws sesv2 "$1" --region <리전> --cli-input-json file:///dev/stdin 2>&1); then echo OK
  elif [[ $out == *NotFoundException* ]]; then echo NOT_LISTED
  else echo FAILED; fi
}
```

주소를 두 번 입력한다. 화면에는 보이지 않는다. **아래 한 줄만 따로 실행한다.** `SAME`이 아니면 다시 입력한다.

```bash
read -rs ADDR; read -rs ADDR2; if [[ -n $ADDR && $ADDR == "$ADDR2" ]]; then echo SAME; else unset ADDR; echo DIFFERENT; fi; unset ADDR2
```

`SAME`을 확인한 뒤 한 줄씩 실행한다.

```bash
suppression get-suppressed-destination       # NOT_LISTED면 not-listed로 끝낸다. OK면 목록에 있다
suppression delete-suppressed-destination    # OK면 아래에서 다시 확인한다
suppression get-suppressed-destination       # NOT_LISTED면 deleted
unset ADDR
```

| 결과 | `execute`에 넘기는 값 | 도구의 동작 |
|---|---|---|
| 처음부터 `NOT_LISTED` | `--mail-suppression not-listed` | 대장에 `NOT_LISTED`를 남기고 지운다 |
| 지운 뒤 `NOT_LISTED` | `--mail-suppression deleted` | 대장에 `DELETED`를 남기고 지운다 |
| `FAILED`이거나 확인하지 못함 | `--mail-suppression failed` | 대장에 `FAILED`를 남기고 **지우지 않는다** |

- 대장에는 결과만 남는다. 주소는 도구에 넘기지 않으며, 도구는 넘긴 값이 사실인지 확인하지 못한다.
- `failed` 뒤에는 같은 접수 번호로 이어서 끝낸다. §4-1을 다시 하고 `execute`를 다시 실행한다.
- `execute`가 도중에 멈춰 다시 실행할 때는 처음에 확인한 값을 그대로 쓴다.
- §5-1의 일괄 정리(`cleanup-unverified`)는 계정마다 이 확인을 하지 않는다.

## 5. 인증을 마치지 않은 가입

### 5-1. 7일이 지난 가입 정리 (`cleanup-unverified`)

```bash
python3 $T cleanup-unverified <공통 인자>                          # 미리보기. 대상 수와 건너뛴 이유, confirm을 출력
python3 $T cleanup-unverified <공통 인자> <기록> --confirm "CLEANUP-UNVERIFIED <건수> <값>" --execute
```

- 대상은 가입한 지 7일이 지났고, 가입 대기 기한과 인증 코드의 유효 시간도 지났고, 자격·회수·연결 기록이 전혀 없는 계정이다. 하나라도 어긋나거나 읽지 못하면 건너뛰고 `skipped`에 이유별 건수를 남긴다.
- 확인 문자열은 그때의 계정 묶음에만 맞는다. 대상이 바뀌면 거부하므로 미리보기부터 다시 한다.
- `--min-days`로 기준을 늘릴 수 있다. 7일보다 줄이려면 계약과 코드의 기준값을 함께 바꾼다.
- 한 번에 50개까지 지운다. `over_limit`이 0이 아니면 종료 코드 8로 끝난다. 갑자기 늘었으면 이유를 먼저 확인한다.
- 그 사이 인증을 마친 계정은 지워지지 않고 `changed`로 센다.
- 이 정리는 수신 거부 목록을 확인하지 않아 그 목록에 주소가 남을 수 있다. 실행 승인을 요청할 때 함께 알린다.
- 도중에 멈췄으면 같은 접수 번호로 미리보기와 실행을 다시 한다. 지난 실행에서 끝을 확인하지 못한 계정도 함께 확인한다.

### 5-2. 한 계정만 (본인이 요청한 경우)

§4의 `plan`과 `execute`만 쓴다. 그 사이에 §4-1을 한다. `start`, `withdraw`, `revoke`, `finish`는 쓰지 않는다. 본인이 메일함 소유를 확인하고 요청했으면 `plan`에 `--mailbox-owner-confirmed`를 붙여 7일을 기다리지 않는다.

### 5-3. 자동 실행 (만들지 않음)

추천은 **EventBridge Scheduler가 하루 한 번 전용 Lambda를 부르고, 그 Lambda가 이 도구의 `cleanup-unverified`를 실행하는 방식**이다.

| 방식 | 판단 |
|---|---|
| Scheduler + 전용 Lambda | **추천.** 삭제 권한을 서비스 역할과 분리할 수 있고, 같은 조건 코드를 그대로 쓴다 |
| 기존 Identity Lambda 안의 예약 작업 | 쓰지 않는다. 서비스 역할에 삭제 권한이 생겨 계약에 어긋난다 |
| DynamoDB `ttl` | 쓰지 않는다. 계약이 금지하고 여러 행을 한 번에 지울 수 없다 |
| GitHub Actions 예약 | 쓰지 않는다. 저장소 CI에 전체 읽기와 삭제 권한을 주게 된다 |

필요한 변경(모두 별도 승인): Lambda 1개와 전용 역할(§7의 정리용 권한), 하루 1회 일정(기본 꺼짐), 실패·상한 초과 알림, 파일이 아닌 대장 저장소, 확인 문자열 없이 실행하는 진입점. 켜기 전에 미리보기만 며칠 돌려 대상 수를 확인한다. 그 전에는 §5-1을 사람이 실행한다.

## 6. 멈췄을 때

| 종료 코드 | 뜻 | 조치 |
|---|---|---|
| 1 | 저장소 오류 또는 결과를 모름 | 같은 명령을 다시 실행한다. 이미 지워졌으면 확인만 한다 |
| 2 | 입력 오류 | 인자를 고친다 |
| 3 | 거부. `stopped`에 이유 | 아래 표를 본다 |
| 4 | 지울 행이 없음 | 계정 번호를 확인한다 |
| 7 | 계획 뒤 행·주인·계정 상태가 바뀜 | 새 파일 이름으로 `plan`부터 다시 한다 |
| 8 | 행이 남았거나 상한을 넘음 | `plan` 또는 미리보기부터 다시 한다. 완료로 통지하지 않는다 |

| `stopped` | 조치 |
|---|---|
| `ACCOUNT_NOT_WITHDRAWN`, `WITHDRAWAL_NOT_COMPLETE` | 탈퇴 처리가 끝나지 않았다. `withdraw`를 확인하기 전에는 진행하지 않는다 |
| `STATUS_ROW_MISSING` | 상태 행이 없다. 탈퇴한 계정이면 `finish` 전에 없어질 수 없으므로 완료로 보지 않고 Owner에게 알린다. 복원 뒤 대장에 `completed`가 있는 계정이면 §3의 6번으로 확인한다 |
| `REQUEST_NOT_STARTED` | 대장에 접수가 없다. `start`부터 한다 |
| `ACCESS_CHANGE_NOT_FINISHED` | 회수·부여가 끝나지 않았다. 탈퇴한 계정이면 `withdraw`를 다시 실행해 종결한다 |
| `SIGNUP_STILL_OPEN`, `SIGNUP_TIME_UNKNOWN` | 아직 기다려야 하거나 가입 시각을 읽을 수 없다. 뒤쪽은 사람이 확인한다 |
| `UNVERIFIED_ACCOUNT_NEEDS_REVIEW`, `UNVERIFIED_HAS_CONNECTION_RECORDS` | 인증 전 계정의 조건과 맞지 않는다. 지우지 않고 사람이 확인한다 |
| `UNKNOWN_ROWS_FOUND` | 이 계정 번호가 든 모르는 종류의 기록이다. 지우지 않고 개발 세션에 알린다 |
| `DOCUMENT_HUB_TABLE_REQUIRED` | 문서 허브 표가 있는 환경이다. `--document-hub-table`을 붙인다 |
| `DOCUMENT_HUB_TABLE_MISSING`, `DOCUMENT_HUB_STATE_UNKNOWN` | 표가 없거나, 있는지 읽지 못했다. 환경과 `dynamodb:DescribeTable` 권한을 확인한다 |
| `DOCUMENT_HUB_UNKNOWN_ROWS` | 문서 허브에 모르는 종류의 행이 있다. 문서 허브는 하나도 지우지 않았다. 개발 세션에 알린다 |
| `DOCUMENT_HUB_ROWS_REMAIN` | 지우는 동안 행이 계속 생겼다. 이미 발급된 웹 access가 만료되는 30분 뒤 `plan`부터 다시 한다 |
| `DOCUMENT_HUB_NOT_CLOSED` | 닫은 표시가 사라졌다. 복원 중인지 확인하고 `plan`부터 다시 한다 |
| `DOCUMENT_CATEGORY_MISSING` (복원 뒤 재삭제 도구) | 복원한 표에서 문서가 가리키는 카테고리 행이 없다. 도구는 카테고리 행을 만들지 않고, 자료를 지우기 전에 멈춘다. 자료는 그대로다. 개발 세션에 문서와 카테고리의 짝을 알린다 |
| `DOCUMENT_ROW_UNREADABLE` (복원 뒤 재삭제 도구) | 문서의 크기나 버전이 없거나 음수다. 사용량을 망가뜨리므로 쓰기 전에 멈춘다 |
| `CLOSED_ACCOUNT_NOT_IN_LEDGER` (복원 뒤 재삭제 도구) | 닫힌 계정이 계정 대장에 없고 상태도 `WITHDRAWN`이 아니다. 지움 표시가 없어도 멈춘다. 상태 표와 대장을 확인해 맞춘 뒤 다시 한다. 상태가 `WITHDRAWN`이면 대장에 없어도 멈추지 않고 문서 허브 자료를 다시 지운다. 그 수는 출력의 `withdrawn_by_status`에 나온다 |
| `ACCOUNT_STATUS_UNREADABLE` (복원 뒤 재삭제 도구) | 상태를 확인하지 못한 계정이 있다(조회 실패, 상태 행 없음, 맞지 않는 값). 그 수는 출력의 `unreadable`에 나온다. 아무 계정도 지우지 않았다. 문서 허브를 열지 않는다. 조회 실패면 원인을 고치고 미리보기부터 다시 한다. 되풀이되면 상태 행을 손으로 만들거나 고치지 말고 개발 세션과 Owner에게 알린다 |
| `RESTORE_TOO_OLD_FOR_MARKS` (복원 뒤 재삭제 도구) | 이 도구로는 진행할 수 없다. 허브를 열지 않고 Owner가 정한다(계약 §10.3, DH-14). 도구는 기한을 자동으로 늘리지 않는다 |
| `ARGUMENT_ERROR` (종료 2, 기한 확인 도구·복원 뒤 재삭제 도구) | 인자 오류다. 출력에는 옵션 이름만 나오고 입력한 값은 나오지 않는다. 이름을 보고 고친다 |
| `INVALID_ARGUMENTS` (종료 2, 계정 삭제 도구) | 인자 오류다. 값은 출력하지 않는다. 이름을 보고 고친다. 기한 확인 도구와 복원 뒤 재삭제 도구는 이 코드를 내지 않고 `ARGUMENT_ERROR`를 낸다 |
| `TOO_MANY_ROWS` | 한 트랜잭션에 담을 수 없다. 나누지 않고 사람이 확인한다 |
| `THROTTLE_LIMIT_REACHED` (종료 8, 탈퇴 삭제·복원 뒤 재삭제 도구) | 제한 오류를 기다린 시간이 한 번 실행의 상한을 넘었다. 상한은 `--throttle-max-minutes`(기본 15, 1~60분)로 바꾼다. 아무것도 틀리게 적지 않았다. 다시 실행하면 이어진다. 계획이 만료됐으면 `plan`부터 다시 한다 |
| `WRITE_RESULT_UNKNOWN` (종료 8, 탈퇴 삭제·복원 뒤 재삭제 도구) | 거래를 다시 보내는 기간을 넘기기 전에 멈췄다. 반영됐는지 확인하지 못했다. 다시 실행하면 이어진다. 계획이 만료됐으면 `plan`부터 다시 한다 |
| `MAIL_SUPPRESSION_NOT_CLEARED` | 수신 거부 목록을 정리하지 못했다. §4-1을 다시 한다. 아무것도 지우지 않았다 |
| `WITHDRAWN_AT_MISMATCH` | 상태 행의 탈퇴 시각이 대장의 처음 값과 다르다. 어느 쪽도 고치지 말고 Owner에게 알린다 |
| `FINISH_BLOCKED` | §4의 표를 본다 |
| `LEDGER_UNREADABLE` | 대장의 형식이 맞지 않는다. 줄을 지우거나 고치지 말고 사본을 보존한 뒤 Owner에게 알린다 |
| `OTHER_REQUEST_IN_PROGRESS` | 같은 계정의 끝나지 않은 접수가 있다. 그 접수 번호로 이어서 한다 |

같은 접수에서 3회 실패하면 멈추고 Owner에게 알린다. 차단은 풀지 않는다.

**만료된 연결 시작 기록(`cleanup`).** 계정과 이어지지 않은 `LoginInteraction#` 중 만료 뒤 1시간이 지난 것만 지운다. 인자 없이 실행하면 건수만 보인다. 지울 때는 `<기록> --confirm "CLEANUP <건수>" --execute`를 붙인다.

## 7. 최소 권한 (적용하지 않음)

| 동작 | 대상 | 조건 | 쓰는 명령 |
|---|---|---|---|
| `dynamodb:Scan` | identity, identity-handoff, oauth-state(색인 제외) | 없음 | 전부 |
| `dynamodb:Scan` | account-status | 없음 | `cleanup-unverified`만 |
| `dynamodb:GetItem`, `dynamodb:ConditionCheckItem` | account-status | 없음 | 전부. 읽기만 할 때는 `GetItem`만 |
| `dynamodb:DeleteItem` | identity | `dynamodb:LeadingKeys`를 `ACCT#*`, `EMAIL#*`, `LOGIN#*`, `EXT#google#*`, `REVOKE_PENDING#*`, `GRANT_PENDING#*`로 제한 | `execute`, `cleanup-unverified`, `finish` |
| `dynamodb:DeleteItem` | account-status | 없음(키가 계정 번호라 접두사로 좁힐 수 없다. 도구가 상태·`version`·기간을 조건으로 건다) | 인증 전 계정의 `execute`, `cleanup-unverified`, `finish` |
| `dynamodb:DeleteItem` | oauth-state | `dynamodb:LeadingKeys`를 `DisconnectOp#*`, `LoginInteraction#*`로 제한 | `finish`. `cleanup`은 `LoginInteraction#*`만 |
| `dynamodb:DescribeTable` | 문서 허브 | 없음. 표가 없는 환경에서도 필요하다 | 전부 |
| `dynamodb:Query` | 문서 허브 | `dynamodb:LeadingKeys`를 `ACCT#*`, `RL#*`로 제한, `dynamodb:Attributes`를 `pk`, `sk`, `type`, `schemaVersion`, `status`로 제한, `dynamodb:Select`를 `SPECIFIC_ATTRIBUTES`로 제한 | `start`와 `cleanup`을 뺀 전부 |
| `dynamodb:DeleteItem` | 문서 허브 | `dynamodb:LeadingKeys`를 `ACCT#*`, `RL#*`로 제한 | `execute`, `finish`, `cleanup-unverified` |
| `dynamodb:UpdateItem` | 문서 허브 | `dynamodb:LeadingKeys`를 `ACCT#*`로 제한. 사용량을 `CLOSED`로 바꿀 때만 쓴다 | `execute` |
| `ses:GetSuppressedDestination`, `ses:DeleteSuppressedDestination` | 계정 수준 수신 거부 목록(명령 이름은 `sesv2`, 권한 이름은 `ses:`) | 승인된 실행 동안만. 리전 제한 | §4-1. 도구가 아니라 운영자가 쓴다 |
| `ssm:GetParameter` | `/dev/platform/devai-grant/`의 `aws-account-id`, `region`, `identity-table`, `account-status-table`, `handoff-table` | 없음 | 전부 |

도구가 읽는 항목을 바꾸면 역할의 항목 목록도 같이 바꾼다.

- `LeadingKeys` 조건은 `ForAllValues:StringLike`와 `Null`(`false`)을 함께 써서 키가 없는 요청이 통과하지 않게 한다.
- `Scan`은 모든 이용자의 행을 읽을 수 있다. 상시 역할에 붙이지 않고 승인된 실행 동안만 준다.
- 문서 허브의 `UpdateItem` 말고는 어느 테이블에도 `PutItem`·`UpdateItem`을 주지 않는다. 탈퇴 처리는 운영자 CLI의 역할로 한다.
- 자동 정리용 역할에는 oauth-state의 `DeleteItem`을 주지 않는다.

## 8. 시험

```bash
docker run --rm -d -p 127.0.0.1:8000:8000 amazon/dynamodb-local:2.5.2
DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
```

dev 대상 PR에서도 실행된다(`Test Dev AI account erasure tool`). 서비스 코드가 identity 테이블이나 문서 허브 표에 새 종류의 행을 쓰면 이 시험이 실패한다. 연결 서버(oh-my-ai)의 키가 바뀌면 도구를 함께 검토한다.

## 9. 탈퇴 문서 삭제 기한 매일 확인 (RPL-633)

상태: **아직 배포되지 않았고 매일 실행도 없다.** 도구와 시험만 있다. 매일 실행(EventBridge Scheduler), 실행 역할, 경보는 플랫폼 팀이 따로 만든다. 문서 허브 삭제 기한은 탈퇴 후 120시간이다(DEC-231). 첫 시도는 탈퇴 후 24시간 뒤이고 이후 매일 한다. 법률 확인 전 잠정값이다(문서 허브 계약 §10.0·§10.2). 자동 삭제 처리기(`scripts/dev_ai_withdrawal_hub_erase.py`)는 기본 꺼짐이며, 켜는 것은 별도 Owner 승인이다. 기한을 넘겨도 계정은 계속 지우고 경보가 난다.

기한 설정(`DEV_AI_HUB_ERASE_DEADLINE_HOURS`)은 96~120시간만 받는다(기본 120). 첫 실행은 탈퇴 후 24~48시간 사이이므로, 하루 한 번 실행으로 기한 안에 세 번이 들어가려면 96시간이 필요하다. 범위 밖이면 처리기와 확인 도구 모두 실행을 거부한다.

자동 삭제 처리기의 기한 지표:

- `WithdrawalHubEraseDeadlineNear`: 기한까지 48시간 이하로 남았는데 끝나지 않은 계정 수. 기한 전에 남은 실행이 한 번뿐일 때 미리 알린다. 아래 확인 도구의 `due_soon`(하루 이하)과 기준이 다르다.
- `WithdrawalHubEraseDeadlineExceeded`: 기한을 넘긴 계정 수. 이번 실행에서 지웠어도 기한을 넘겼으면 그날 한 번 세고, 그 실행은 실패로 끝난다. 이전 실행에서 이미 끝난 계정은 세지 않는다. 끝낸 계정은 0건을 확인한 시각, 끝내지 못한 계정은 실행이 끝난 시각으로 판정한다.
- `WithdrawalHubEraseBacklog`: 아직 끝나지 않은 계정 수. 이번 실행에서 끝낸 계정은 넣지 않는다.

자동 삭제 처리기의 실행 기록은 실행마다 남는 요약 로그 한 줄이다. 계정 번호, 그 해시, 계정별 시각은 없다.

| 항목 | 뜻 |
|---|---|
| `result`, `mode` | 실행 결과와 점검(`PREVIEW`)·삭제(`EXECUTE`) 구분 |
| `started_at`, `deadline_hours` | 실행 시작 시각(epoch 초)과 적용한 기한(시간) |
| `attempts`, `completed`, `erased` | 처리한 계정 수, 0건을 확인한 계정 수(이전에 끝난 계정 포함), 그중 이번에 지운 계정 수 |
| `max_elapsed_hours` | 이번에 지운 계정 가운데 가장 오래 걸린 시간. 탈퇴부터 0건 확인까지이며 시간 단위로 내린다. `deadline_hours`보다 작으면 이번에 지운 계정은 모두 기한 안이다. 지운 계정이 없으면 `null` |
| `deadline_exceeded`, `deadline_near`, `backlog`, `failed`, `unreadable`, `not_due` | 기한 초과, 임박, 남은 계정, 실패, 확인 불가, 아직 때가 되지 않은 계정 수 |
| `code_sha256` | 실행한 세 파일의 SHA-256. 묶음 manifest의 `source_sha256_<파일 이름>`과 같아야 한다 |

기한을 지켰는지는 한 줄만으로 정하지 않는다. 기간 안의 매일 실행이 모두 있고, 각 줄의 `deadline_exceeded`·`failed`·`unreadable`이 0인지 함께 본다. 실행이 없거나 끝나지 않은 날은 지킨 것으로 세지 않는다.

도구: `scripts/dev_ai_withdrawal_deadline_check.py`(Python 3.11 이상, `boto3==1.40.0`). 읽기만 한다. 아무것도 지우거나 쓰지 않는다.

**무엇을 확인하나.** 계정 상태 표를 끝까지 읽어 `WITHDRAWN` 계정을 찾는다. 계정마다 `withdrawnAt` 뒤 120시간 안에 문서 허브 자료(글, 본문, 카테고리, 이름 기록, 중복 방지 기록, 요청 횟수, 지움 표시)가 0건이고 닫힘 표시(사용량 `CLOSED`)가 있는지 본다. 기준은 계약 §10.2 단계 1·2(닫힘 표시는 기한 안에 `execute`가 만든다)와 §10.2 2번(기한 초과는 `DOC_DELETE_OVERDUE`로 남긴다)이다.

| 분류 | 뜻 |
|---|---|
| `DONE` | 닫힘 표시가 있고 남은 자료 0건 |
| `PENDING` | 닫힘 표시가 없거나 자료가 남았고 기한 전. 기한까지 하루 이하면 `due_soon`에도 든다 |
| `OVERDUE` | 닫힘 표시가 없거나 자료가 남았고 `now >= withdrawnAt + 120시간`. 기한을 넘겼다 |
| `UNREADABLE` | 확인하지 못했다. 시각이 없거나 읽을 수 없거나 미래로 크게 찍힘, 상태 값이 `ACTIVE`·`INACTIVE`·`SUSPENDED`·`WITHDRAWN` 밖이거나 없음, 탈퇴가 아닌데 탈퇴 시각이 있음, `accountId`가 없거나 형식이 다름, 모르는 허브 행, 조회 실패, 시간 부족. **0건으로 세지 않는다** |

- `not_closed`: 닫힘 표시가 없는 탈퇴 계정 수. `PENDING` 또는 `OVERDUE`에 든다. 운영자가 `execute`를 아직 하지 않은 탈퇴 계정도 여기 든다.
- 91일 뒤 정리(`finish`)는 닫힘 표시와 상태 행을 한 거래로 지운다. 정리가 끝난 계정은 상태 표에 없어 세지 않는다.
- 상태 표를 0행 읽으면 `STATUS_TABLE_EMPTY`로 끝나고 완료가 아니다(exit 11). 활성 계정이 한 명도 없는 환경에서는 경보가 울린다. 운영자가 그 환경을 확인한다.

**명령.** 환경 변수 두 개를 먼저 준다. 값은 출력하지 않는다.

```bash
DEV_AI_ACCOUNT_STATUS_TABLE=<계정 상태 표 이름> \
DEV_AI_DOCUMENT_HUB_TABLE=<문서 허브 표 이름> \
python3 scripts/dev_ai_withdrawal_deadline_check.py
```

- 허브 이름은 기존 삭제 도구의 상수 `dev-platform-document-hub`와 같아야 한다. 상태 표 이름은 SSM `/dev/platform/devai-grant/account-status-table`의 값과 같아야 한다. 다르면 멈춘다(종료 코드 2).
- 이름 형식이 틀리거나 비었거나 두 이름이 같으면 멈춘다(종료 코드 2).
- 실제 AWS 주소를 바꾸는 환경 변수(`AWS_ENDPOINT_URL*`)가 있으면 멈춘다(종료 코드 2).
- Lambda에서는 `handler(event, context)`를 쓴다. 같은 판정 함수를 쓰고, event 내용은 읽지도 기록하지도 않는다.

**종료 코드와 결과 값.**

| 코드 | 뜻 |
|---|---|
| 0 | 모두 확인했고 넘긴 계정 없음 |
| 10 | 넘긴 계정 있음(`overdue` 1 이상) |
| 11 | 일부 또는 전부 확인하지 못함. 결과 값: `UNREADABLE_ACCOUNTS`, `TIME_BUDGET_EXCEEDED`, `STATUS_TABLE_EMPTY`, `STATUS_TABLE_UNREADABLE`, `HUB_TABLE_MISSING`, `HUB_TABLE_UNREADABLE`, `HUB_TABLE_SHAPE_MISMATCH`, `CHECK_FAILED`. 넘긴 건수가 있으면 출력에 함께 남는다 |
| 2 | 환경 변수나 인자 오류 |

출력 한 줄에는 `result`, `status_rows`(상태 표에서 읽은 전체 행 수), `withdrawn`, `done`, `pending`, `due_soon`, `overdue`, `not_closed`, `unreadable`이 건수로 남는다. 계정 번호, 문서 번호, 이메일, 예외 원문은 남지 않는다.

**지표(EMF 로그, 네임스페이스 `DevAI/DocumentHub`, 단위 `Count`, 타임스탬프는 밀리초).** PutMetricData 권한은 필요 없다.

| 이름 | 뜻 | 나오는 조건 |
|---|---|---|
| `WithdrawalCheckCompleted` | 확인 끝 | 모든 확인이 끝난 맨 마지막에 한 번만 1. 실패·일부 확인 불가·시간 초과면 나오지 않는다 |
| `WithdrawalOverdueAccounts` | 기한 넘긴 계정 수 | 상태 표를 끝까지 읽은 뒤 |
| `WithdrawalDueSoonAccounts` | 하루 안에 기한이 끝나는 계정 수 | 상태 표를 끝까지 읽은 뒤 |
| `WithdrawalUnreadableAccounts` | 확인하지 못한 계정 수 | 상태 표를 끝까지 읽은 뒤 |

`not_closed`는 지표가 아니라 출력 줄에만 있다.

**권장 경보 두 개(플랫폼 팀이 만든다).**

1. `WithdrawalCheckCompleted`의 24시간 합계가 1 미만이면 위반. 누락(missing)을 위반으로 본다. 실행이 안 됐거나 중간에 끝난 것이다.
2. `WithdrawalOverdueAccounts` > 0이면 위반. 기한을 넘긴 계정이 있다.

**Lambda 제한 시간 조건.** 남은 시간이 30초보다 적으면 새 호출을 하지 않고 확인 불가로 끝낸다. 호출 한 번의 최악 시간은 15초다(연결 2초, 읽기 5초, 전체 2회, 재시도 대기 1초). 제한 시간은 120초 이상으로 둔다. 계정이 늘어 제한 시간 안에 끝나지 않으면 매일 `WithdrawalCheckCompleted`가 빠지고 경보가 울린다. 그때는 제한 시간이나 실행 방식을 Owner와 정한다.

**읽는 표와 속성(읽기만).**

| 표 | 호출 | 속성 |
|---|---|---|
| 계정 상태 표 | `Scan`(강한 일관 읽기, 끝까지 페이지) | `ProjectionExpression`으로 `accountId`, `accountStatus`, `withdrawnAt`만 |
| 문서 허브 표 | `DescribeTable`(키 구조 `pk` HASH, `sk` RANGE 확인), `Query`(강한 일관 읽기, 계정 파티션 `ACCT#<id>` 한 번, `RL#<id>#READ`·`WEB_WRITE`·`AI_CREATE`) | `pk`, `sk`, `type`, `schemaVersion`, `status` |
| SSM 파라미터 | `GetParameter`(복호화 없음, 시간 제한과 재시도 한도는 DynamoDB 호출과 같다. 남은 시간 확인을 거친다) | `/dev/platform/devai-grant/account-status-table` 한 개 |

호출하는 DynamoDB API는 `Scan`, `Query`, `DescribeTable`뿐이다. 시험이 쓰기 API 호출 0회와 표 내용 불변을 확인한다.

**최소 권한(읽기만, 적용하지 않음).** 계정 상태 표는 `dynamodb:Scan`만 준다(`ProjectionExpression`으로 세 속성만 읽는다). 문서 허브 표는 `dynamodb:DescribeTable`과 `dynamodb:Query`만 준다. 허브 `Query`는 `dynamodb:LeadingKeys`를 `ACCT#*`, `RL#*`로 제한하고 `dynamodb:Attributes`를 위 다섯 속성으로 제한한다. SSM은 위 파라미터 한 개의 `ssm:GetParameter`만 준다. 쓰기 권한은 주지 않는다.

**한계.**

- 계정 상태 행이 없으면 그 계정의 허브 자료는 찾지 못한다. 이 도구는 상태 표에서 탈퇴 계정을 찾기 때문이다. 이 한계는 허브 자료를 상태 표와 대조하는 별도 확인으로 메운다(아직 없다).
- 상태 표를 읽는 동안 계정이 바뀌면 그 판정은 다음 날 확인에 맡긴다. 한 번의 실행은 한 시점의 읽기다.
- 계정 수가 많아지면 전체 읽기 시간과 비용이 늘어난다.

**넘겼을 때 할 일.** `OVERDUE` 계정은 §1-1 문서 허브 절차를 따른다. 본인 확인과 접수 번호를 먼저 하고, `plan`과 `execute`로 남은 자료를 지우고 닫힘 표시를 만든 뒤 0건을 확인한다. 닫힘 표시는 손으로 지우지 않는다(지우는 것은 91일 뒤 `finish`뿐이다). 이 확인 도구는 지우지 않는다. 기한 초과는 대장에 `DOC_DELETE_OVERDUE`로 남기고 Owner에게 알린다(계약 §10.2 2번). 실패를 완료로 바꾸지 않는다.

**시험.**

```bash
DYNAMODB_LOCAL_ENDPOINT=http://127.0.0.1:8000 python3 scripts/test-dev-ai-account-erasure.py
```

이 명령이 `scripts/test-dev-ai-withdrawal-deadline-check.py`도 함께 돈다(CI 작업 `account-erasure-tool`). 다른 방법으로 따로 돌리려면 이 시험 파일을 직접 실행한다.
