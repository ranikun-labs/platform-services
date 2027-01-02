# Gateway 제품 경로 비교와 Lambda 전환 전 확인 (RPL-646)

상태: 정적 코드 조사. 트래픽 전환·운영 승인 아님. 기존 설계는 `gateway-lambda-upstream.md`, 별도 기본값·차단 구현 후보는 PR #266이다. 이 문서는 그 구현을 포함하지 않는다.

고정 기준: platform-services `32edb11d08e04cc3af026627481cd03bcffa87cc`; finance-harness-be `d4cd2e8` (origin/dev); carelog-be `89248ac` (origin/dev). 아래는 코드에서 확인한 내용이며 실제 배포 상태나 전체 API 동등성의 증거가 아니다.

| 항목 | 현재 ECS 경로 | Lambda 후보 및 차이 | 증거 / 남은 확인 |
|---|---|---|---|
| Finance 경로 | Gateway `/api/finance/**`에서 `/api`를 제거해 `/finance/**`로 전달 | Finance Lambda는 REST API v1 이벤트를 받는다. Gateway 경로 재작성과 실제 이벤트 경로가 맞는지는 미검증 | PS `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/config/FinanceRouteConfiguration.kt`; FIN `docs/lambda-runtime.md` |
| Carelog 경로 | `/api/v1/auth/**`는 Core에 우선 라우팅, 그 외 `/api/**`는 Carelog에 전달 | Carelog 핸들러는 정확한 `/api/v1` 경계만 받고 접두사를 제거한다. `/api/**` 전체의 동등성은 확인되지 않았다 | PS `gateway-app/src/main/resources/application.yml`; CARE `carelog-be/src/lambda/java/carelog/carelog/lambda/ApiPrefixBoundary.java` 및 `StreamLambdaHandler.java` |
| Finance 분석 | `dev`에서 DART 분석 컨트롤러와 설정이 등록된다 | `lambda` 단독에서는 둘 다 등록되지 않아 해당 요청은 컨트롤러에 도달하지 못한다. 필터는 정확한 POST 경로를 허용한다 | FIN `src/main/kotlin/labs/ranikun/finance/financialdata/{web/DartEarningsController.kt,config/DartEarningsConfiguration.kt}`, `identity/web/FinanceTrustedContextFilter.kt`. 배포 이벤트로 404 재현은 NOT_RUN. 운영 노출·키 주입은 FIN `docs/contracts/dart-earnings-interpretation-v1.md`의 Owner 결정 대기 |
| Carelog 내부 API | ECS 내부 경로는 별도 접근 경계가 있다 | Lambda는 `/internal/**`을 명시적으로 거절한다. 등록·내부 조회를 Lambda로 보낼 수 있다고 가정하지 않는다 | CARE `carelog-be/src/lambda/java/carelog/carelog/lambda/LambdaInternalPathGuard.java`; `docs/lambda-runtime.md` |
| 인증 및 헤더 | Gateway 검증과 제품별 신뢰 헤더를 사용한다 | Finance는 Authorization을 금지하며 이벤트의 중복 헤더도 검사한다. 서명 헤더 전달 및 실제 이벤트 모양은 미확인 | PS `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/{JwtGlobalFilter.kt,FinanceTrustedContextGatewayFilter.kt}`; FIN `src/main/kotlin/labs/ranikun/finance/identity/web/FinanceTrustedContextFilter.kt`, `src/lambda/kotlin/labs/ranikun/finance/lambda/LambdaEnvelopeGuard.kt` |
| 장애·중복 | 연결 실패는 503과 제품 마커로 변환하며 읽기 시간 초과는 재시도하지 않는다 | Lambda 응답·시간 초과에서 동등한 실패 분류와 중복 없는 쓰기는 검증되지 않았다 | PS `gateway-app/src/main/kotlin/com/ranikunlabs/platform/gateway/filter/RouteUpstreamUnavailableFilter.kt` |
| 제한·상태 | Finance DART 캐시와 사용자 호출 제한은 프로세스 내부다 | Lambda 실행 환경마다 별도 상태이므로 전체 사용자 한도를 보장하지 않는다. Carelog 인증에는 Redis가 필요하다 | FIN `src/main/kotlin/labs/ranikun/finance/financialdata/config/DartEarningsConfiguration.kt`; CARE `docs/lambda-runtime.md` |

## 가장 작은 비활성 단계

PR #266의 고정 기준 `32edb11d08e04cc3af026627481cd03bcffa87cc`, HEAD `2d62f314379118f5a6d37869e446e50db21ca29b`는 제품별 ECS 기본값과 미지원 Lambda 설정 기동 거절을 제안한다. 이는 서명·호출 구현이 아니며 이 문서에서 검수 완료로 판정하지 않는다. 별도의 직접 호출 경로를 추가하거나 활성화하지 않는다.

전환 후보를 구현하기 전에는 기존 설계의 S0 이벤트 확인, 신뢰 경계 Owner 위임, 제품별 라우트·메서드와 오류·헤더 비교, 쓰기 중복 처리 및 롤백 조건이 필요하다. 특히 분석 프로필과 호출 제한은 별도 제품 Owner 결정이 필요하다. 합성 데이터로 로컬 및 통합 검증 후에도 실제 AWS 이벤트와 배포 상태 확인은 별도 게이트다.

검증 범위: 위 고정 소스의 정적 조사만 수행. 실행 시험, AWS 호출, 배포, 독립 리뷰는 NOT_RUN.
