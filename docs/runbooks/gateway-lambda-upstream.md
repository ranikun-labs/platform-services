# Gateway → 제품 Lambda 전환 설계 (RPL-646, Draft)

상태: 설계 문서. 코드는 쓰지 않았다. 인증 경계 핵심 구현은 Owner 위임 전까지 시작하지 않는다.
범위: `gateway-app`이 Finance·Carelog 제품 요청을 ECS(기본)나 Lambda 한 곳으로 보내고, 설정 값 하나로 되돌릴 수 있게 하는 방법.
제외: `platform-core`, `document-hub`, Dev AI 경로, Shared AI 직접 Invoke(RPL-536, 다른 대상).

표기: `파일:줄`은 이 저장소(`origin/dev` c6c3858b 기준) 또는 명시한 다른 worktree의 파일이다. 확인하지 못한 항목은 UNKNOWN, 실행하지 않은 확인은 NOT_RUN으로 적는다.

## 0. 결론 요약

- 해결할 문제: 제품 API를 ECS에서 Lambda로 옮길 때 Gateway가 한 번에 한 곳으로만 보내고, 문제가 생기면 설정 하나로 ECS로 돌아갈 수 있어야 한다.
- 추천 호출 방식: Gateway가 인프라의 전용 HTTP API(route별 `AWS_IAM`)를 SigV4로 서명해 호출한다. 직접 Lambda Invoke는 쓰지 않는다.
- 핵심 위험 1: 인프라(HTTP API, payload 1.0)와 Lambda 핸들러(REST v1 이벤트 기대) 형식이 맞는지 아직 확인되지 않았다. 이 확인이 끝나기 전에는 Lambda 모드를 켜지 않는다(6절, 8절 S0).
- 핵심 위험 2: 사용자 `Authorization`(Bearer)이 SigV4 `Authorization`과 충돌한다. 제품 코드가 이 헤더를 실제로 읽는 경로는 게이트웨이 경유 시 도달하지 않는 것으로 보인다(3절). Lambda 모드에서만 이 헤더를 지우고 서명한다.
- 되돌리기: 제품별 설정 값 `ecs`로 바꾸고 Gateway를 재시작한다. 한 요청은 항상 한 곳으로만 간다. 실패 시 다른 쪽으로 재전송하지 않는다.
- Owner 위임 필요: 서명 필터, `Authorization`·외부 헤더 제거, 신뢰 헤더 순서가 들어간 조각(8절). 설정 검증·오류 변환·지표·시간 제한·테스트는 위임 없이 가능하다.

## 1. 추천 호출 방식 1개

**추천: 전용 HTTP API(route별 `AWS_IAM`)를 SigV4로 서명해 HTTP 요청으로 호출한다.**

근거:
- 인프라가 이 진입 방식을 이미 만들었다. 호출 경로는 `호출자 → Gateway(실행 역할) → 전용 HTTP API(route별 AWS_IAM) → alias live → 함수`다 (`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:17`).
- route마다 `authorization_type = "AWS_IAM"`과 정확한 ARN 기반 호출 권한이 있다 (`/home/user/wt/pi-643-product-lambda/modules/product-lambda/main.tf:255-260`, `:263-271`).
- 제품 핸들러는 이미 API Gateway 프록시 이벤트를 받도록 짜여 있다 (`/home/user/wt/fin-637-lambda/src/lambda/kotlin/labs/ranikun/finance/lambda/StreamLambdaHandler.kt:13-16`, `/home/user/wt/care-638-lambda/carelog-be/src/lambda/java/carelog/carelog/lambda/StreamLambdaHandler.java:21-23`).
- Gateway는 이미 Spring Cloud Gateway(WebFlux)의 `NettyRoutingFilter` 앞에서 헤더를 조립하므로, 마지막 단계에서 서명하는 필터를 끼우기 쉽다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:61-62`).

버리는 대안:
- 직접 `InvokeFunction`(Shared AI 방식): Gateway가 API Gateway 이벤트를 직접 만들어야 한다. 그러면 인프라의 route 검증·route별 권한·API 단계의 30초 한도를 Gateway가 우회하게 된다. Shared AI의 직접 Invoke 결정은 다른 대상이며 여기 섞지 않는다 (`/home/user/wt/ps-646-design/docs/poc/RPL-536/phase2/RESULT.md:14`).
- Function URL: 인프라에 없고, 공개되면 호출자가 신뢰 헤더를 위조할 수 있다고 제품 문서가 명시한다 (`/home/user/wt/fin-637-lambda/docs/lambda-runtime.md:46`).
- ALB 직접 연결: 인프라에 없고 제품 문서에서도 지원하지 않는다 (`/home/user/wt/fin-637-lambda/docs/lambda-runtime.md:38`).

차이 표기: "Shared AI용 직접 Invoke"는 Lambda SDK 호출이고, 여기 제안은 HTTP API 경유 SigV4 호출이다. 둘을 같은 설정으로 묶지 않는다.

## 2. 서명 시점, 본문, 자격 증명

### 2.1 서명 순서

서명은 최종 요청이 확정된 뒤 마지막에 한다. 순서:

1. `JwtGlobalFilter`(order -1): 외부 신뢰 헤더 제거, 사용자 JWT 검증, 신뢰 헤더 추가, `X-Gateway-Secret` 설정 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:122`, `:124-139`, `:178-186`, `:219-221`).
2. `FinanceTrustedContextGatewayFilter`(order 0): Finance 봉투 헤더 추가, 사용자 `Authorization`·쿠키 제거 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:97`, `:70-93`).
3. **서명 필터(신규)**: `NettyRoutingFilter.ORDER - 2`에 둔다. `RouteUpstreamUnavailableFilter`가 `ORDER - 1`을 쓰므로 같은 값을 피한다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:62`). Lambda 모드 경로에서만 동작한다.
4. `NettyRoutingFilter`: 서명된 요청을 보낸다.

서명 필터가 하는 일:
- 제품 경로에서 `Authorization`과 `X-Amz-*`(클라이언트가 보낸 것) 를 지운다 (3절).
- `Host`를 API 호스트로 맞추고 `Content-Length`를 다시 계산한다.
- 정규 URI는 `uri.rawPath`(인코딩된 그대로)를 쓴다. `uri.path`(디코딩된 값)로 서명하면 서명 불일치 또는 이중 디코딩 문제가 생긴다. 이미 `UnsafeRequestPathFilter`가 인코딩 표식을 거절한다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/UnsafeRequestPathFilter.kt:33`).

### 2.2 본문 해시와 크기 한도

- SigV4는 본문 해시가 필요하다. 그래서 본문을 메모리에 모은 뒤 SHA-256을 구해야 한다. 스트리밍 전달은 이 설계에서 쓰지 않는다.
- WebFlux 영향: 요청마다 본문이 메모리에 올라간다. 이벤트 루프에서 큰 버퍼를 모으면 지연이 생긴다.
- 추천 한도: 본문 1 MiB. 넘으면 `413`으로 즉시 닫는다. 근거는 제품 요청이 JSON이고 업로드 처리가 코드에서 확인되지 않았다는 점이다(`/home/user/wt/fin-637-lambda/docs/lambda-runtime.md` 한계 절). 1 MiB는 추천 값이며 측정하지 않았다. API Gateway와 Lambda의 실제 payload 상한은 UNKNOWN이다(AWS 문서로 재확인 필요).
- 숨은 비용: 요청당 최대 한도만큼 힙을 쓴다. 동시 요청 수 × 1 MiB가 Gateway 메모리 예산이 된다. Gateway에는 본문 한도 설정이 없다 (`/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml` 전체에 `codec`·`max-in-memory-size` 없음).

### 2.3 자격 증명

- 자격 증명은 ECS 작업 역할에서 받는다(SDK 기본 체인의 컨테이너 자격 증명). 장기 키는 저장소·환경 변수에 두지 않는다.
- 자격 증명 조회는 블로킹 HTTP 호출일 수 있으므로 이벤트 루프에서 하지 않는다. 캐시를 미리 채우고 갱신은 `Schedulers.boundedElastic()`에서 한다.
- 현재 Gateway 의존성에 AWS SDK가 없다 (`/home/user/wt/ps-646-design/gateway-app/build.gradle.kts:28-43`에 `software.amazon` 항목 없음). 서명용 SDK v2 모듈 추가는 새 의존성이다. 정확한 모듈 이름과 버전은 구현 PR에서 확인한다(UNKNOWN in this session).
- 숨은 비용: Gateway 작업 역할에 `execute-api:Invoke`가 생긴다. 이 권한 범위를 route 단위로 좁히는 것이 필수다 (`gateway_invoke_policy_json` output, `/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:18`, `:116`).

## 3. 신뢰 봉투 유지와 `Authorization` 충돌

### 3.1 현재 신뢰 봉투 (유지)

- Carelog: `X-Gateway-Secret`를 `GatewayHeaderAuthFilter`가 검사하고 불일치는 403이다 (`/home/user/wt/care-638-lambda/carelog-be/src/main/java/carelog/carelog/auth/web/GatewayHeaderAuthFilter.java:34-36`). 이 값은 Lambda 모드에서도 계속 보낸다.
- Finance: `X-Finance-Service-Secret`, `X-Finance-Subject` 등을 `FinanceTrustedContextFilter`가 검사한다. 비밀 비교는 상수 시간 비교다 (`/home/user/wt/fin-637-lambda/src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt:64-65`, `:70-72`). Lambda 모드에서도 유지한다(깊이 방어).
- 외부에서 온 신뢰 헤더 제거 목록은 `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:127-136`에 있다. `Authorization`은 이 목록에 없다.

### 3.2 `Authorization` 충돌

- 충돌: API Gateway `AWS_IAM`은 `Authorization: AWS4-HMAC-SHA256 ...`을 요구한다. 사용자 Bearer 토큰을 같은 헤더에 둘 수 없다.
- 제품이 사용자 `Authorization`을 실제로 읽는지 코드로 확인한 결과:
  - Finance: `src/main`과 `src/lambda`에서 `Authorization`·`AUTHORIZATION` 검색 결과가 없다(검색 명령: `grep -rn -E 'Authorization|AUTHORIZATION' src/main src/lambda`, fin-637 worktree, 결과 0건). Finance는 `X-Finance-Subject`로 사용자를 식별한다 (`/home/user/wt/fin-637-lambda/src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt:78`). 게이트웨이도 이 헤더를 제거한다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:77`).
  - Carelog: 읽는 곳은 `/home/user/wt/care-638-lambda/carelog-be/src/main/java/carelog/carelog/auth/web/AuthController.java:57`(로그아웃, `/auth/logout`)뿐이다. 이 컨트롤러는 `context-path: /api/v1`(`/home/user/wt/care-638-lambda/carelog-be/src/main/resources/application.yml:29`, 실제 주소 `/api/v1/auth/logout`)이다. 그런데 게이트웨이는 `/api/v1/auth/**`를 `platform-identity-auth`(order -10, `/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml:83-87`)로 보내므로 Carelog에는 게이트웨이 경유로 닿지 않는다. 다른 ingress가 없는지는 UNKNOWN이다.
  - `/home/user/wt/care-638-lambda/carelog-be/src/main/java/carelog/carelog/auth/web/internal/InternalServiceAuthenticationFilter.java:24`는 `Authorization`을 제거 목록에 넣는다. `/home/user/wt/care-638-lambda/carelog-be/src/main/java/carelog/carelog/user/web/internal/EnrollmentSecurityConfiguration.java:56`은 내부 경로(`/internal/v1/identity/...`)만 읽는데, 게이트웨이는 그 경로를 403으로 막는다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:54-57`, `:201-203`).
- 결정: Lambda 모드 경로에서만 사용자 `Authorization`을 서명 전에 지운다. 사용자 식별은 기존 신뢰 헤더(`X-User-Id`, `X-Finance-Subject`)로만 전달한다. ECS 모드는 바꾸지 않는다(기존 계약 유지).
- 대안과 버리는 이유: 토큰을 다른 헤더(예: 원래 Authorization을 보존하는 커스텀 헤더)로 옮기는 안은 버린다. 토큰이 로그·추적에 남을 위험이 커지고, 읽는 제품 코드도 없기 때문이다.
- 숨은 비용: Lambda 모드와 ECS 모드의 제품 입력이 달라진다(Lambda에서 `Authorization` 없음). 이후 제품이 Bearer를 읽게 되면 이 결정을 다시 봐야 한다.

### 3.3 API Gateway 쪽 신뢰 경계 (잔여 위험)

- Lambda 모드에서는 "IAM 호출자 집합"이 새 신뢰 경계다. `execute-api:Invoke` 권한을 가진 다른 주체가 API를 직접 호출하면 JWT 검사를 건너뛰고 신뢰 헤더를 위조할 수 있다. 이는 `lambda-runtime.md`가 경고한 위험과 같다 (`/home/user/wt/fin-637-lambda/docs/lambda-runtime.md:46-49`).
- 완화: Gateway 역할 정책만 route ARN으로 좁히고, 다른 역할에 `execute-api:Invoke`가 없는지 확인한다. 현재 이 확인은 NOT_CHECKED다.

## 4. 시간 제한과 재시도

### 4.1 시간 제한 순서

`클라이언트 > Gateway > API Gateway 30초 한도 > Lambda > DB`

| 층 | 값 | 근거 | 상태 |
|---|---|---|---|
| 클라이언트 | UNKNOWN(저장소 밖) | 제품 클라이언트 설정은 이 저장소에 없다 | 값 정하기 필요, Gateway보다 길어야 함 |
| Gateway (Lambda 라우트 응답 시간 제한) | 추천 32초 | API Gateway 한도(30초)보다 길게 해서, 한도 초과 504가 API Gateway에서 먼저 나오도록 한다 | 신규 설정, 추천 값 |
| API Gateway 통합 | 29,000 ms | `/home/user/wt/pi-643-product-lambda/modules/product-lambda/main.tf:252`, 한도 30초 (`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:75`) | 인프라 설정 확정 |
| Lambda 함수 | 29초 이하 | `/home/user/wt/pi-643-product-lambda/modules/product-lambda/variables.tf:86-92`, `/home/user/wt/pi-643-product-lambda/modules/product-lambda/main.tf:150` | 인프라 설정 확정 |
| DB | 추천 Lambda 실행 시간보다 짧게 | 연결 획득 제한과 문장 제한이 29초를 넘으면 안 된다 | UNKNOWN(앱 설정 확인 필요) |

참고:
- Gateway의 기본 연결 제한은 Spring Cloud Gateway 기본값이고, 이 저장소에는 설정이 없다 (`/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml` 전체, timeout 키 없음). 기본값 확인은 UNKNOWN이다.
- Aurora 0 ACU에서 깨어나는 데 약 15초가 걸린다고 기록되어 있다 (`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:76`, 측정 안 됨). 이 때문에 29초 안에서 DB 연결이 실패할 수 있다. 측정 전까지 값은 UNKNOWN이다.
- Gateway가 API Gateway보다 먼저 끊으면, 504의 출처가 모호해지고 쓰기 결과도 더 불명확해진다. 그래서 Gateway 값을 30초보다 길게 둔다.

### 4.2 재시도

| 종류 | 기본 정책 | 이유 |
|---|---|---|
| 읽기(GET) | 자동 재시도 없음 | 현재 Gateway에 재시도 필터가 없다 (`/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml:17-92`에 `Retry` 없음). 재시도는 지연과 부하를 키운다 |
| 읽기, 연결 전 실패만 | 최대 1회 허용(추천) | 연결 자체가 안 된 경우는 요청이 제품에 닿지 않았다. 이미 `RouteUpstreamUnavailableFilter`가 연결 실패만 골라낸다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:98-110`) |
| 쓰기(POST·PATCH·DELETE) | 자동 재전송 금지 | 결과가 불명확하면 제품이 이미 처리했을 수 있다. `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:30-31`도 읽기 시간 초과 재시도를 막는다 |
| 쓰기, 멱등 키가 있는 경우 | 클라이언트가 같은 키로 다시 요청 | 기존 계약 재사용. Carelog는 `carelog-idempotency-v1`(`care-638` worktree `/home/user/wt/care-638-lambda/docs/contracts/carelog-idempotency-v1.md`, 미병합), Finance는 `journal-filter-and-retrospective-v1`의 `Idempotency-Key`(`fin-637` worktree, 미병합) |

- 미병합 계약 문서는 `origin/dev`에 없다. 구현 PR 전에 병합 상태를 확인한다(UNKNOWN in this session).
- 한 요청을 ECS와 Lambda에 동시에 보내거나, Lambda 실패 후 ECS로 재전송하지 않는다(5절).

## 5. 제품별 전환 설정

### 5.1 설정 키와 기본값 (추천 1개)

- 키: `platform.gateway.product-upstream.finance` 와 `...carelog`, 값은 `ecs` 또는 `lambda`. 환경 변수 이름은 구현 PR에서 정한다.
- 값이 없으면: `ecs`. 현재 동작과 같다.
- 값이 틀리면(예: `lamda`): 시작 실패. 근거: `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt:17-19`가 이미 설정 누락을 `require`로 시작 실패시킨다. 틀린 값을 조용히 ECS로 바꾸면 전환 의도가 사라진다.
- 추천 이유: 없음은 안전한 기본값, 틀림은 명시적 실패. 버리는 것: 틀린 값도 ECS로 두는 방식(조용한 실패가 되어 운영자가 놓친다).
- Lambda 모드인데 서명 필터 빈이 없거나 API 주소가 비어 있으면 시작 실패(추가 조건).

### 5.2 한 요청이 두 곳으로 가지 않는 방법

- 제품 route 하나는 시작 시 한 번 만든다. 지금도 `financeRouteLocator`가 uri 하나로 route를 만든다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt:21-27`). 설정을 읽어 uri를 ECS 주소 또는 API 주소 하나로 고른다.
- 런타임 폴백 없음: Lambda 호출이 실패하면 502·503·504로 응답하고 ECS로 다시 보내지 않는다.
- 검증 테스트: 각 제품 route의 대상이 정확히 하나인지 확인하는 테스트(8절 S5).

### 5.3 되돌리기 절차

1. Gateway 설정을 `ecs`로 바꾸고 배포(재시작)한다. route는 시작 시 만들어지므로 재시작이 필요하다.
2. 재시작 중 진행 중이던 요청: 재시작이 연결을 끊으면 쓰기 결과는 불명확하다. 자동 재전송은 하지 않고, 클라이언트가 멱등 키로 다시 요청한다(4.2).
   - Spring Boot의 `server.shutdown`은 설정이 없어 기본값을 따른다(UNKNOWN, 기본값 확인 필요). 추천: `server.shutdown: graceful`과 드레이닝 시간을 함께 둔다(구현 PR에서 설정).
3. 인프라 쪽은 별도로 되돌린다: alias를 이전 게시 버전으로 되돌린다(`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:66-68`).
4. `enabled = false`로 함수·API·로그 그룹을 지우는 것은 1~2단계가 끝난 뒤에만 한다. 로그 그룹 보존 방식은 Owner 미정이다(`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:70`). 이 설계는 로그 그룹 삭제를 되돌리기 절차에 넣지 않는다.
5. ECS 복귀 확인: ECS 서비스가 살아 있는지 확인한다(`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:71`).

## 6. 오류 변환, 지표, WAKE 경로

### 6.1 오류 변환 (추천)

| 원인 | 클라이언트 응답 | 근거·이유 |
|---|---|---|
| API Gateway `403`(서명 실패, route 권한 없음) | `502 upstream_auth_failed` | 설정 오류다. 클라이언트에 403을 주면 Gateway 자체 403(내부 경로·Finance 경로 거절, `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:55`, `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:60`)과 구분이 안 된다 |
| API Gateway `429`(스로틀·동시성 한도) | `503 upstream_throttled` + `Retry-After: 1`(추천) | 기존 `429`는 OAuth 제한 응답에 쓰인다(`/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml:24-30`). 제품 과부하를 같은 코드로 주면 혼동된다. 숨은 비용: 클라이언트가 재시도 간격을 따로 판단해야 한다 |
| Lambda 함수 오류(API Gateway `502`) | `502 upstream_error` | 제품 내부 오류 |
| API Gateway 통합 시간 초과(`504`) | `504 upstream_timeout` | 기존 `PlatformTimeoutClassifier`가 시간 초과로 센다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/HttpFailureMetricsWebFilter.kt:27-28`) |
| 연결 실패(Lambda 모드) | 제품 마커 없는 `503` | 아래 6.2 |

- API Gateway 응답의 세부 코드·본문 형식은 AWS 문서로 재확인 필요(UNKNOWN in this session).

### 6.2 WAKE 경로가 Lambda 모드에서 불필요한 이유

- 현재 DEV에서 `RouteUpstreamUnavailableFilter`는 제품 헤더 `X-Ranikun-Upstream-Unavailable`을 달고, DEV Worker가 이를 보고 ECS를 깨운다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:27`, `:39-43`, `:55`).
- Lambda 모드에는 깨울 ECS가 없다. 마커를 달면 불필요한 깨우기가 일어난다.
- 설계: Lambda 모드 라우트에는 제품 마커를 달지 않는다. 마커 대상은 `ecs` 모드 라우트로 한정한다. 현재는 route id로 제품을 고른다(`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:74-77`, `:89-92`), 그래서 이 조건을 추가해야 한다.
- Aurora 깨우기 지연(약 15초, 4.1)은 Lambda 쪽 문제다. Gateway의 WAKE와는 별개다.
- 숨은 비용: DEV Worker가 마커를 기대하는 다른 로직은 이 저장소 밖에 있다(UNKNOWN). 구현 전에 확인한다.

### 6.3 지표 (개인정보 없음)

- 기존 카운터 `platform.http.server.timeouts`를 재사용한다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/HttpFailureMetricsWebFilter.kt:19`).
- 추가 카운터 이름(안): `platform.upstream.requests`. 태그는 `product`(finance|carelog), `upstream`(ecs|lambda), `outcome`(2xx|4xx|5xx|timeout|connect), 상태 코드 묶음만 쓴다.
- 금지: 경로 값(예: `journalId`), 사용자·계정 ID, 토큰, IP, 본문. 경로 템플릿도 쓰지 않는다(카디널리티와 식별자 노출 방지).

## 7. 경로 계약 (코드로 재확인)

| 제품 | 클라이언트 주소 | Gateway 처리 | 제품이 받는 주소 | 근거 |
|---|---|---|---|---|
| Finance | `/api/finance/...` | `stripPrefix(1)` | `/finance/...` | `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt:23-24`, 제품 문서 `/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:26` |
| Carelog | `/api/v1/...` | 그대로 전달(`Path=/api/**`) | `/api/v1/...` | `/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml:88-92`, `/home/user/wt/care-638-lambda/carelog-be/src/main/resources/application.yml:29`, `/home/user/wt/care-638-lambda/carelog-be/src/lambda/java/carelog/carelog/lambda/StreamLambdaHandler.java:49`(라이브러리가 `/api/v1` 제거, 주석 `:23-24`) |

- Finance trusted context 라우트 집합은 `FinanceTrustedContextWire`가 허용 목록으로 고정한다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:189-193`).
- 정규화되지 않은 경로는 Gateway에서도 거절한다:
  - 점 세그먼트, 인코딩 표식(`%2e`, `%2f`, `%5c`, `%3b`, `%25`), `;`, `\`는 `400`이다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/UnsafeRequestPathFilter.kt:23-25`, `:33`, `:38`).
  - Finance에서 `path != rawPath`이면 `403`이다 (`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:59-61`, wire `:193`).
- Lambda 측도 같은 규칙을 가진다: 인프라는 `route_path_prefix`(`/finance/`, `/api/v1/`)와 `internal` 세그먼트를 거절한다 (`/home/user/wt/pi-643-product-lambda/modules/product-lambda/variables.tf:200-205`, `/home/user/wt/pi-643-product-lambda/modules/product-lambda/main.tf:183-188`), Carelog 핸들러는 `/api/v1`이 아니면 `404`다 (`/home/user/wt/care-638-lambda/carelog-be/src/lambda/java/carelog/carelog/lambda/ApiPrefixBoundary.java:17`).
- 서명 정규 URI는 `rawPath`를 쓴다(2.1). 그래서 이 경로 계약이 서명 전후에 같다.

## 8. 구현 조각과 Owner 위임

| 조각 | 내용 | 시험 | Owner 위임 |
|---|---|---|---|
| S0 (선행, 인프라·검증) | HTTP API payload 1.0 이벤트가 제품 핸들러가 기대하는 형식(`multiValueHeaders` 포함 여부)을 실제 호출로 확인. 어긋나면 인프라를 REST API로 바꾸거나 핸들러를 맞춘다 | 실제 호출 시험(NOT_RUN) | 인프라 변경은 별도 Owner 승인 |
| S1 | 제품별 `product-upstream` 설정, 값 검증(틀리면 시작 실패), 기본 `ecs` | 값 없음·잘못된 값·lambda인데 서명 빈 없음 시작 실패 | 위임 불필요 |
| S2 | 오류 변환(403→502, 429→503, 502, 504)과 지표 태그 | 상태 매핑 단위 시험, 지표에 경로·ID 없음 시험 | 위임 불필요 |
| S3 | 시간 제한(라우트 응답 32초), 본문 1 MiB 상한 | 시간 초과 시 504 매핑, 1 MiB 초과 413 | 위임 불필요(본문 버퍼링 자체는 S4와 함께 검토) |
| S4 | **서명 필터**: 자격 증명 캐시, SigV4 서명, 본문 해시, `rawPath` 서명 | 서명 값 고정 시험(알려진 입력), 자격 증명 실패 시 502, 이벤트 루프 블로킹 없음 | **Owner 위임 필요** |
| S5 | Lambda 모드 route 대상 선택(제품당 하나), 마커 제외 | 각 제품 route 대상 정확히 1개, Dev AI·platform route 불변 | 위임 불필요(대상 선택만, 신뢰 헤더 무관) |
| S6 | **`Authorization`·`X-Amz-*` 제거와 신뢰 헤더 순서** | Lambda 모드에서 사용자 `Authorization` 미전달, 외부 `X-Amz-*` 제거, ECS 모드 회귀 없음 | **Owner 위임 필요** |
| S7 | 되돌리기 문서화와 `server.shutdown` 설정 | 재시작 시 드레이닝 시험(NOT_RUN) | 위임 불필요 |
| S8 (운영 상태) | Gateway 역할에 `gateway_invoke_policy_json` 연결, 실제 전환 | 제품 경로 하나씩 점진 전환 | **Owner 승인**(인프라 상태 변경) |

- 위임 필요 조각(S4, S6)은 인증 경계 핵심이다. Owner 위임 없이 시작하지 않는다.
- S0은 전환 전 필수다. 확인 전에는 S4 이후를 켜지 않는다.

## 9. Dev AI 영향 0 확인

- 근거: DEV Dev AI 경로는 platform-infra의 identity-lambda API에 route를 하나씩 등록하고, CORS도 identity Lambda가 처리한다고 기록되어 있다 (`/home/user/wt/ps-646-design/docs/runbooks/dev-ai-auth-config.md:86`, `:147`). 그래서 Dev AI는 이 Gateway 앱을 거치지 않는 것으로 보인다. 다만 DEV 배포 구성(platform-infra)은 이 저장소에서 확인하지 못했다(UNKNOWN).
- 게이트웨이 내부 근거: Dev AI 경로는 `/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml`의 제품 route에 없다. `/api/v1/auth/**`는 `platform-identity-auth`(Platform Core)로 간다(`/home/user/wt/ps-646-design/gateway-app/src/main/resources/application.yml:83-87`). gateway-app의 Dev AI 관련 코드는 CORS 설정뿐이다(`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/DevAiCorsConfiguration.kt`, `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/GatewayConfig.kt:19`).
- Lambda 모드는 `finance-be`와 `carelog-be` 두 route id에만 적용한다(S5). 따라서 Dev AI와 Platform Core route는 바뀌지 않는다.
- 확인 방법:
  1. 시험: 전체 route id 집합과 각 route의 대상 목록을 고정하는 테스트. Lambda 모드 설정을 켜도 `carelog-registration`, `finance-reference-*`, `kakao-oauth-*`, `platform-identity-auth`의 대상이 그대로인지 본다. `/home/user/wt/ps-646-design/gateway-app/src/test/kotlin/com/ranikunlabs/platform/gateway/route/GatewayRouteContractTest.kt:40-57`의 순서 검사를 확장한다.
  2. 검색: `rg -n "dev-ai|devai" gateway-app/src/main` 결과가 CORS 설정(`/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/DevAiCorsConfiguration.kt`, `/home/user/wt/ps-646-design/gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/GatewayConfig.kt`) 외에 없는지 본다.
  3. DEV 배포: identity-lambda API의 Dev AI route 목록이 Gateway 설정과 무관한지 platform-infra에서 확인한다(NOT_RUN).
- Shared AI 직접 Invoke(RPL-536)는 별도 경로이며 이 변경의 영향을 받지 않는다.

## 10. 확인하지 못한 것 (UNKNOWN / NOT_RUN)

- UNKNOWN: HTTP API payload 1.0 이벤트에 `multiValueHeaders`가 있는지, API Gateway가 SigV4 `Authorization`을 이벤트에 그대로 넘기는지. 제품 핸들러와 제품 문서는 REST v1 이벤트를 전제한다(`/home/user/wt/fin-637-lambda/docs/lambda-runtime.md:9`, `:38`, `:49`). 인프라는 HTTP API 1.0을 쓴다(`/home/user/wt/pi-643-product-lambda/modules/product-lambda/main.tf:245-252`). **이 불일치가 가장 큰 차단 요인이다.** (S0, NOT_RUN)
- UNKNOWN: API Gateway와 Lambda의 실제 payload 상한, API Gateway 오류 응답 형식(AWS 문서로 재확인 필요).
- UNKNOWN: Spring Cloud Gateway 기본 연결 제한, Spring Boot `server.shutdown` 기본값(이 저장소에 설정 없음).
- UNKNOWN: 클라이언트 시간 제한 값, DB 연결 획득 제한과 문장 제한 값(제품 앱 설정 확인 필요).
- UNKNOWN: Aurora 깨우기 시간 측정값(`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:76`, 측정 안 함).
- UNKNOWN: Lambda용 권한 경계 정책 ARN(`/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:98`, NOT_CHECKED). `execute-api:Invoke`를 가진 다른 주체(NOT_CHECKED).
- UNKNOWN: DEV AI 경로의 배포 구성(platform-infra), DEV Worker의 WAKE 로직(이 저장소 밖).
- UNKNOWN: Carelog `/api/v1/auth/logout`에 게이트웨이 외의 ingress가 있는지.
- NOT_RUN: `./gradlew` 시험과 서명 값 시험. 이번 작업은 문서만 만들어 빌드·시험을 실행하지 않았다.
- NOT_MEASURED: 비용(API Gateway 호출당, Lambda 실행당, VPC 엔드포인트 고정비, `/home/user/wt/pi-643-product-lambda/docs/product-lambda.md:103`, `:121`).
- 미병합 참조: Carelog 멱등 계약과 Finance 계약 문서는 다른 worktree에 있고 `origin/dev`에 없다.

## 11. 검증 (이번 변경)

- 변경 파일: 이 문서 한 개만 추가한다. 코드, 설정, 다른 문서는 바꾸지 않는다.
- 파일 경로와 줄 번호는 작성 시점의 `origin/dev`와 명시한 worktree에서 확인했다. 최종 링크 확인 결과는 보고에 적는다.
- 실행하지 않은 것: Gradle 시험, 실제 AWS 호출, 배포.
