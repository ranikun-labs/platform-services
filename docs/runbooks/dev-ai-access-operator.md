# Dev AI 이용 자격 운영자 Runbook (O-18, DEC-136)

상태: 초안. 실행 주체와 호출 경로는 아직 정해지지 않았다(아래 "미결").
정본: `harness-foundation-docs` `docs/contracts/backend-service-foundation/platform-v2-auth-contract.md` §3.10, §3.6.

## 1. 범위

- 운영자 HTTP API는 만들지 않는다. 이 runbook은 승인된 절차로 Core 메서드를 호출할 때의 순서와 확인 항목만 정한다.
- 대상 메서드: `DevAiAccessService.grant(accountId)`, `DevAiAccessService.revoke(accountId)`.
- 모든 호출은 감사 기록(`identity.dev-ai-audit` 로거, §4)을 남긴다.
- 기능은 기본 OFF다. 판정은 사본의 `devAiAccess`가 정확히 `GRANTED`일 때만 허용한다.

## 2. 부여 (grant)

1. 대상 계정이 Aurora `ACTIVE`인지 확인한다. 계정 차단 상태에서는 부여가 거부된다.
2. `grant(accountId)`를 1회 호출한다. 자동 재시도하지 않는다.
3. 결과별 조치:

| 결과 (감사 기록의 outcome) | 의미 | 조치 |
|---|---|---|
| `COMPLETED` | Aurora와 사본이 모두 `GRANTED` | 없음 |
| `REFUSED` | 전제 불충족(Aurora 비활성, 사본 행 없음, 미완료 회수) | 원인을 확인한다. 미완료 회수면 §3로 회수를 먼저 종결한다. 부여를 반복 호출하지 않는다 |
| `ALERT_MIRROR_NOT_GRANTED` | Aurora는 `GRANTED`, 사본 쓰기 조건 실패 | 경보로 기록한다. 같은 `grant`를 1회 재실행하거나 재조정을 기다린다. 두 번 이상 실패하면 중단하고 보고한다 |

부여 전 확인: 같은 계정에 미해결 회수 경보가 있으면 부여를 쓰지 않는다. 회수 API를 다시 실행해 종결한다(DEC-127).

## 3. 회수 (revoke)

1. `revoke(accountId)`를 호출한다.
2. 성공은 `COMPLETED`, `AURORA_ONLY`, `NO_OP` 중 하나다. 이 셋만 성공으로 본다.
3. 예외가 나오면 실패다. 감사 기록은 `FAILED`로 남는다. 성공으로 보고하지 않는다.
4. 실패한 회수는 같은 `revoke`를 다시 실행해 종결한다. 재실행은 멱등이다(I3, I4).
5. 회수 중에는 다른 자격 전이를 시작하지 않는다.

## 4. 감사 기록

- 형식: `dev_ai_audit operationId=<uuid> operation=<GRANT|REVOKE|RECONCILE_REVOKE> accountRef=<32자 hex> outcome=<결과>`.
- 원본 accountId는 로그에 남지 않는다. `accountRef`는 계정 UUID(소문자 정규형)의 SHA-256 앞 32자다. 키 없는 해시라서 후보 UUID를 가진 쪽은 같은 값을 계산해 대조할 수 있다(알려진 한계).
- `operationId`는 호출마다 새로 만든 UUID다. 한 번의 부여·회수 호출을 로그 줄 단위로 추적할 때 쓴다.
- 로그에는 nonce, bindSecret, 토큰을 남기지 않는다.
- 감사 기록은 운영 로그 경보와 함께 본다. 실패 결과(`FAILED`, `REFUSED`, `ALERT_*`)는 1건씩 확인한다.

## 5. 재조정과의 관계

- 재조정은 막는 방향(사본 `GRANTED`, Aurora 아님)을 자동 회수한다. 감사 기록은 `RECONCILE_REVOKE`다.
- 여는 방향(Aurora `GRANTED`, 사본 아님)은 경보만 낸다. 재조정이 사본을 `GRANTED`로 쓰지 않는다. 운영자가 §2 부여를 재실행해 닫는다.

## 6. 미결 (Owner 결정 필요)

- 호출 경로: 부여는 운영자 전용 CLI `grant --account-id <uuid>`(모듈 `dev-ai-grant-cli`, PR #100)로만 실행한다. 서비스 이미지에는 들어가지 않는다. 실행 주체는 AWS STS로 확인하고 허용 목록(`DEV_AI_GRANT_OPERATOR_ARNS`)과 대조한다. 실행 환경은 `dev`만 허용한다. 회수 경로는 아직 CLI가 없다. UNKNOWN.
- 운영자 인증·인가 계약은 없다(H.3). 호출 권한은 이 runbook 밖에서 정해야 한다.
- 감사 로그의 보존 기간과 저장 위치(현재는 Core 로그 한 곳)는 미정이다.
