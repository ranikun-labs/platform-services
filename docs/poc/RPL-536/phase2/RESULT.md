> **보존 메모 (RPL-536)**
> - 원본 커밋: `dc3d5fbe1c6795b36506e62880b8690a77a56e38` (브랜치 `claude/magical-ramanujan-6h9g4t`)
> - 측정 코드: `360f750a1feeb424d09ca5e66020e254b04fe316`
> - 마스킹 규칙: AWS 계정번호는 `<ACCOUNT_ID>`, VPC·서브넷 ID·SSO 역할 이름·CLI 프로필·세션 경로 같은 환경 식별자는 `<MASKED>`로 바꿨습니다. 측정 수치·함수 설정·커밋 해시·시각·오류 건수는 원본 그대로 보존했습니다.
> - 측정 범위: **Health Check(liveness) 측정이며 실제 인증 API 성능이 아닙니다.** 실제 로그인·회원가입 응답 시간은 아직 측정하지 않았습니다.

# RPL-536 Phase 2 결과 — Platform Core Lambda SnapStart 실측 (DB·Redis 없는 기본 기동)

- 측정 코드: `360f750a1feeb424d09ca5e66020e254b04fe316` (lambdaZip 139.7MB, 코드 변경 없음)
- 측정 시간: 2026-12-17 06:18:53Z – 06:34:59Z (약 16분)
- 실행 환경
  - AWS 계정·리전: <ACCOUNT_ID> / ap-northeast-2
  - Lambda: `dev-platform-core-poc`, java21 관리형 런타임, x86_64, 기존 DEV VPC private 서브넷 2개
  - 호출 방식: IAM 직접 Invoke (Function URL·API Gateway 없음)
- 실행한 역할: SSO `<MASKED>`. 격리 프로필 `<MASKED>`로 실행했습니다.

## 기동 프로필 (코드 변경 없이 기존 스위치만 사용)
설정 파일은 `lambda-nodb.env`입니다.
- `platform.identity.persistence.enabled=false`로 JPA 저장소를 끕니다.
- DataSource·Flyway·Hibernate 자동설정을 제외합니다.
- 필수 검증 값에는 연결되지 않는 자리표시자를 넣습니다: `db.invalid`, `redis.invalid`.
- 관리 포트는 앱 포트와 같게 둡니다. 별도 포트를 두면 보안 필터가 두 번 등록되어 기동이 실패합니다.

**한계:** 이 측정은 Identity 저장소와 Redis 없이 Spring Context·보안 필터·Actuator가 뜨는 경로입니다.
- 종합 `/actuator/health`는 Redis 미연결로 503입니다.
- 측정 기준은 `/actuator/health/liveness` 200입니다.
- 실제 회원가입·로그인 동작은 검증하지 않았습니다.

## 결과 (구성마다 Cold 또는 Restore 5회, 두 번째 요청 5회, Warm 40회. 오류 0/200)
| 구성 | Init / Restore p50 (p95, 최대) ms | 첫 요청 함수 과금 p50 ms | Warm 함수 실행 p50/p95/최대 ms | 최대 메모리 MB |
|---|---|---|---|---|
| 1024MB OFF | Init 6,849 (7,078, 7,133) | 7,126 | 4.5 / 5.0 / 6.7 | 315 |
| 1024MB ON | Restore 883 (944, 959) | 1,021 | 4.5 / 5.1 / 5.5 | 314 |
| 2048MB OFF | Init 5,953 (6,137, 6,147) | 6,094 | 4.4 / 5.4 / 5.7 | 316 |
| 2048MB ON | Restore 896 (919, 921) | 913 | 4.7 / 6.0 / 7.7 | 317 |

- 클라이언트 왕복 시간(Cloud 컨테이너 → 서울)
  - Cold: OFF 7.6–8.7초 → ON 1.5–1.6초
  - Warm: 약 215ms이며, 대부분 측정 위치에서 서울까지의 네트워크 시간입니다. 함수 실행 자체는 약 5ms입니다.
- SnapStart ON은 매 Cold 표본마다 새로 게시한 버전에서 측정했습니다.
  - 해당 버전: 1024MB는 8–12, 2048MB는 18–22
  - 모두 `OptimizationStatus=On`이었고, REPORT 로그에 `Restore Duration`이 찍혔습니다.
- 원시 로그
  - 측정 결과: `measure-nodb-4configs.jsonl`
  - 집계: `summary.txt` (`agg.py`)
  - 무효 표본 1개: 경로가 비어 있던 버그로 생김. `INVALID-emptypath-excluded.jsonl`로 따로 두고 통계에서 제외했습니다.

## 비용 추정 (x86 서울: $0.0000166667/GB-s + 요청 100만 건당 $0.20, 공식 가격표 재확인 필요)
| 요청 종류 | 1024MB | 2048MB |
|---|---|---|
| Warm 1건 (과금 5ms) | 약 $0.0000003 | 약 $0.0000004 |
| Cold OFF 1건 | 약 $0.00012 | 약 $0.00020 |
| Cold ON 1건 (복원 과금 포함) | 약 $0.000017 | 약 $0.00003 |

- 월 100만 건 중 Cold가 1%인 경우: 1024MB ON 기준 약 $0.5 미만입니다.
- SnapStart 캐시·복원 요금이 Java 관리형 런타임에 별도로 붙는지는 확정하지 못했습니다(UNKNOWN). 대신 REPORT의 `Billed Restore Duration`을 과금 시간에 포함해 계산했습니다.

## 판단
- **SnapStart 효과:** 첫 요청 서버 시간이 6.8–7.1초에서 0.9초로 줄었습니다(약 87% 감소).
- **추천 메모리: 1024MB**
  - 2048MB는 OFF에서만 약 0.9초 빨라집니다.
  - ON에서는 복원 시간이 같고, Warm 실행은 약 5ms로 차이가 없습니다.
  - 실제 메모리 사용은 317MB로, 1024MB에서도 여유가 있습니다.
- 다음 PoC에 남은 위험
  - 저장소·Redis를 붙인 뒤 기동 시간이 늘어나는 정도
  - 복원 후 커넥션 처리 (`org.crac` 없음)
  - 복원 후 SecureRandom 고유성
  - zip 크기 140MB (OpenAI SDK가 50MB)

## 다음 Identity Lambda + DynamoDB + Upstash PoC에서 재사용할 것
- 그대로 쓸 수 있는 것
  - 핸들러 `PlatformCoreLambdaHandler`
  - `lambdaZip` 빌드 작업
  - `spring-cloud-function-serverless-web` 제외 설정
  - 관리 포트 통일 설정
  - `01_create_base.sh` (IAM·S3·SG)
  - `measure.py` 측정 스크립트 (`POC_PATHS` 환경변수 지정 필수)
- **VPC 없이 쓰는 경우:** DynamoDB와 Upstash는 모두 인터넷 엔드포인트라 VPC가 필요 없습니다.
  - 장점: NAT 없이 바로 나갈 수 있고, ENI 생성·삭제 대기가 없어 SG 정리가 쉽습니다.
  - 대가: Aurora나 VPC 내부 자원에는 접근할 수 없습니다.
  - 필요한 권한: 함수 Role에 DynamoDB 테이블 단위 권한이 필요합니다. Upstash 자격증명은 Secrets Manager에서 읽어야 합니다.
- 사전에 확인할 것
  - Upstash 비밀번호 같은 Secret을 init(스냅샷) 시점에 읽으면 스냅샷 안에 남습니다. 복원 후 다시 읽을지 설계에서 정해야 합니다.
  - DynamoDB SDK 클라이언트의 자격증명이 복원 후 갱신되는지 검증해야 합니다.

## 하지 않은 것 (NOT_RUN)
- Owner 방향 변경으로 중단: Aurora 연결·재개 시간, POC DB·사용자, ElastiCache 연결·복원
- 이번 범위에서 다루지 않음: 복원 후 SecureRandom·Flyway·HikariCP 검증, 실제 인증 흐름
- 확인하지 못함: Docker 환경에서의 ECS 회귀 (UNKNOWN)
