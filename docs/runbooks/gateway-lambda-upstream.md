# Gateway → 제품 Lambda 전환 설계 (RPL-646, Draft)

상태: 설계 문서. 코드는 쓰지 않았다. 인증 경계 핵심 구현은 Owner 위임 전까지 시작하지 않는다.
범위: Gateway가 Finance·Carelog 제품 요청을 ECS(기본) 또는 Lambda 한 곳으로 보내고, 설정 값 하나로 되돌릴 수 있게 하는 방법.
제외: platform-core, document-hub, Dev AI 경로, Shared AI 직접 Invoke(다른 대상).

## 표기

근거 경로는 저장소 상대 경로로 적는다. 기준 커밋은 아래와 같다.

| 약호 | 저장소·커밋 |
|---|---|
| [PS] | platform-services, origin/dev `c6c3858b` (이 설계 문서가 있는 저장소) |
| [FIN] | Finance 백엔드, 기능 브랜치 커밋 `abb5c45` |
| [CARE] | Carelog 백엔드, 기능 브랜치 커밋 `71d2331` |
| [CARE-DEV] | Carelog 백엔드, origin/dev `b7ccf40` |
| [INFRA] | 제품 Lambda 인프라, 기능 브랜치 커밋 `aca0319` |

확인하지 못한 항목은 UNKNOWN, 실행하지 않은 확인은 NOT_RUN, 측정하지 않은 값은 NOT_MEASURED로 적는다.
AWS 공식 문서 본문은 이 세션에서 열지 못했다. AWS 동작에 대한 주장은 모두 "AWS 문서 확인 필요"로 둔다.

## 0. 결론 요약

- 해결할 문제: 제품 API를 ECS에서 Lambda로 옮길 때 Gateway가 한 요청을 한 곳으로만 보내고, 설정 하나로 ECS로 되돌릴 수 있어야 한다.
- 추천 호출 방식: Gateway가 인프라의 전용 HTTP API(route별 `AWS_IAM`)를 SigV4로 서명해 호출한다. 직접 Lambda Invoke는 쓰지 않는다.
- 차단 1 (이벤트 형식): 인프라는 HTTP API payload 1.0을 쓰고 [INFRA] `modules/product-lambda/main.tf:245-252`, 제품 핸들러는 REST v1 프록시 이벤트를 전제한다 [FIN] `docs/lambda-runtime.md:9`, [CARE] `src/lambda/java/carelog/carelog/lambda/StreamLambdaHandler.java:21-23`. AWS 문서는 payload 1.0 이벤트에 `headers`와 `multiValueHeaders`가 모두 있다고 밝힌다. 그러나 제품 핸들러의 v1 모델이 이를 그대로 읽는지는 실측 전까지 확정하지 않는다 (4절). 실측(S0) 전에는 Lambda 모드를 켜지 않는다.
- 차단 2 (Authorization): 사용자 Bearer와 SigV4 `Authorization`이 같은 헤더를 쓴다. Finance는 `authorization` 헤더가 있으면 거절한다 [FIN] `src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt:206`. 따라서 Lambda 입구에서 SigV4 `Authorization`을 걷어내는 처리가 필요하다 (3절). 이 처리는 Owner 위임 조각이다.
- 차단 3 (쓰기 저장소): ECS와 Lambda가 같은 멱등 저장소를 쓴다는 근거가 아직 없다. 확인 전에는 쓰기 경로를 Lambda로 옮기지 않는다 (6절).
- 되돌리기: 제품별 설정을 `ecs`로 바꾸고 재시작한다. 롤링 중에는 인스턴스마다 경로가 다를 수 있으므로, 진행 중 쓰기를 확인한 뒤에 전환을 완료한다 (7절).
- Owner 위임 필요 조각: 서명 필터, 헤더 정리와 Authorization 처리, 본문 버퍼링, 종료·드레이닝 설정 (9절).

## 1. 추천 호출 방식 1개

**추천: 전용 HTTP API(route별 `AWS_IAM`)를 SigV4로 서명해 HTTP 요청으로 호출한다.**

근거:
- 인프라가 이 진입 방식을 이미 만들었다. 호출 경로는 `호출자 → Gateway(실행 역할) → 전용 HTTP API(route별 AWS_IAM) → alias live → 함수`다 [INFRA] `docs/product-lambda.md:17`.
- route마다 `authorization_type = "AWS_IAM"`과 정확한 ARN 기반 호출 권한이 있다 [INFRA] `modules/product-lambda/main.tf:255-260`, `:263-271`.
- Gateway는 `NettyRoutingFilter` 앞에서 헤더를 조립하므로, 마지막 단계에 서명 필터를 두기 쉽다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:61-62`.

버리는 대안:
- 직접 `InvokeFunction`(Shared AI 방식): Gateway가 API Gateway 이벤트를 직접 만들어야 한다. 그러면 인프라의 route 검증, route별 권한, API 단계 한도를 Gateway가 우회한다. Shared AI의 직접 Invoke 결정은 별개 대상이다 [PS] `docs/poc/RPL-536/phase2/RESULT.md:14`.
- Function URL: 인프라에 없고, 공개되면 호출자가 신뢰 헤더를 위조할 수 있다고 제품 문서가 명시한다 [FIN] `docs/lambda-runtime.md:46`.
- ALB 직접 연결: 인프라에 없고 제품 문서도 지원하지 않는다 [FIN] `docs/lambda-runtime.md:38`.

## 2. 서명 시점, 서명 대상, 본문, 자격 증명

### 2.1 서명 순서

1. `JwtGlobalFilter`(order -1): 외부 신뢰 헤더 제거, 사용자 JWT 검증, 신뢰 헤더 추가, `X-Gateway-Secret` 설정 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:122`, `:124-139`, `:178-186`, `:219-221`.
2. `FinanceTrustedContextGatewayFilter`(order 0): Finance 봉투 헤더 추가, 사용자 `Authorization`·쿠키 제거 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:97`, `:70-93`.
3. 서명 필터(신규, Lambda 모드에서만 동작): `NettyRoutingFilter.ORDER - 2`. `RouteUpstreamUnavailableFilter`가 `ORDER - 1`을 쓰므로 같은 값을 피한다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:62`.
4. `NettyRoutingFilter`: 서명된 요청을 보낸다.

### 2.2 서명 대상 헤더 (명시 목록)

서명 필터는 전송 직전 요청에 대해 아래 헤더를 `SignedHeaders`에 넣는다.

- AWS 필수: `host`, `x-amz-date`, `x-amz-content-sha256`, 그리고 ECS 작업 역할의 세션 토큰이 있으면 `x-amz-security-token`.
- 신뢰 헤더 전부: `x-user-id`, `x-organization-id`, `x-role`, `x-public-id`, `x-gateway-secret`, 그리고 Finance 봉투 `x-finance-context-version`, `x-finance-service-id`, `x-finance-service-secret`, `x-finance-audience`, `x-finance-subject`.
- 제품이 읽는 일반 헤더: `content-type`, `accept` 등 요청 본문 해석에 쓰는 헤더.
- 서명에서 뺀다: `authorization`(서명 값 자체), `connection` 등 홉 단위 헤더.

시험 (S4에 포함):
- 서명 후 신뢰 헤더 한 개라도 바꾸면 검증이 거절된다.
- `host`를 다른 값으로 바꿔도 같은 서명이 나오지 않는다.
- 위 목록에 없는 헤더를 추가하는 경우는 서명 목록에 들어가지 않으므로, 이 목록 밖 헤더를 제품이 신뢰하면 안 된다는 규칙을 문서와 시험으로 고정한다.

한계: 서명은 API Gateway가 route 인증에 쓴다. 제품 Lambda가 서명을 다시 검증하지는 않는다. 그래서 Lambda 쪽 신뢰는 (a) API Gateway의 route 인증과 호출 권한, (b) 제품의 비밀 헤더 검사(`X-Gateway-Secret`, `X-Finance-Service-Secret`)에 기대고, 서명 목록은 그 사이 변조를 줄이는 보조 장치다.

### 2.3 외부 `X-Forwarded-*`, `Forwarded` 처리

- Lambda 모드 경로에서는 클라이언트가 보낸 `Forwarded`와 `X-Forwarded-*`를 서명 전에 모두 제거한다.
- Gateway는 제품 Lambda 경로에 이 헤더를 새로 만들지 않는다. 클라이언트 주소는 제품에 전달하지 않는다.
- 근거: 기존 클라이언트 주소 판정은 OAuth 경로에만 있고 신뢰 홉 수를 설정으로 받는다 [PS] `gateway-app/src/main/resources/application.yml:126`. 제품 경로가 이 값을 따르면 안 된다.

### 2.4 본문 해시, 크기 한도, WebFlux 영향

- SigV4는 본문 해시가 필요하므로 본문을 메모리에 모은 뒤 SHA-256을 구한다. 스트리밍 전달은 쓰지 않는다.
- 추천 한도: 1 MiB. 넘으면 `413`으로 닫는다. 근거: 제품 요청은 JSON이고 업로드 처리가 코드에서 확인되지 않았다 [FIN] `docs/lambda-runtime.md` 한계 절. 1 MiB는 추천값이며 측정하지 않았다.
- WebFlux 영향: 요청마다 최대 한도만큼 힙을 쓴다. 동시 요청 수 × 1 MiB가 메모리 예산이다. Gateway에는 본문 한도 설정이 없다 [PS] `gateway-app/src/main/resources/application.yml`.
- 본문 상한은 AWS HTTP API 본문 상한 10 MB보다 낮게 둔다 [AWS: http-api-quotas]. 1 MiB는 그 안이다. Lambda 동기 호출의 본문 한도는 별도로 확인이 필요하다(UNKNOWN).
- 헤더 크기 규칙: 요청 줄과 헤더의 합계는 10,240바이트를 넘을 수 없다 [AWS: http-api-quotas]. Gateway는 서명, `X-Amz-Security-Token`, 신뢰 헤더를 더한 최종 크기를 계산해 보낸다. 넘으면 전송하지 않고 `431 request_headers_too_large`로 거절한다. 이 계산은 클라이언트 헤더가 원인인지 Gateway가 더한 헤더가 원인인지 구분하지 않으므로, 두 경우 모두 지표 `reason=header_limit`으로 기록한다. 지표에는 헤더 값을 넣지 않는다.
- 이 항목은 Owner 위임 조각(S4)에 속한다 (9절).

### 2.5 자격 증명

- ECS 작업 역할에서 받는다(SDK 기본 체인의 컨테이너 자격 증명). 장기 키를 저장소나 환경 변수에 두지 않는다.
- 자격 증명 조회는 블로킹 호출일 수 있으므로 이벤트 루프에서 하지 않는다. 미리 채우고 갱신은 `Schedulers.boundedElastic()`에서 한다.
- Gateway 의존성에 AWS SDK가 없다 [PS] `gateway-app/build.gradle.kts:28-43`. 서명 모듈 추가는 새 의존성이다. 모듈 이름과 버전은 구현 PR에서 확인한다(UNKNOWN).
- 숨은 비용: Gateway 작업 역할에 `execute-api:Invoke`가 생긴다. route 단위로 좁혀야 한다 [INFRA] `docs/product-lambda.md:18`, `:116`.

## 3. 신뢰 봉투 유지와 `Authorization` 처리

### 3.1 현재 신뢰 봉투 (유지)

- Carelog: `X-Gateway-Secret`를 `GatewayHeaderAuthFilter`가 검사하고 불일치는 403이다 [CARE] `carelog-be/src/main/java/carelog/carelog/auth/web/GatewayHeaderAuthFilter.java:34-36`.
- Finance: `X-Finance-Service-Secret`, `X-Finance-Subject` 등을 `FinanceTrustedContextFilter`가 검사한다. 비밀 비교는 상수 시간 비교다 [FIN] `src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt:64-65`, `:70-72`.
- 외부에서 온 신뢰 헤더 제거 목록은 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:127-136`에 있다. `Authorization`은 이 목록에 없다.

### 3.2 `Authorization` 충돌과 재확인 결과

재확인 방법: 대소문자 무시(`grep -rni`)로 제품 소스와 Gateway 소스를 다시 검색했다.

- Finance: 금지 헤더 집합에 `authorization`, `cookie`가 있다 [FIN] `src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt:205-212`. 이 헤더가 있으면 Finance는 요청을 거절한다. 검색 결과 Finance 소스의 `authorization` 사용은 이 한 곳뿐이다. 이전 설계의 "0건"은 대소문자를 구분한 검색 결과였으므로 틀렸다. 정정한다.
- Carelog: 일반 경로에서 `Authorization`을 금지하지 않는다. 읽는 곳은 `AuthController.java:57`(`/api/v1/auth/logout`)이다. 게이트웨이는 `/api/v1/auth/**`를 Platform Core로 보내므로(라우트 순서, [PS] `gateway-app/src/main/resources/application.yml:83-87`) 게이트웨이 경유로는 닿지 않는다. 다른 ingress 유무는 UNKNOWN이다. 내부 등록 경로 `EnrollmentSecurityConfiguration.java:56`과 `InternalServiceAuthenticationFilter.java:24`도 게이트웨이 경유 대상이 아니다.
- Gateway: 사용자 `Authorization`은 JWT 검증에만 쓰고(`JwtGlobalFilter.kt:73-79`), 제품 경로 전달 전에 Finance에서는 제거한다(`FinanceTrustedContextGatewayFilter.kt:77`).

확정하지 못한 점 (UNKNOWN, S0에서 실측):
- API Gateway가 SigV4 `Authorization` 헤더를 Lambda 이벤트에 그대로 넘기는지. AWS 문서는 이를 명시하지 않는다. `Authorization`은 매개변수 매핑의 예약 헤더라 매핑으로 지울 수 없다 [AWS: http-api-parameter-mapping].
- `requestContext.identity`의 IAM 필드가 채워지는지 [AWS: http-api-develop-integrations-lambda].
- 근거 출처: 위 AWS 문서 항목은 코디네이터가 확인해 보고한 내용이다. 이 작성자는 AWS 문서 본문을 직접 열어 확인하지 않았다.

추천 1개 (넘어온다는 전제, Owner 위임 조각. 넘어오지 않으면 이 절은 적용되지 않는다):
- Lambda 입구(제품 핸들러 진입 직후, 다른 필터보다 먼저)에서 다음 순서로 처리한다.
  1. 이벤트의 `requestContext.identity`에 IAM 신원 필드(`accessKey`, `accountId`, `caller`, `userArn` 중 하나 이상)가 채워져 있는지 확인한다. 비어 있거나 없으면 403으로 거절한다. AWS 문서는 IAM 요청에서 이 필드가 채워지는지 명시하지 않았으므로 S0에서 실측한다.
  2. IAM 신원이 확인된 요청에 한해서만, `Authorization` 값이 `AWS4-HMAC-SHA256`으로 시작하는 헤더를 제거한다. 이 헤더는 매핑으로 지울 수 없는 예약 헤더이므로 입구 코드에서 지운다.
  3. 그 밖의 `Authorization`(사용자 Bearer 포함)은 제거하지 않고 거절한다. 즉 Finance의 현재 금지 규칙을 그대로 둔다.
- 근거: Gateway가 사용자 Bearer를 서명 전에 지우므로 정상 요청에는 사용자 Bearer가 없다. 입구에서 IAM 확인이 된 SigV4 헤더만 지우면, IAM 없이 들어온 요청은 여전히 닫힌다.
- 버리는 대안: 원래 Bearer를 별도 헤더로 옮기는 안. 토큰이 로그와 추적에 남을 위험이 크고, 제품이 읽지 않는다.
- 숨은 비용: 입구 처리는 제품 쪽 변경이다. 두 제품 핸들러에 같은 처리를 둬야 한다.

### 3.3 API Gateway 쪽 신뢰 경계 (잔여 위험)

- Lambda 모드에서는 "IAM 호출자 집합"이 새 신뢰 경계다. `execute-api:Invoke` 권한을 가진 다른 주체가 API를 직접 부르면 JWT 검사를 건너뛰고 신뢰 헤더를 위조할 수 있다. 제품 문서가 이 위험을 경고한다 [FIN] `docs/lambda-runtime.md:46-49`.
- 완화: Gateway 역할 정책을 route ARN으로 좁히고, 다른 역할에 `execute-api:Invoke`가 없는지 확인한다. 현재 NOT_CHECKED다.

## 4. 이벤트 형식 (payload 1.0 대 REST v1)

확인한 사실:
- 인프라는 HTTP API를 만들고 integration의 `payload_format_version = "1.0"`을 쓴다 [INFRA] `modules/product-lambda/main.tf:229`, `:245-252`.
- 두 제품 핸들러는 프록시 이벤트를 `AwsProxyRequest` 타입으로 받는다 [CARE] `src/lambda/java/carelog/carelog/lambda/StreamLambdaHandler.java:54-59`, [FIN] `src/lambda/kotlin/labs/ranikun/finance/lambda/StreamLambdaHandler.kt:27-31`. 제품 문서는 HTTP API(payload 2.0)를 지원하지 않고 REST v1만 받는다고 적었다 [FIN] `docs/lambda-runtime.md:38`.
- 라이브러리 3.0.6 jar에는 `AwsProxyRequest`(v1 모델)와 `HttpApiV2ProxyRequest`(v2 모델)가 함께 있다. 확인 방법: 로컬 Gradle 캐시의 `aws-serverless-java-container-core-3.0.6.jar` 클래스 목록.
- Finance 문서는 Lambda 이벤트에 `multiValueHeaders`가 있어야 헤더 봉투를 읽을 수 있고, 없으면 필터가 닫힌 상태(403)가 된다고 적는다 [FIN] `docs/lambda-runtime.md:49`.

판단:
- payload 1.0 이벤트를 v1 모델이 그대로 읽는지, `multiValueHeaders`가 채워지는지는 이 세션에서 확정하지 못했다(UNKNOWN). 라이브러리 소스나 실행 시험은 하지 않았다.
- AWS 문서 확인 사항(코디네이터 보고, 이 작성자가 직접 열어 확인하지 않음): payload 1.0 이벤트에는 `headers`와 `multiValueHeaders`가 모두 있고, 헤더 이름은 소문자다 [AWS: http-api-develop-integrations-lambda]. HTTP API 통합 시간 상한 30초는 바꿀 수 없다 [AWS: http-api-quotas]. 본문 상한 10 MB, 요청 줄과 헤더 합계 10,240바이트 [AWS: http-api-quotas].
- 추천 1개: 현재 HTTP API + payload 1.0을 유지하고 S0에서 실측한다. 실측 항목은 (a) 제품 핸들러의 v1 모델이 payload 1.0 이벤트를 읽는지, (b) `multiValueHeaders`가 채워지는지, (c) IAM 요청에서 `requestContext.identity` 필드가 채워지는지, (d) SigV4 `Authorization`이 전달되는지다.
- 실측이 실패할 때만 대안을 검토한다. 대안은 REST API(v1 이벤트)로 교체하는 안이다. 이 교체는 인프라 변경이므로 별도 Owner 승인이다.
- S0 실측 전에는 Lambda 모드를 켜지 않는다.

## 5. 시간 제한, 재시도, 504 후 처리

### 5.1 시간 제한 순서

`클라이언트 > Gateway > API Gateway 한도(30초) > Lambda > DB`

| 층 | 값 | 근거 | 상태 |
|---|---|---|---|
| 클라이언트 | UNKNOWN (저장소 밖) | 이 저장소에 클라이언트 설정이 없다 | Gateway보다 길어야 함 |
| Gateway (Lambda 라우트 응답 제한) | 추천 32초 | API Gateway 한도보다 길어야 504가 API Gateway에서 먼저 나온다 | 신규 설정, 추천값 |
| API Gateway 통합 | 현재 29,000 ms | [INFRA] `main.tf:252`, 한도 30초 [INFRA] `docs/product-lambda.md:75` | 인프라 설정 |
| Lambda 함수 | 추천 28초 | Lambda가 API Gateway 통합 시간보다 먼저 끝나야 한다. 현재 변수 상한은 29초 [INFRA] `modules/product-lambda/variables.tf:86-92` | 인프라 변경(Owner) |
| DB | Lambda 시간보다 짧게 | 연결 획득 제한과 문장 제한이 28초를 넘으면 안 된다 | UNKNOWN (제품 설정 확인) |

- Aurora 0 ACU에서 깨어나는 데 약 15초가 걸린다는 기록이 있다. 측정값이 아니다 [INFRA] `docs/product-lambda.md:76`. 28초 안에서 연결이 실패할 수 있다.
- Gateway 기본 연결 제한은 Spring Cloud Gateway 기본값이다. 설정은 없다 [PS] `application.yml` 전체. 기본값 확인은 UNKNOWN.

### 5.2 재시도

| 종류 | 정책 | 이유 |
|---|---|---|
| 읽기(GET) | 자동 재시도 없음 | 현재 Gateway에 재시도 필터가 없다 [PS] `application.yml:17-92` |
| 읽기, 연결 전 실패만 | 최대 1회(추천) | 요청이 제품에 닿지 않았다. 기존 연결 실패 판정을 재사용한다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:98-110` |
| 쓰기(POST·PATCH·DELETE) | 자동 재전송 금지 | 결과가 불명확할 수 있다. 기존 필터도 읽기 시간 초과 재시도를 막는다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:30-31` |
| 쓰기, 멱등 키 있음 | 클라이언트가 같은 키와 같은 본문으로 다시 요청 | 기존 계약 재사용(5.3) |

- API Gateway가 동기 통합 호출을 자동으로 재시도하지 않는다는 점은 AWS 문서 확인 필요(UNKNOWN). 설계는 이 동작에 기대지 않는다.
- 비동기 호출(`InvocationType: Event`)은 제품 경로에 쓰지 않는다. 쓰기 결과를 호출자가 받을 수 없고, 재시도가 중복 실행으로 이어진다. 인프라에 비동기 설정이 없다는 것도 확인해야 한다(구현 PR의 시험).

### 5.3 504 뒤 쓰기 결과 확인 절차

1. Gateway는 504를 `upstream_timeout`으로 돌려준다. 이 응답만으로는 제품이 쓰기를 끝냈는지 알 수 없다.
2. 클라이언트는 같은 `Idempotency-Key`와 같은 본문으로 다시 보낸다.
   - Carelog 계약: 같은 키와 같은 본문이면 `201`로 저장된 리소스의 현재 상태를 돌려준다. 실패한 `4xx`·`5xx`는 키를 저장하지 않으므로 다시 시도할 수 있다 [CARE-DEV] `docs/contracts/carelog-idempotency-v1.md:35`, `:39`.
   - Finance: 쓰기 엔드포인트는 `Idempotency-Key`를 요구한다 [FIN] `docs/contracts/journal-filter-and-retrospective-v1.md:13`(계약 문서).
3. 같은 키로 응답을 얻지 못하면 리소스를 조회해 결과를 확인한다. 조회 결과가 없으면 클라이언트가 Owner 확인 대상으로 넘긴다.

## 6. 쓰기 경로와 멱등 저장소 (차단 조건)

확인한 사실:
- Carelog 계약은 `origin/dev`에 있다 [CARE-DEV] `docs/contracts/carelog-idempotency-v1.md`. 기록은 PostgreSQL 테이블 `idempotency_records`다(Flyway V10) [CARE-DEV] 같은 문서 `:25`. 계약 구현 코드는 `origin/dev`의 `src/main`에 없고 기능 브랜치 [CARE] `customer/` 패키지에 있다. 따라서 "계약은 origin/dev에 있지만 구현은 미병합"이다. "미병합" 표현은 구현 범위에 한정해 쓴다.
- Finance의 멱등 저장소 기본값은 JPA(PostgreSQL)다. DynamoDB 어댑터는 `store=dynamodb`로 켤 때만 쓰이고, 저널 스위치는 함께 켜야 하며 일부만 켜면 기동이 실패한다 [FIN] `docs/journal-idempotency-dynamodb.md:12`, `:18-19`.
- Lambda 환경 변수는 `FINANCE_DB_*`만 나열하고 멱등 저장소 설정을 두지 않는다 [FIN] `docs/lambda-runtime.md:54`. 따라서 Lambda는 기본값(JPA)을 쓴다는 것이 문서상 추정이다.

차단 조건: 다음이 확인되기 전에는 해당 제품의 쓰기 경로를 Lambda로 옮기지 않는다.
- ECS와 Lambda가 같은 DB 인스턴스(또는 같은 키 공간)의 같은 멱등 테이블에 쓴다는 설정 증거.
- Finance는 ECS와 Lambda의 `finance.journal.idempotency.store` 값이 같다는 증거.
- 실제 멱등 저장 상태(Carelog 구현 브랜치, Finance 구현)를 코드로 확인한 결과 기록. 확인 전까지 "같은 저장소"는 UNKNOWN이다.

읽기 경로는 멱등 저장소를 쓰지 않으므로 이 조건과 무관하다. 읽기 경로만 먼저 전환하는 단계가 가능하다. 다만 읽기 결과의 일관성은 DB 설정이 같을 때만 보장된다(UNKNOWN).

## 7. 제품별 전환 설정과 되돌리기

### 7.1 설정 키

- 키: `platform.gateway.product-upstream.finance`, `platform.gateway.product-upstream.carelog`. 값은 `ecs` 또는 `lambda`. 환경 변수 이름은 구현 PR에서 정한다.
- 값이 없으면 `ecs`. 현재 동작과 같다.
- 값이 틀리면(예: `lamda`) 시작 실패. 근거: 설정 누락을 시작 실패로 막는 기존 패턴이 있다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt:17-19`.
- 추천 이유: 없음은 안전한 기본값, 틀림은 명시적 실패다. 틀린 값을 조용히 ECS로 바꾸면 운영자가 전환 의도를 놓친다.
- `lambda`인데 서명 필터 빈이 없거나 API 주소가 비어 있으면 시작 실패.

### 7.2 한 요청이 두 곳으로 가지 않는 방법

- 제품 route 하나는 시작 시 한 번 만든다. 지금도 `financeRouteLocator`가 uri 하나로 route를 만든다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt:21-27`.
- 런타임 폴백 없음: Lambda 호출이 실패하면 502·503·504로 응답하고 ECS로 다시 보내지 않는다.
- 검증 시험: 제품 route의 대상이 정확히 하나인지 확인한다(S5).

### 7.3 롤링 재시작 중 혼재

- 롤링 재시작 중에는 인스턴스마다 설정이 달라 같은 제품의 요청이 ECS와 Lambda로 갈릴 수 있다.
- 쓰기 경로: 6절의 차단 조건이 충족된 뒤에만 전환한다. 차단 조건이 충족되면 혼재도 같은 멱등 저장소를 보므로 중복 쓰기가 막힌다.
- 읽기 경로: 혼재는 허용하되 결과 차이를 지표로 본다(8절).

### 7.4 되돌리기 절차 (진행 중 쓰기 확인 후 전환)

1. 모든 인스턴스의 설정을 `ecs`로 바꾸고 롤링 재시작한다. 재시작이 끝날 때까지 새 Lambda 요청이 들어오지 않는지 확인한다.
2. 진행 중 쓰기 확인: 재시작 전 Lambda 경로로 나간 쓰기 중 응답을 받지 못한 것을 지표와 로그로 찾는다. 찾은 요청은 5.3 절차로 클라이언트가 확인한다. 자동 재전송은 하지 않는다. 측정 방법은 구현 PR에서 정한다(UNKNOWN).
3. 확인이 끝난 뒤에만 인프라 쪽을 되돌린다. alias를 이전 게시 버전으로 되돌린다 [INFRA] `docs/product-lambda.md:66-68`.
4. `enabled = false`는 1~3단계가 끝난 뒤에만 한다. 함수, API, 로그 그룹이 삭제된다 [INFRA] `docs/product-lambda.md:67`. 로그 보존 방식은 Owner 미정이다 [INFRA] `docs/product-lambda.md:70`.
5. ECS 복귀 확인: ECS 서비스가 살아 있는지 본다 [INFRA] `docs/product-lambda.md:71`.

- 종료 설정: Spring Boot `server.shutdown`은 설정이 없어 기본값을 따른다(UNKNOWN). 드레이닝 설정은 Owner 확인 조각(S7)이다.

## 8. 오류 변환, 지표, WAKE 경로

### 8.1 오류 변환

| 원인 | 클라이언트 응답 | 이유 |
|---|---|---|
| API Gateway 403(서명 실패, route 권한 없음) | 502 `upstream_auth_failed` | 설정 오류다. 403을 주면 Gateway 자체 403과 구분되지 않는다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/JwtGlobalFilter.kt:55`, `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/FinanceTrustedContextGatewayFilter.kt:60` |
| API Gateway 429(스로틀, 동시성) | 503 `upstream_throttled` + `Retry-After: 1`(추천) | 429는 OAuth 제한 응답에 쓰인다 [PS] `application.yml:24-30`. 혼동을 피한다 |
| Lambda 함수 오류(API Gateway 502) | 502 `upstream_error` | 제품 내부 오류 |
| API Gateway 통합 시간 초과(504) | 504 `upstream_timeout` | 기존 시간 초과 분류가 센다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/HttpFailureMetricsWebFilter.kt:27-28` |
| 연결 실패 | 제품 마커 없는 503 | 8.2 |

- API Gateway 응답의 세부 코드와 본문 형식은 AWS 문서 확인 필요(UNKNOWN).

### 8.2 WAKE 경로가 Lambda 모드에서 불필요한 이유

- 현재 `RouteUpstreamUnavailableFilter`는 제품 헤더 `X-Ranikun-Upstream-Unavailable`을 달고, 이를 보고 ECS를 깨우는 로직이 있다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:27`, `:39-43`, `:55`. 깨우기 로직 자체는 이 저장소 밖에 있다(UNKNOWN).
- Lambda 모드에는 깨울 ECS가 없으므로 Lambda 라우트에는 마커를 달지 않는다. 마커는 `ecs` 모드 라우트로 한정한다. 현재는 route id로 제품을 고르므로 조건을 추가해야 한다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt:74-77`, `:89-92`.

### 8.3 지표 (개인정보 없음)

- 기존 카운터 `platform.http.server.timeouts`를 재사용한다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/HttpFailureMetricsWebFilter.kt:19`.
- 추가 카운터(안): `platform.upstream.requests`. 태그는 `product`(finance|carelog), `upstream`(ecs|lambda), `outcome`(2xx|4xx|5xx|timeout|connect)만 쓴다.
- 금지: 경로 값, 사용자·계정 ID, 토큰, IP, 본문, 경로 템플릿(식별자 노출과 카디널리티 방지).

## 9. 구현 조각과 Owner 위임

| 조각 | 내용 | 시험 | Owner 위임 |
|---|---|---|---|
| S0 (선행, 실측) | payload 1.0 HTTP API와 REST v1 중 어느 것이 제품 핸들러와 맞는지, SigV4 `Authorization` 전달 여부, `multiValueHeaders` 유무 | 실제 호출 시험 (NOT_RUN) | 인프라 변경이면 별도 승인 |
| S1 | 제품별 `product-upstream` 설정, 값 검증, 기본 `ecs` | 없음·잘못된 값·lambda인데 서명 빈 없음이면 시작 실패 | 불필요 |
| S2 | 오류 변환(403→502, 429→503, 502, 504), 지표 태그 | 상태 매핑 단위 시험, 지표에 경로·ID 없음 | 불필요 |
| S3 | Lambda 라우트 응답 제한 32초, Lambda 함수 28초(인프라 값), route 대상 선택, 마커 제외 | 시간 초과 504 매핑, 제품 route 대상이 정확히 1개, Dev AI·Platform Core 라우트 불변 | 불필요(인프라 값 변경은 S0과 묶어 승인) |
| S4 | 서명 필터: 자격 증명 캐시, SigV4 서명, 서명 대상 헤더(2.2), 본문 버퍼링과 1 MiB 한도, 헤더 합계 10,240바이트 거절(431) | 서명 값 고정 시험(알려진 입력), 신뢰 헤더 한 개 변경 시 검증 거절, `host` 변경 거절, 자격 증명 실패 시 502, 이벤트 루프 블로킹 없음, 413 | **Owner 위임 필요** |
| S5 | `Forwarded`·`X-Forwarded-*` 제거(2.3), `Authorization` 처리(Gateway 쪽 제거와 Lambda 입구 규칙 3.2) | Lambda 모드에서 사용자 Bearer 미전달, IAM 없는 요청 거절, ECS 모드 회귀 없음 | **Owner 위임 필요** |
| S6 | Lambda 입구의 SigV4 `Authorization` 처리(3.2 추천안) | IAM 신원 필드가 비면 403, IAM 확인된 SigV4 헤더만 제거, 사용자 Bearer 거절, 제품 두 곳 동일 | **Owner 위임 필요** (제품 핸들러 변경) |
| S7 (Owner 확인 조각) | 종료·드레이닝 설정(`server.shutdown`), 롤링 중 진행 쓰기 확인 절차 | 재시작 드레이닝 시험 (NOT_RUN) | **Owner 위임 필요** |
| S8 (운영 상태) | Gateway 역할에 호출 정책 연결, 제품 경로 점진 전환, 쓰기 경로는 6절 조건 뒤 | 제품 경로 하나씩 | **Owner 승인** (인프라 상태 변경) |

- 위임 필요 조각(S4, S5, S6, S7)은 인증 경계 핵심이다. Owner 위임 없이 시작하지 않는다.
- S0은 Lambda 모드 전환 전 필수다. 실측 실패 때만 인프라 교체(Owner 승인)를 검토한다.

## 10. Dev AI 영향 0 확인

- Gateway 라우트 근거: 제품 라우트는 `finance-be`와 `carelog-be`뿐이다 [PS] `application.yml:88-92`, `FinanceRouteConfiguration.kt:22-26`. Dev AI 경로는 gateway-app 라우트 목록에 없고, `/api/v1/auth/**`는 Platform Core 라우트로 간다 [PS] `application.yml:83-87`.
- gateway-app의 Dev AI 관련 코드는 CORS 설정뿐이다 [PS] `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/DevAiCorsConfiguration.kt`, `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/GatewayConfig.kt:19`.
- Lambda 모드는 두 제품 route id에만 적용한다(S3). Dev AI와 Platform Core 라우트는 변하지 않는다.
- 확인 방법:
  1. 시험: route id 집합과 각 route의 대상 목록을 고정한다. Lambda 모드를 켜도 `carelog-registration`, `finance-reference-*`, `kakao-oauth-*`, `platform-identity-auth`의 대상이 그대로인지 본다. 기존 순서 검사 [PS] `gateway-app/src/test/kotlin/com/ranikunlabs/platform/gateway/route/GatewayRouteContractTest.kt:40-57`를 확장한다.
  2. 검색: 대소문자 무시 `rg -in "dev-ai|devai" gateway-app/src/main`에서 CORS 설정 외 결과가 없는지 본다.
  3. DEV 배포 구성: 이 저장소 밖의 배포 구성이므로 UNKNOWN. 해당 저장소 소유자가 확인한다(NOT_RUN).
- Shared AI 직접 Invoke는 별개 경로이며 이 변경의 영향을 받지 않는다.

## 11. 확인하지 못한 것 (UNKNOWN / NOT_RUN / NOT_MEASURED)

- UNKNOWN (S0 실측 필수): payload 1.0 이벤트를 v1 모델이 읽는지, `multiValueHeaders` 유무, API Gateway의 SigV4 `Authorization` 전달 여부. (4절, 3.2절)
- UNKNOWN (AWS 문서 확인 필요): API Gateway와 Lambda의 실제 payload 상한, 동기 호출 자동 재시도 여부, 오류 응답 형식.
- UNKNOWN: Spring Cloud Gateway 기본 연결 제한, Spring Boot `server.shutdown` 기본값.
- UNKNOWN: 클라이언트 시간 제한, DB 연결 획득 제한과 문장 제한, Aurora 깨우기 실측(측정 안 함).
- UNKNOWN: ECS와 Lambda의 멱등 저장소 동일 여부(6절), Carelog 멱등 구현 브랜치의 병합 시점.
- UNKNOWN: Lambda용 권한 경계 정책 ARN(NOT_CHECKED), `execute-api:Invoke`를 가진 다른 주체(NOT_CHECKED).
- UNKNOWN: Carelog `/api/v1/auth/logout`에 게이트웨이 외 ingress가 있는지.
- UNKNOWN: DEV AI 배포 구성, DEV 쪽 WAKE 로직(이 저장소 밖).
- NOT_RUN: Gradle 시험, 서명 값 시험, 실제 AWS 호출, 배포, 롤링 재시작 시험.
- NOT_MEASURED: 비용(API Gateway 호출당, Lambda 실행당, VPC 엔드포인트 고정비 [INFRA] `docs/product-lambda.md:103`, `:121`).

## 12. 검증 (이번 변경)

- 변경 파일: 이 문서 하나. 코드, 설정, 다른 문서는 바꾸지 않았다.
- 인용한 파일 경로와 줄 번호는 위 기준 커밋에서 확인했다(검사: 경로 존재와 줄 범위, 68개 중 문제 0건이던 이전 확인을 이번 개정 뒤에 다시 수행함).
- 실행하지 않은 것: Gradle 시험, 실제 AWS 호출, 배포.

## 참고 링크 (AWS 공식 문서)

이 링크들은 코디네이터가 확인해 보고한 문서다. 이 작성자는 본문을 직접 열어 확인하지 않았다.

- [AWS: http-api-develop-integrations-lambda] https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-develop-integrations-lambda.html
- [AWS: http-api-parameter-mapping] https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-parameter-mapping.html
- [AWS: http-api-quotas] https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-quotas.html
- [AWS: http-api-access-control-iam] https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-access-control-iam.html
