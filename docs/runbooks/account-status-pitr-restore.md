# DynamoDB account-status PITR 복원 Runbook (M-13)

상태: 초안(문서만). 실제 복원·실행은 이 runbook 밖의 별도 승인이 필요하다.
정본: `harness-foundation-docs` `docs/contracts/backend-service-foundation/platform-v2-auth-contract.md` §3.6(O-4 결정, PITR 절차), §3.10(교차 시험 T64, T66).

## 1. 언제 쓰나

- DynamoDB `account-status` 테이블을 PITR로 복원한 경우에만 쓴다.
- 복원 직후에는 사본 값(`accountStatus`, `devAiAccess`, `revokedAfter`, `mcpRevokedAfter`)이 과거 값으로 돌아갈 수 있다. 그 때문에 이 절차가 필요하다.
- Aurora는 복원하지 않는다. Aurora가 정본이다.

## 2. 왜 이 순서인가

- 재조정만 돌리면 값이 같고 마커만 옛 값인 자격이 남는다(§3.10 잔여 위험, T64, T66).
- 그래서 마커를 먼저 올려 복원 이전에 발급된 객체를 모두 거부하고, 그다음 재조정으로 Aurora와 맞춘다.

## 3. 절차 (순서 고정)

**(1) 복원 완료 시각 T를 기록한다.**
- 복원이 끝난 시각(UTC epoch 초)을 작업 기록에 남긴다. 이 값이 기준이다.
- 복원 이전에 발급된 MCP 토큰·grant·family·access는 모두 거부 대상이다.

**(2) 복원된 테이블의 기존 행에만 마커를 올린다.**
- 대상: 복원된 `account-status` 테이블의 **기존 행만**.
- 조건: `attribute_exists(accountId)`로 조건부 쓰기.
- 값: `mcpRevokedAfter`와 `revokedAfter`를 `max(기존, T + O-2)`로 올린다. O-2(시계 오차)는 10초다(계약 O-2, 코드 기본값과 같다). 계약 3차 정정에서 30초로 바꿀지 Owner 결정이 남아 있으므로, 결정이 나면 이 문서와 도구를 함께 고친다.
- 도구: `scripts/dev_ai_restore_markers.py`(RPL-535). 아래 §3-1의 순서로 쓴다.
- 행을 새로 만들지 않는다. Aurora에는 쓰지 않는다.
- 이 단계가 끝나기 전에는 MCP 트래픽 전환을 하지 않는다. MCP와 Snapshot 읽기 트래픽은 차단하거나 대기시킨다.
- 이 상향은 MCP와 Snapshot 토큰을 무효화한다. 사용자는 재로그인해야 한다. 공지 문구를 준비한다.

**(3) 재조정을 1회 돌린다.**
- 재조정(§3.6, `AccountStatusReconciler`)을 Aurora id 순으로 전 계정에 1회 실행한다.
- 막는 방향(사본 `GRANTED`, Aurora가 아님)은 회수하고 마커를 올린다.
- 여는 방향(Aurora `GRANTED`, 사본이 아님)은 경보만 낸다. 경보 건은 부여 재실행이나 회수 재실행으로 닫는다(§3.10).
- 실행 결과의 실패 건수가 0이 아니면 경보를 올리고 원인을 확인한다.

## 3-1. 도구 실행 순서 (RPL-535)

**적용 구성.** DynamoDB 인증 구성(Identity 계정 상태 표)에서만 쓴다. Aurora를 정본으로 두는 옛 구성에는 쓰지 않는다.

**시점.** 복원한 표로 SSM과 함수 설정을 바꾸기 **전에** 실행한다. 바꾼 뒤에는 도구가 거부한다(`RESTORE_SOURCE_MISMATCH` 또는 `RESTORED_TABLE_IS_SERVING`). 그 경우 이 도구로 되돌리지 않고 Owner에게 알린다.

**T(복원 완료 시각).** 복원 요청 시각이나 표의 RestoreDateTime이 아니다. 표가 ACTIVE가 되고 트래픽이 닫힌 것을 확인한 뒤의 시각을 UTC로 적는다. 잘못 넣었으면 더 큰 T로 다시 실행한다. 표 생성 시각보다 이른 T는 도구가 거부한다.

**여유 시간(`--skew-seconds`).** 기본 10초다. 서버의 폐기 마커 설정과 같은 값이어야 하며, 도구는 서버 설정을 읽지 못하므로 운영자가 확인해 넣는다. 10~30초만 받는다.

**표 이름.** 표 이름만 받는다(ARN 거부). 두 표는 DescribeTable로 복원된 표인지 확인한다(ACTIVE, 복원 정보 있음, 복원 진행 아님, 원본 표가 SSM이 지금 가리키는 서비스 표와 같음).

1. **미리보기(쓰기 0).** `--restored-status-table`, `--restored-identity-table`, `--restored-at`(UTC, 끝 `Z`)을 넣고 실행한다. 출력 줄의 `mode`가 `preview`이고, `to_update`(대상 수)와 `confirm`(확인 문자열)을 기록한다.
2. **미리보기 확인.** `checked`가 0보다 크고 `profile_rows`가 0보다 커야 한다. `unknown_rows`와 `status_row_missing`은 0이어야 한다. 0이 아니면 멈추고 원인을 본다. 도구는 이 경우 쓰지 않는다.
3. **실행.** 같은 명령에 `--execute`, `--confirm "<미리보기의 confirm 문자열>"`, `--ticket DSR-…`, `--approval <키>`, `--ledger <0600 대장 파일>`을 붙인다. Owner 승인 뒤에만 실행한다.
4. **완료 확인.** 마지막 출력 줄의 `mode`가 `execute`이고, `to_update`, `unknown_rows`, `status_row_missing`이 모두 0이며, 그 뒤에 `완료`가 나오면 끝난 것이다. `RESTORE_VERIFY_FAILED`가 나오면 완료가 아니다. 그때는 트래픽을 열지 않는다.
5. 다음 단계(§3 (3) 재조정, 대장 기록)로 간다.

중단 뒤에는 같은 `--restored-at`으로 1번부터 다시 한다. 이미 올라간 행은 건너뛰므로 여러 번 실행해도 안전하다. 미리보기의 대상 수가 바뀌었으면 새 `confirm`으로 다시 확인한다(`TARGET_COUNT_CHANGED`).

### 멈출 조건

출력 줄에는 `stopped`(코드)와 함께 `checked`, `profile_rows`, `to_update`, `unknown_rows`, `status_row_missing` 건수가 붙는다.

| 출력 코드 | 뜻 | 할 일 |
|---|---|---|
| `TABLE_NAME_INVALID` | 표 이름 형식이 아니다(ARN 포함) | 표 이름을 다시 적는다 |
| `SKEW_OUT_OF_RANGE` | 여유 시간이 10~30초 밖이다 | 서버 설정을 확인해 맞춘다 |
| `RESTORE_TIME_IN_FUTURE` | T가 여유 시간보다 미래다 | T를 확인해 고친다 |
| `RESTORE_TIME_TOO_OLD` | T가 24시간보다 오래되었다 | 실제 복원 완료 시각이 맞는지 확인한다. 맞으면 `--confirm-old-restore-time`을 붙인다 |
| `RESTORED_AT_BEFORE_TABLE_CREATED` | T가 표 생성 시각보다 이르다 | 더 큰 T로 다시 한다 |
| `RESTORED_TABLE_UNKNOWN`, `RESTORED_TABLE_NOT_ACTIVE`, `RESTORE_IN_PROGRESS_OR_UNKNOWN`, `RESTORED_TABLE_NOT_A_RESTORE` | 복원 상태를 확인하지 못했거나 복원이 끝나지 않았다 | 표 상태가 ACTIVE가 된 뒤 다시 한다 |
| `RESTORE_SOURCE_MISMATCH` | 원본 표가 SSM이 가리키는 서비스 표와 다르다 | 복원 원본과 SSM을 확인한다. 이 도구로 우회하지 않는다 |
| `RESTORED_TABLE_IS_SERVING` | 복원한 표 이름이 서비스 중인 표 이름과 같다 | 복원한 표 이름을 다시 확인한다. 서비스 표에는 쓰지 않는다 |
| `TRUSTED_TARGET_INVALID` | SSM 값이 비었거나 줄바꿈·공백이 있다 | SSM 값을 고친다 |
| `RESTORED_TABLE_EMPTY` | 상태 행 또는 계정 정보 행이 0이다 | 복원 대상이 맞는지 확인한다 |
| `UNKNOWN_ROWS_FOUND` | 알 수 없는 형식의 행이 있다 | 행을 본 뒤 결정한다. 도구로 고치지 않는다 |
| `STATUS_ROW_MISSING_ACCOUNTS` | 계정 정보는 있는데 상태 행이 없는 계정이 있다 | 사람이 확인한다. 도구는 상태 행을 만들지 않는다 |
| `TARGET_COUNT_CHANGED`, `CONFIRMATION_MISMATCH` | 미리보기와 다르다 | 미리보기를 다시 한다 |
| `ROW_CHANGED_DURING_RESTORE` | 실행 중 행이 계속 바뀐다 | 다른 쓰기를 멈춘 뒤 다시 한다 |
| `RESTORE_VERIFY_FAILED` | 끝난 뒤 낮은 행이 남았다 | 완료로 보지 않는다. 다시 실행하고 그래도 남으면 Owner에게 알린다 |

### 권한

- 도구가 쓰는 권한: 복원 기간 동안만 계정 상태 표의 Scan, GetItem, UpdateItem. 두 복원 표의 DescribeTable(읽기), SSM 고정 경로 읽기, 호출자 확인(STS).
- DescribeTable 읽기 권한이 늘어난다. 이 PR은 권한을 바꾸지 않는다. 권한 변경은 운영 세션이 Terraform으로 별도 승인 뒤에 한다.

### 복원 뒤 도구가 막지 못하는 것 (사람이 확인할 것)

- 복원 시점 뒤에 바뀐 계정 정보(로그인 수단 포함)는 비공개 복원 절차에 따라 사람이 확인하고 다시 적용한다.
- 복원 시점 뒤에 일어난 정지·회수·탈퇴는 표 밖 기록에서 다시 적용해야 한다. 기록이 없으면 전체 계정의 자격을 검토하기 전까지 MCP를 열지 않는다.
- 이메일 인증을 마치지 않은 계정은 삭제 도구 실행 전에 사람이 확인한다(계약 부록 N).
- 이 도구는 상태 표만 바꾼다. 로그인 묶음, 연결 기록, 문서 허브 표는 별도 절차로 확인한다.

## 4. 완료 확인

- [ ] (1) 복원 완료 시각 T가 기록되었다.
- [ ] (2) 기존 행에만 마커가 올라갔다. 새 행이 생기지 않았다.
- [ ] (2) 재로그인 공지가 나갔다. MCP·Snapshot 트래픽은 (2) 완료 뒤에 열었다.
- [ ] (3) 재조정 1회가 끝났고, 실패 건과 경보 건이 기록되었다.
- [ ] 회수 경보가 남은 계정은 같은 회수 API를 재실행해 닫았다. 부여 재실행으로 닫지 않았다(DEC-127).

## 5. 실패 시

- (2)가 실패하면 MCP 트래픽을 열지 않는다. 원인을 해결하고 (2)를 다시 실행한다. (2)는 같은 값으로 재실행해도 안전하다.
- (3)이 중간에 끊기면 재조정을 다시 실행한다. 재조정은 계정마다 잠금과 조건부 쓰기로 안전하다.
- 복원 시각 T를 잘못 기록했으면 (2)를 더 큰 T로 다시 실행한다. 마커는 낮아지지 않는다.

## 6. 미결 (Owner 결정 필요)

- 복원 절차를 실행할 주체와 승인 경로는 정해지지 않았다. UNKNOWN.
- 운영 테이블 복원 시 DEV와 PROD의 차이, 실제 PITR 보존 기간은 확인되지 않았다. UNKNOWN.
- 실제 복원 시험(Testcontainers가 아닌 DynamoDB 실환경)은 이 PR 범위 밖이다. NOT_RUN.
