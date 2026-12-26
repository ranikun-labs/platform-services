# Dev AI 자격 부여 운영자 진입점 설계 (RPL-447)

상태: 구현(RPL-447, PR #100). 마이그레이션·배포·실제 Owner 계정 부여는 포함하지 않는다. 머지와 배포 전에는 운영 실행하지 않는다.
정본: `harness-foundation-docs` `docs/contracts/backend-service-foundation/platform-v2-auth-contract.md` §3.10(O-18, I0–I6, 회수 실패 처리), §3.5, §16 O-18.
연결: `docs/runbooks/dev-ai-access-operator.md`의 §6 "호출 경로 미결" 항목을 이 문서가 다룬다. 이 문서가 승인되면 그 항목을 갱신한다.

## 1. 결론

- 해결할 문제: `DevAiAccessService.grant(accountId)`(Core, #94)는 있지만 부르는 곳이 없다. 운영자가 기존 Owner 계정에 Dev AI 이용 자격(`GRANTED`)을 줄 방법이 지금은 없다.
- 추천: (b) 서비스 이미지와 분리된 별도 CLI 모듈. 운영자만 실행하며, 실행 권한을 서비스 배포 권한과 섞지 않는다.
- 이번 산출물: 설계 문서와 운영자 CLI 모듈(`dev-ai-grant-cli`, RPL-447 수정 커밋). 이 CLI 범위에서는 자동 부여(Open Beta 자동 부여는 RPL-446에서 가입 경로에 따로 구현), DB 직접 수정, 공개 HTTP 운영자 API, 인증 우회는 만들지 않는다. 회수 CLI와 실제 DEV 값 채우기는 이번 범위 밖이다.
- 현재 실제 상태: 서비스 빈 `DevAiAccessService`는 `platform.identity.account-status.enabled=true`일 때만 생긴다(기본 OFF). 기본 설정에서 부여는 호출할 수 없다.

## 2. 진입 방식 비교

| 기준 | (a) Spring profile 일회성 CommandLineRunner | (b) 별도 CLI 모듈 (추천) | (c) 기존 내부 관리 경로 |
|---|---|---|---|
| 실행 권한 경계 | 서비스와 같은 이미지·같은 DB 자격증명을 쓴다. 서비스 배포 권한이 곧 부여 권한이 된다 | 서비스 이미지에 포함하지 않는 별도 artifact. 실행은 운영 세션에서만 하고 DB 자격증명을 따로 받는다 | 확인 결과 identity 모듈에 관리용 경로가 없다. 새로 만들면 HTTP 운영자 API가 되어 금지다 |
| 감사 로그 | 서비스 로그 한 곳으로 나가서 기존 싱크를 그대로 쓴다 | 같은 로거를 쓰되, CLI 실행 로그를 같은 싱크로 모으는 설정이 추가로 필요하다(UNKNOWN) | 해당 없음 |
| 재실행 안전성 | 서비스 메서드에 의존한다. 같은 로직 | 같은 서비스 메서드에 의존한다. 같은 로직 | 해당 없음 |
| 운영 오실행 위험 | 같은 이미지가 운영에 배포되므로, 프로필이나 인자를 잘못 주면 운영에서 실행될 수 있다 | 서비스 배포로는 실행되지 않는다. 실행하려면 별도 artifact를 고르고 명시 인자를 줘야 한다 | 해당 없음 |
| 구현 비용 | 낮음 | 중간. 빈 구성(wiring) 일부를 CLI 쪽에 다시 만들어야 하고 identity 모듈 내부 변경이 CLI를 깰 수 있다 | 높음. 신규 HTTP 경로 |

### 추천: (b) 별도 CLI 모듈

- 이유: 부여 권한을 서비스 배포 권한과 분리하는 방법은 (b)뿐이다. (a)는 운영 배포 한 번으로 부여 경로가 함께 열린다.
- 버리는 것: 구성 중복과 CLI용 로그 싱크 설정 1회 작업.
- 숨은 비용: identity 내부 API가 바뀌면 CLI가 같이 깨진다. 계약 테스트(T-15)로 막는다. CLI artifact를 하나 더 관리한다.
- 대안 (a)를 택할 때의 최소 가드: 프로필 `dev-ai-grant-cli` 명시, 자동 실행 금지(명시 인자 필수), 실행 후 종료 코드 반환, 운영 환경 식별자가 보이면 실행 거부(fail-closed).
- (c)는 제외한다. 현재 경로가 없고, 만들면 공개 운영자 API 금지에 걸린다.

## 3. 입력 검증과 실행 흐름

CLI는 아래 순서로 판정한다. 판정 규칙의 정본은 서비스(`DevAiAccessService`)에 한 곳만 둔다. CLI는 형식 검증만 중복으로 한다.

1. 인자 검증(CLI 전용): `accountId`는 UUID 형식 1개만 받는다. 형식이 다르면 실행하지 않고 종료 코드 2를 준다.
1-1. 신뢰 값 읽기(RPL-447, 인자 검증 직후 · STS 호출 전): SSM Parameter Store의 고정 경로 7개(`/dev/platform/devai-grant/` 아래)를 `String`으로 읽는다. 엔드포인트·리전 재지정이 있으면 클라이언트를 만들기 전에 거부한다. 읽기 실패·누락·빈 값은 `DENIED_CONFIG`로 끝내고 STS 호출과 부여를 하지 않는다. 경로는 코드에 고정되어 환경 변수로 바꿀 수 없다.
2. Aurora 계정 상태: `ACTIVE`여야 한다. 락 아래에서 서비스가 다시 확인한다. CLI의 사전 조회는 빠른 거절일 뿐이다.
3. 사본 정합(계약 §3.10 전제): 사본 `accountStatus`가 정확히 `ACTIVE`여야 한다. 사본 행이 없거나 `INACTIVE`·`SUSPENDED`면 `REFUSED`다.
4. 이미 양쪽 `GRANTED`면 no-op이다(계약 I3). 쓰기도 version 증가도 없이 성공을 돌려준다.
   - 구현 상태(M01, ce02122): `DevAiAccessService.grant`는 락 아래에서 양쪽 `GRANTED`를 먼저 판정해 `NO_OP`를 돌려준다. 쓰기와 version 증가가 없다.
5. 한쪽만 `GRANTED`면 정상 흐름이다.
   - Aurora만 `GRANTED`이면 부여를 다시 실행해 사본을 닫는다(부여 2단계, I0·I2).
   - 사본만 `GRANTED`이면 막는 방향이므로 부여가 아니라 재조정·회수 경로로 간다. 부여로 뒤집지 않는다.
   - 구현(RPL-447 수정): `REFUSED`에 해당하며, 구분 값은 `REFUSED_MIRROR_ONLY_GRANTED`다. 쓰기 0건이고 감사 기록을 남기며 CLI 종료 코드는 0이 아니다. 테스트 `mirrorOnlyGrantedIsRefusedWithoutAnyWriteAndAudited`가 이 동작을 고정한다.
   - 부분 실패: 1단계(Aurora) 저장소 예외는 던지고 `FAILED`로 감사한다. 2단계(사본) 저장소 예외는 `ALERT_MIRROR_NOT_GRANTED`로 돌려주며 `COMPLETED`로 보고하지 않는다(테스트 `phaseTwoStorageFailureIsAlertAndNeverCompleted`).
6. 미완료 회수가 있으면 `REFUSED`다. 사본 `REVOKED`이고 사본 version이 Aurora보다 크거나, 같은 계정에 회수 경보가 열려 있으면 부여하지 않는다. 같은 회수 API를 다시 실행해 종결한다(DEC-127).

## 4. 감사 기록

현재 `Slf4jDevAiAuditAdapter`가 남기는 줄: `dev_ai_audit operationId=<uuid> operation=<GRANT|REVOKE|...> accountRef=<32자 hex> outcome=<결과>`.

- 누가: 줄 끝에 `operator=<검증된 AWS 주체 ARN>`을 추가했다(구현됨). 주체가 없는 호출(서비스의 회수·재조정)은 `operator=-`다. 기존 필드 순서는 바꾸지 않았다. CLI는 STS로 확인한 ARN만 기록하고, 형식이 맞지 않는 값은 부여 전에 거부한다.
- 거부 기록: CLI가 주체·설정·환경·기능 플래그를 이유로 막으면 `outcome=DENIED_PRINCIPAL`, `DENIED_CONFIG`, `DENIED_TARGET`, `DENIED_ENVIRONMENT`, `DENIED_FEATURE_OFF` 중 하나를 남긴다. `DENIED_TARGET`은 STS 계정 또는 Aurora·DynamoDB 대상이 SSM에서 읽은 DEV 값과 다를 때다. `DENIED_CONFIG`는 SSM 값을 읽지 못하거나 누락·빈 값이거나 엔드포인트·리전 재지정이 있을 때다.
- 언제: 로그 타임스탬프.
- 어떤 계정: `accountRef`(계정 UUID 소문자 정규형의 SHA-256 앞 32자). 키가 없는 해시라서 후보 UUID를 가진 쪽은 대조할 수 있다. 알려진 한계이며, 이를 막으려고 비밀값을 새로 만들지 않는다.
- 원본 accountId: 로그와 표준 출력 어디에도 쓰지 않는다. 실행 인자는 셸 히스토리에 남을 수 있으므로 운영 세션에서 히스토리를 끄고 실행한다. accountId는 비밀값은 아니지만 식별자이므로 공유 채널에 붙이지 않는다.
- 비밀: nonce, bindSecret, 토큰은 기록하지 않는다.
- 보존 기간과 저장 위치(로그 싱크): 미정. UNKNOWN(runbook §6). Owner 결정이 필요하다.

## 5. 롤백

- 되돌리는 방법: `revoke(accountId)`(기존 경로, 계약 §3.10 회수 순서). 성공으로 보는 결과는 `COMPLETED`, `AURORA_ONLY`, `NO_OP` 셋뿐이다. 예외는 실패다.
- 신규 롤백 명령은 만들지 않는다. 최소 구현 원칙에 맞춘다.
- 숨은 비용: 회수는 `mcpRevokedAfter`를 올린다. 회수 이전에 발급된 MCP 토큰, grant, AS 세션은 모두 죽는다. 사용자는 Bridge로 다시 로그인해야 한다. 부여를 다시 해도 `mcpRevokedAfter`는 낮아지지 않는다(§3.10 재부여).
- 회수가 실패하면 경보가 남는다. 같은 회수를 다시 실행해 종결한다(I3·I4 멱등). 부여를 시도해 덮지 않는다.

## 6. 실행 가능 조건과 Runbook 연결

- 이 설계가 승인되고, 구현 PR이 머지되고, Aurora 자격 컬럼 마이그레이션이 적용된 뒤에만 운영자 절차를 실행한다. 그 전에는 실행하지 않는다.
- 마이그레이션 적용은 환경별 규칙을 따른다. PROD 적용은 Owner 확인 대상이다.
- `dev-ai-access-operator.md`의 §2 절차는 이 진입점이 생긴 뒤에만 쓸 수 있다. §6 "호출 경로"는 Owner 결정 후 갱신한다.
- 이번 문서로 계약을 바꾸지 않는다. 계약 정본은 `harness-foundation-docs`에 그대로 있다.

## 7. 실패 테스트 목록 (구현 PR에서 작성)

아래 목록은 설계 시험 목록이다. "현재 코드" 열은 RPL-447 수정 후 구현 기준이며, 실제 실행 결과는 PR #100 본문에 적는다.

| ID | 테스트 | 기대 결과 | 현재 코드 |
|---|---|---|---|
| T-1 | UUID 형식이 아닌 인자 | 실행 안 함, 종료 코드 2 | 구현됨(`DevAiGrantCommandTest.invalidArgumentsExitWithUsageCodeAndNeverCallAnything`) |
| T-2 | Aurora 행 없음·`SUSPENDED`·`INACTIVE` | `REFUSED`, Aurora·사본 쓰기 0건 | 서비스가 `REFUSED` 처리(락 안 검사) |
| T-3 | 사본 행 없음 | `REFUSED`, DynamoDB 쓰기 0건 | 서비스가 `REFUSED` 처리 |
| T-4 | 양쪽 이미 `GRANTED` | `NO_OP`, version 불변, 쓰기 0건 | 구현됨(M01, 테스트 통과) |
| T-5 | Aurora만 `GRANTED` | 부여 재실행으로 `COMPLETED` | 서비스 경로 있음 |
| T-6 | 미완료 회수(사본 `REVOKED`, 사본 version 앞섬) | `REFUSED`, 부여 없음 | 서비스가 `REFUSED` 처리 |
| T-7 | 사본 쓰기 조건 실패 | `ALERT_MIRROR_NOT_GRANTED`, 자동 재시도 없음(호출 1회) | 서비스 경로 있음 |
| T-8 | 감사 줄 형식 | `operationId`, `operation`, `accountRef`, `outcome`, `operator` 포함. 원본 UUID·토큰·nonce 없음 | 구현됨(`Slf4jDevAiAuditAdapterTest`) |
| T-9 | 기능 OFF 설정에서 CLI 실행 | 빈 없음, 실행 거부(fail-closed) | 구현됨(`DENIED_FEATURE_OFF`) |
| T-10 | 운영 환경 식별자 감지 | 실행 거부 | 구현됨(`dev`만 허용, prod·미설정 거부) |
| T-11 | 종료 코드 | `COMPLETED` 0, `REFUSED`·`ALERT_*` 비0, 예외 비0 | 구현됨(`DevAiGrantCommandTest`) |
| T-12 | 부여 후 회수 후 재부여 | 회수 `mcpRevokedAfter` 상승, 재부여가 낮추지 않음 | 서비스 경로 있음(교차 확인) |
| T-13 | 회수 2단계 실패 | 예외, Aurora 미변경, 성공 반환 없음 | 서비스 경로 있음 |
| T-14 | 같은 계정 부여 병렬 2회 | Aurora version 1회만 증가. 나머지는 no-op 또는 `REFUSED` | 잠금 경로 있음(검증 필요) |
| T-15 | 서비스 이미지 구성 검사 | 서비스 artifact에 CLI main class 없음 | 부분: 루트 `verifyModuleBoundaries`가 app이 CLI 모듈을 구성하지 않고 bootJar가 없음을 검사한다. artifact 내용 검사는 NOT_RUN |
| T-16 | SSM 조회 실패·누락·빈 값(7개 각각) | `DENIED_CONFIG`, STS·부여 호출 0회 | 구현됨(`DevAiGrantCommandTest`) |
| T-17 | SSM 값이 `String`이 아님 | 거부(`DENIED_CONFIG`) | 구현됨(`SsmTrustedParameterSourceTest`) |
| T-18 | SSM 엔드포인트·리전 재지정(환경 변수, 시스템 프로퍼티) | 클라이언트 생성 전 거부, 생성 0회 | 구현됨(`SsmTrustedParameterSourceTest`) |
| T-19 | 같은 이름의 환경 변수·시스템 프로퍼티로 신뢰 값 주입 | 무시. SSM 값만 사용 | 구현됨(`SsmTrustedParameterSourceTest`) |

## 8. Owner 결정 필요

1. 진입 방식: (b) 별도 CLI를 승인할지, (a)를 최소 가드로 쓸지.
   - 추천: (b). 버리는 것은 구성 중복과 로그 싱크 설정 1회다.
2. 실행 주체: 누가 어떤 자격으로 실행하는지. 운영자 인증·인가 계약은 아직 없다(runbook §6, H.3). 개인 계정 자격증명이 아니라 역할 기반 자격을 추천하지만, 정책은 Owner가 정한다. UNKNOWN.
3. 감사 로그 보존 기간과 저장 위치(runbook §6). UNKNOWN.
4. Aurora 자격 컬럼 마이그레이션 적용 시점. PROD 적용은 Owner 확인 대상이다.

## 9. 알려진 한계와 UNKNOWN

- `accountRef`는 키 없는 해시라서 후보 UUID로 대조할 수 있다.
- 부여 2단계가 실패하면 Aurora는 `GRANTED`, 사본은 아님 상태가 남는다. 재조정 경보와 운영자 재실행에 의존한다.
- 배포 상태와 PROD 설정은 확인하지 못했다. UNKNOWN.
- 근거로 읽은 코드: `DevAiAccessService.java`, `IdentityAccountStatusConfiguration.java`(기능 OFF일 때 빈 없음), `Slf4jDevAiAuditAdapter.java`(줄 형식과 `accountRef`). 이 문서를 처음 쓸 때는 `NO_OP`가 없었고, 지금은 있다(ce02122).
- 실행과 테스트 검증 결과는 이 문서가 아니라 PR #100 본문에 적는다. 이 문서에는 검증 결과를 쓰지 않는다.
