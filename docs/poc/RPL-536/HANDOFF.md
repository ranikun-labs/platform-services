# RPL-536 운영 세션 인계 — Platform Core Lambda SnapStart Phase 2 실측

- Primary: RPL-536 (Epic RPL-422)
- 측정 대상 코드:
  - 브랜치 `claude/magical-ramanujan-6h9g4t`
  - HEAD `360f750a1feeb424d09ca5e66020e254b04fe316`
  - base: dev `3b10b27a0e4094aa415ba4e4deba0d903fa109b9`
  - dev는 이후 `717cd68`까지 전진했습니다. 측정은 360f750 기준으로 합니다.
- 이 브랜치는 POC 전용이며 병합 대상이 아닙니다. 검수는 외부 Reviewer가 합니다.
- 함께 보는 문서:
  - 실행 계획: [PLAN.md](PLAN.md)
  - 측정 스크립트: [measure_snapstart.py](measure_snapstart.py)

## 1. 인계 상태
| 항목 | 상태 |
|---|---|
| Phase 1 로컬 실행 (Lambda 핸들러 → HTTP 200) | 통과 (PASS, 360f750) |
| ECS 회귀 | 일부만 확인: `:app:test` 45건 중 16건 실패, 1건 건너뜀. 변경 전 dev와 실패 클래스가 같고 Docker 부재로 보이지만 개별 원인은 확인하지 않음. 실제 ECS 기동은 확인 못 함 (UNKNOWN) |
| Phase 2 AWS 실측 | 안 함 (NOT_RUN). 원작업 세션에서는 막힘 (BLOCKED): AWS 자격증명이 STS `InvalidClientTokenId`. 재시도·우회 금지 |
| 독립 검수 | 외부에서 진행 (Owner 지시) |

## 2. Phase 1 근거 (로컬 JVM 21, 일회용 PostgreSQL 16·Redis, 합성 값)
| 항목 | 값 |
|---|---|
| lambdaZip | 139.7MB (압축 해제 149MB → S3 업로드 필요) |
| Spring Context init | 7.6–8.1초 |
| 첫 요청 | 약 450–490ms |
| 이후 요청 | 2–18ms |
| RSS 최대 | 약 430MB |

### 이미 고친 문제
- `spring-cloud-function-serverless-web` 전이 의존을 제외했습니다.
  - 이 의존의 자동설정이 Tomcat을 대체해 ECS에서 HTTP 포트가 열리지 않는 문제가 있었습니다.
  - 제외하지 않았을 때 기존 테스트 3건이 새로 실패했습니다.

### 환경변수로 맞춰야 하는 조건
- `PLATFORM_CORE_MANAGEMENT_PORT`를 `PLATFORM_CORE_PORT`와 같게 둡니다.
  - 별도 관리 포트를 두면 보안 필터 중복 등록(`springSecurityFilterChain`)으로 기동이 실패합니다.
- 기동에 꼭 필요한 의존: PostgreSQL(identity 스키마), Redis, Flyway.
- 기동에 꼭 필요한 설정: `PLATFORM_IDENTITY_PRODUCT_CLAIMS_ENABLED=true`.

## 3. 패키징·실행
```bash
git fetch origin claude/magical-ramanujan-6h9g4t
git checkout 360f750a1feeb424d09ca5e66020e254b04fe316
./gradlew -p platform-core :app:lambdaZip
```

```text
결과물: platform-core/app/build/lambda/platform-core-app-lambda.zip
핸들러: com.ranikunlabs.platform.core.lambda.PlatformCoreLambdaHandler::handleRequest
런타임: java21 / x86_64 / 타임아웃 60s / 메모리 1024·2048
```

## 4. 필요한 리소스·권한 (모두 POC 전용, 측정 후 삭제)
| 리소스 | 내용 | Owner Gate |
|---|---|---|
| IAM Role `dev-platform-core-poc-role` | `AWSLambdaVPCAccessExecutionRole`만 부여 | IAM 변경 → 운영 세션 Owner 확인 |
| Lambda `dev-platform-core-poc` | 기존 DEV VPC private subnet 2개. Function URL·API Gateway 없음 | 신규 리소스 → Owner 확인 |
| SG `poc-core-lambda`, `poc-core-redis` | Redis SG는 Lambda SG에서 6379 인바운드만 허용 | 같음 |
| Aurora SG 임시 규칙 | `poc-core-lambda`에서 5432 인바운드. 측정 후 제거 | 기존 DEV 자원 변경 → Owner 확인 |
| Aurora DB `platform_core_poc` + 사용자 `core_poc` | 기존 DEV 클러스터, 최소 권한. 합성 데이터만 | 같음 |
| ElastiCache `cache.t4g.micro` 1대 | DEV에 재사용할 Valkey가 없을 때만 (`enable_valkey` 기본값 false) | 신규 리소스 |
| S3 객체 | zip 업로드용. 기존 DEV 버킷 경로 또는 임시 경로 | — |

다음은 만들지 않습니다.
- 신규 NAT, RDS Proxy, 상시 DB, Secrets Manager 항목
- 공개 엔드포인트

## 5. 비용
- 예상: 약 $1.5–2.5. 상한은 $5입니다. 세부 내역은 PLAN.md 2절에 있습니다.
- 다음 경우에는 중단하고 보고합니다.
  - 상한 초과가 예상됨
  - Aurora 재개가 기존 DEV 서비스에 영향을 줌
- 실제 청구액은 Cost Explorer에서 다음 날 확인합니다.

## 6. 검증 항목 (기존 계획 그대로)
1. 4개 구성(1024/2048MB × SnapStart OFF/ON)을 비교합니다.
   - SnapStart ON은 게시 버전의 `OptimizationStatus=On`을 확인합니다.
2. 측정값: Init·Restore·첫 요청·Warm(p50/p95)·Max Memory·Billed. 표본 수와 오류율도 기록합니다.
3. Aurora 재개 시간은 클러스터가 자동 일시정지(0 ACU)된 상태에서 첫 Cold Start의 DB 연결 시간을 분리해 잽니다.
   - 클러스터가 일시정지 상태가 아니면 UNKNOWN으로 기록합니다.
4. 복원 후 DB·Redis 실제 조회를 확인합니다.
   - 함수 환경변수에만 `MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS=always`를 넣습니다.
   - `db`·`redis` 구성요소가 UP인지 봅니다.
5. CRaC 측정은 두 번으로 나눕니다.
   1. 먼저 360f750 그대로 측정합니다.
   2. 복원 후 DB나 Redis가 실패하면 `org.crac:crac` 1줄을 추가한 새 커밋으로 다시 측정합니다.
   - 두 측정의 SHA와 결과는 따로 기록합니다.
6. SecureRandom: 같은 스냅샷에서 복원된 두 실행 환경이 같은 난수를 내는지 확인합니다.
   - 방법: 토큰 발급 API를 두 번 호출해 jti·state 값이 겹치는지 봅니다.
   - 확인할 경로가 없으면 UNKNOWN으로 기록합니다.
7. Flyway: OFF에서는 Cold Start마다 실행됩니다. ON에서는 버전 게시 때 1회 실행됩니다.
   - 버전을 연속으로 게시할 때 잠금 대기와 실패 여부를 확인합니다.
8. HikariCP: 동시 실행 N에 따른 DB 연결 수를 `pg_stat_activity`로 측정합니다.
9. ECS 회귀: Docker가 있는 CI 또는 운영 환경에서 360f750 `:app:test`와 bootJar 기동을 확인합니다.

## 7. 정리 (필수)
1. Lambda 전체 버전 삭제
2. ElastiCache·SG 삭제
3. Aurora 임시 규칙 제거
4. DB·사용자 DROP
5. S3 zip 삭제
6. IAM Role 삭제

정리 후 남은 리소스 목록과 비용을 RPL-536에 기록합니다.

## 8. 제품 요구사항과의 관계 (범위 설명용)
Dev AI는 일반 회원가입 서비스로 확장할 예정입니다. 장기 목표는 ECS·Aurora가 유휴 상태여도 가입·이메일 인증·로그인·토큰 발급이 되는 것입니다.

| 질문 | 이번 PoC가 답하는가 |
|---|---|
| Core가 Lambda에서 뜨는가, Cold Start를 SnapStart로 몇 초까지 줄이는가 | **예** (Phase 2 실측) |
| 복원 후 DB·Redis 연결이 안전한가 | **예** (Phase 2 검증 항목) |
| Aurora가 일시정지돼 있을 때 첫 요청이 얼마나 늦는가 | **부분적**. 재개 시간을 측정하지만 해결하지는 않습니다. Aurora가 정본인 한 이 지연은 남습니다 |
| ECS·Aurora 없이 인증 기능이 동작하는가 | **아니오**. 인증 데이터 정본은 계속 Aurora입니다 |
| 이메일 인증·가입 처리량·비용 | **아니오** |

이번 PoC는 SnapStart 성능 검증만 합니다. 인증 데이터 정본을 바꾸는 일(DynamoDB 등)은 별도 설계·승인 대상입니다.
- 이번에는 범위를 넓히지 않습니다.
- 이번에는 데이터를 옮기지 않습니다.

Phase 2 결과로 판단할 수 있는 것은 하나입니다. Aurora가 깨어 있는 동안 Lambda Core가 ECS를 대신할 수 있는가.
