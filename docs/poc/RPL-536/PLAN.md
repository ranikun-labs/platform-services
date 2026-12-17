# RPL-536 Phase 2 실행 플랜 — Platform Core Lambda SnapStart OFF/ON 실측

작성: 2026-12-16 · 기준 코드: platform-services `360f750` (브랜치 `claude/magical-ramanujan-6h9g4t`, base dev `3b10b27`)

## 0. 왜 이 세션에서 못 돌렸나
- 세션의 AWS 환경변수 자격증명은 STS `GetCallerIdentity`에서 `InvalidClientTokenId`가 났습니다(재시도 안 함).
- 승인된 Infra 실행 경로(platform-infra `dev-terraform-apply.yml`)에는 제한이 있습니다.
  - main push로만 실행됩니다.
  - 루트는 `shared`·`platform`만 받습니다.
  - 새 IAM Role도 만들어야 합니다.
- 하네스 규칙상 IAM 변경은 운영 세션 한 곳만 할 수 있습니다(DEC-085, RPL-400).
- 그래서 아래 1~4단계는 **운영 세션 또는 Owner가 직접 실행**해야 합니다.

## 1. 격리 설계 (기존 DEV 재사용 우선)
| 자원 | 방식 | 격리 근거 | 추가 고정비 |
|---|---|---|---|
| VPC·private subnet | 기존 DEV shared 재사용 | — | 0 |
| NAT | 새로 만들지 않음. Lambda init·요청에 외부 호출 없음(Phase 1 로컬에서 `.invalid` 호스트로 기동 확인) | — | 0 |
| PostgreSQL | 기존 DEV Aurora Serverless v2 클러스터에 **새 DB `platform_core_poc` + 최소 권한 사용자 `core_poc`** 생성. 기존 DB에 CONNECT 권한 없음 | DB·사용자 분리. Identity 실데이터 DB 접근 불가 | 0 (사용 ACU만) |
| Redis | DEV shared `enable_valkey` 기본값은 false라 재사용할 Valkey가 없을 수 있음. **POC 전용 ElastiCache `cache.t4g.micro` 1대** 생성(측정 후 삭제) | 전용 SG: 인바운드는 POC Lambda SG만 허용 | 시간당 과금, 측정 후 삭제 |
| Lambda | `dev-platform-core-poc`, java21, x86_64, 핸들러 `com.ranikunlabs.platform.core.lambda.PlatformCoreLambdaHandler::handleRequest`, zip은 S3 경유 업로드(139.7MB) | Function URL·API Gateway 없음. IAM `lambda:InvokeFunction` 직접 호출만 | 0 |
| IAM Role | `AWSLambdaVPCAccessExecutionRole`만 부여. DynamoDB·Secrets 권한 없음 | 최소 권한 | 0 |
| Secret | 합성 값을 함수 환경변수로 넣음(POC 전용 DB 비밀번호 포함). 측정 후 함수 삭제 | 실 Secret 미사용 | 0 |

### 함수 환경변수 (합성 값)
Phase 1 로컬 검증에 쓴 값과 같습니다. 바뀌는 값은 아래뿐입니다.
- 엔드포인트: DB·Redis 주소를 POC 전용 값으로 바꿉니다.
- `PLATFORM_CORE_MANAGEMENT_PORT` = `PLATFORM_CORE_PORT`
  - 별도 관리 포트를 두면 보안 필터가 두 번 등록되어 기동이 실패합니다.
- `MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS=always`
  - 복원 후 DB(SELECT 1)·Redis(PING) 결과를 보기 위한 설정입니다. POC 함수에만 넣습니다.
- `JAVA_TOOL_OPTIONS=-XX:+TieredCompilation -XX:TieredStopAtLevel=1`은 **넣지 않습니다**. JVM 조건을 OFF와 ON에서 같게 두기 위해서입니다.

## 2. 예상 비용 (서울 리전 추정, 실청구로 다시 확인 필요)
| 항목 | 근거 | 추정 |
|---|---|---|
| Lambda 호출 | 4구성 × (Cold/Restore 5 + Warm 20) × 2요청 ≈ 200회 × 최대 2GB × 10s | < $0.10 |
| SnapStart | Java 관리형 런타임은 캐시·복원 추가요금 없음(공식 가격표 재확인 필요) | 0 (UNKNOWN) |
| Aurora ACU | 기존 클러스터 0.5~2 ACU × 3~4시간 | 약 $1~2 |
| ElastiCache t4g.micro | 약 $0.025/h × 4h | 약 $0.10 |
| S3·로그 | 140MB zip, 소량 로그 | < $0.05 |
| **합계** | | **약 $1.5~2.5 (상한 $5 이내)** |

다음 중 하나라도 맞으면 중단하고 보고합니다.
- 상한($5) 초과가 예상됨
- 기존 DEV Aurora를 POC용으로 깨워 기존 DEV 서비스에 영향이 생김

## 3. 측정 전 최소 코드 검토 (실측 근거가 필요해 아직 적용하지 않음)
- **SnapStart 복원 후 DB 커넥션:** Spring Boot에는 `HikariCheckpointRestoreLifecycle`이 있습니다. 스냅샷 전에 커넥션 풀을 멈추고 복원 후 다시 엽니다.
  - 이 기능은 `org.crac`가 classpath에 있을 때만 켜집니다.
  - 현재 lambdaZip에는 `org.crac`가 **없습니다**.
  - 그래서 스냅샷 시점의 PostgreSQL·Redis 소켓이 복원 후 죽은 상태로 남을 수 있습니다.
- **측정 순서:**
  1. 현재 코드(360f750)로 먼저 측정해 실패하는지 확인합니다.
  2. 실패하면 `org.crac:crac` 의존성 1줄을 추가한 커밋으로 다시 측정합니다.
  3. 각 측정의 SHA를 따로 기록합니다.
- **Flyway:** init 단계에서 실행되므로 SnapStart ON에서는 버전을 게시할 때(스냅샷 생성 시) 1회 실행됩니다.
  - 복원 때는 다시 실행하지 않습니다.
  - OFF에서는 매 Cold Start마다 실행되며, 마이그레이션이 이미 적용돼 있으면 검증만 합니다.
  - 측정에서 확인할 것: 스냅샷을 다시 만들 때 동시 실행으로 잠금 대기가 생기는지.
- **난수·시간·고유값:** JWT 서명키는 환경변수로 받고, 토큰 jti·state 생성은 요청 시점에 일어난다는 것이 코드 검토 기준입니다.
  - 복원 후 `SecureRandom`이 같은 값을 다시 내는지는 SnapStart 문서 기준으로 확인이 필요합니다(UNKNOWN).

## 4. 실행 순서 (운영 세션·Owner)
1. POC DB와 사용자를 만듭니다. Aurora 관리자 연결은 운영 경로로 하고, SQL은 아래와 같습니다.
   ```sql
   CREATE DATABASE platform_core_poc;
   CREATE ROLE core_poc LOGIN PASSWORD '<합성-임의값>';
   REVOKE CONNECT ON DATABASE platform_core_poc FROM PUBLIC;
   GRANT CONNECT ON DATABASE platform_core_poc TO core_poc;
   ALTER DATABASE platform_core_poc OWNER TO core_poc;
   ```
   이어서 `platform-services/scripts/e2e/postgres-init.sql`을 `core_poc`로 실행합니다(identity 스키마 생성).
2. POC 전용 SG 2개(Lambda용, Redis용)를 만들고 ElastiCache t4g.micro 1대를 띄웁니다.
   - Aurora SG에는 POC Lambda SG에서 오는 5432 인바운드를 **임시 규칙**으로 추가합니다.
3. platform-services `360f750`에서 아래 명령으로 zip을 빌드하고 S3에 올린 뒤 함수를 생성합니다.
   ```bash
   ./gradlew -p platform-core :app:lambdaZip
   ```
   - 함수 설정: 메모리 1024MB, 타임아웃 60s, private subnet 2개, POC Lambda SG
   - Function URL과 API Gateway는 만들지 않습니다.
4. `measure_snapstart.py --cold 5 --warm 20`을 실행해 결과 JSON을 저장합니다.
5. 정리는 다음 순서로 합니다.
   1. Lambda 함수와 전체 버전 삭제
   2. ElastiCache·SG 삭제
   3. Aurora SG 임시 규칙 제거
   4. POC DB와 사용자 DROP
   5. S3 zip 삭제
   - 마지막으로 남은 리소스가 없는지 목록으로 확인합니다.

## 5. 보고 표 (측정 후 채움)
| 구성 | Init/Restore ms | 첫 요청 client ms | Warm p50/p95 ms | Max Mem MB | Billed ms | DB·Redis 복원 후 UP | 오류율 |
|---|---|---|---|---|---|---|---|
| 1024 OFF | | | | | | | |
| 1024 ON | | | | | | | |
| 2048 OFF | | | | | | | |
| 2048 ON | | | | | | | |
