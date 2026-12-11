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
- 값: `mcpRevokedAfter`와 `revokedAfter`를 `max(기존, T + O-2)`로 올린다. O-2(시계 오차)는 설정값이며 기본값이 없다. 설정이 없으면 중단한다.
- 행을 새로 만들지 않는다. Aurora에는 쓰지 않는다.
- 이 단계가 끝나기 전에는 MCP 트래픽 전환을 하지 않는다. MCP와 Snapshot 읽기 트래픽은 차단하거나 대기시킨다.
- 이 상향은 MCP와 Snapshot 토큰을 무효화한다. 사용자는 재로그인해야 한다. 공지 문구를 준비한다.

**(3) 재조정을 1회 돌린다.**
- 재조정(§3.6, `AccountStatusReconciler`)을 Aurora id 순으로 전 계정에 1회 실행한다.
- 막는 방향(사본 `GRANTED`, Aurora가 아님)은 회수하고 마커를 올린다.
- 여는 방향(Aurora `GRANTED`, 사본이 아님)은 경보만 낸다. 경보 건은 부여 재실행이나 회수 재실행으로 닫는다(§3.10).
- 실행 결과의 실패 건수가 0이 아니면 경보를 올리고 원인을 확인한다.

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
