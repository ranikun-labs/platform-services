# 문서 허브 Lambda 실행 단위 (RPL-633)

## 상태

- 아직 배포되지 않았다. AWS에 함수·별칭·표를 만들지 않았고, 켜는 설정도 어디에도 넣지 않았다.
- 이 문서는 코드가 무엇을 기대하는지 적은 것이다. 배포 승인과 적용 절차는 별도 티켓에서 다룬다.

## 핸들러

- 핸들러: `com.ranikunlabs.platform.executionunit.documenthub.DocumentHubLambdaHandler::handleRequest`
- 런타임: java21, API Gateway 프록시 이벤트(웹)와 MCP 서버의 직접 호출(AI)을 함께 받는다.
- ZIP 파일은 공용이다. Identity, Shared AI, 앱 본체의 jar가 같은 파일 안에 들어 있다(`platform-core/app:lambdaZip`).
- 이 함수가 실행하는 구성만 문서 허브다. `lambda-document-hub` 프로필이 문서 허브 빈만 올린다. 다른 실행 단위는 이 함수에서 기동하지 않는다.

## 배포 시 전제 (배포 전에 맞출 것)

- 함수 제한 시간은 29초다. API Gateway 제한 안에서 문서 처리에 시간을 남기기 위한 값이다.
- API Gateway 연결은 payload 형식 1.0 전용이다. 다른 형식은 계정 확인과 요청 해석이 맞지 않는다.
- API Gateway에는 계약 경로만 하나씩 등록한다. 각 경로의 OPTIONS도 함께 등록한다. 모든 경로를 받는 설정은 쓰지 않는다.

## 프로필

- Spring 프로필: `lambda-document-hub` (하나로만 뜬다)
- 다른 실행 단위 프로필(`lambda`, `lambda-shared-ai`, `lambda-reclaim`)과 함께 켜지면 기동이 멈춘다.
- 이 프로필이 없으면 기동이 멈춘다.

## 필요한 환경 변수 (이름만 적는다. 값은 배포 설정에서 받는다)

| 이름 | 필수 | 내용 |
|---|---|---|
| `PLATFORM_DOCUMENT_HUB_TABLE` | 필수 | 문서 허브 DynamoDB 표 이름. 횟수 제한 항목도 같은 표에 있다 |
| `PLATFORM_DOCUMENT_HUB_IDENTITY_ALIAS_ARN` | 필수 | Identity 함수의 `document-hub` 별칭 ARN. 별칭이 다르면 기동이 멈춘다 |
| `PLATFORM_DOCUMENT_HUB_MAX_STORAGE_BYTES` | 필수 | 계정 전체 용량(바이트). 1~10485760 |
| `PLATFORM_DOCUMENT_HUB_MAX_CATEGORIES` | 필수 | 계정 카테고리 최대 개수. 1~30 |
| `PLATFORM_DOCUMENT_HUB_MAX_DOCUMENTS` | 필수 | 계정 문서 최대 개수. 1~200 |
| `PLATFORM_DOCUMENT_HUB_MAX_CONTENT_BYTES` | 필수 | 문서당 본문 바이트. 1~102400, 계정 용량 이하 |
| `PLATFORM_DOCUMENT_HUB_READS_PER_MINUTE` | 필수 | 계정별 읽기 분당 횟수. 1~60 |
| `PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_MINUTE` | 필수 | 웹 쓰기 분당 횟수. 1~20 |
| `PLATFORM_DOCUMENT_HUB_WEB_WRITES_PER_DAY` | 필수 | 웹 쓰기 하루 횟수. 1~500, 분당 값 이상 |
| `PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_MINUTE` | 필수 | MCP 생성 분당 횟수. 1~10 |
| `PLATFORM_DOCUMENT_HUB_AI_CREATES_PER_DAY` | 필수 | MCP 생성 하루 횟수. 1~100, 분당 값 이상 |
| `PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_MINUTE` | 전부 있거나 전부 없음 | MCP 고치기 분당 횟수. 1~10 |
| `PLATFORM_DOCUMENT_HUB_AI_UPDATES_PER_DAY` | 전부 있거나 전부 없음 | MCP 고치기 하루 횟수. 1~100, 분당 값 이상 |
| `PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_MINUTE` | 전부 있거나 전부 없음 | MCP 지우기 분당 횟수. 1~5 |
| `PLATFORM_DOCUMENT_HUB_AI_DELETES_PER_DAY` | 전부 있거나 전부 없음 | MCP 지우기 하루 횟수. 1~20, 분당 값 이상 |

네 값은 전부 없거나 전부 있어야 한다. 코드 기본값으로 대신하지 않는다(2026-12-28 Owner 결정).
- 네 값이 모두 없으면: 서버는 기동하고 `document.update`·`document.delete`는 모르는 동작과 똑같이 `INVALID_REQUEST`로 거부한다. 횟수를 세지 않고 기록도 쓰지 않는다.
- 일부만 있거나, 형식·범위가 틀리거나, 하루 값이 분당 값보다 작으면: 기동이 멈춘다.
- 네 값이 모두 맞으면: 두 동작이 켜진다.
| `PLATFORM_DOCUMENT_HUB_WRITES` | 필수 | 쓰기 설정. `enabled` 또는 `paused`만 받는다(대소문자 구분). `paused`면 웹과 MCP의 모든 쓰기를 DynamoDB에 닿기 전에 `WRITES_PAUSED`(HTTP 503, Retry-After 없음)로 거부하고 조회·다운로드는 그대로다. 없거나 다른 값이면 기동이 멈춘다. 설정값을 바꾼 것만으로는 중단이 아니다(계약 §12.1) |
| `PLATFORM_DOCUMENT_HUB_CORS_ALLOWED_ORIGINS` | 선택 | 웹 허용 출처를 쉼표로 나눈 목록. 정확한 주소만 받는다. 비우면 어떤 출처도 허용하지 않는다 |

- 비밀값은 환경 변수에 넣지 않는다. 이 실행 단위는 비밀값을 읽지 않는다.
- 값이 비었거나 형식이 틀리면 기동이 멈추고, 오류 메시지에는 변수 이름만 나온다.

## 별칭

| 별칭 | 호출하는 쪽 | 처리 |
|---|---|---|
| `web` | API Gateway (허용된 경로만) | HTTP 처리. 계정은 `Authorization` 헤더로 Identity에서 확인한다 |
| `mcp` | MCP 서버 (IAM으로만 호출) | AI 진입. 여섯 동작만 받는다 |

- 경로는 호출된 함수의 별칭으로만 나눈다. 요청 내용으로는 나누지 않는다.
- 별칭이 없거나, `$LATEST`이거나, 다른 이름이면 어느 경로로도 보내지 않고 거부한다.

## 시험

- 단위 시험: `./gradlew -p platform-core :app:test --tests '*ExecutionUnit*' --tests '*DocumentHub*'`
- Lambda 시험: `./gradlew -p platform-core :app:lambdaTestTask`
- 통합 시험(실제 DynamoDB Local)은 Docker가 필요하다. Docker가 없는 환경에서는 실행하지 않는다.

## DEV 자동 배포 호출 (RPL-633, 기본 꺼짐)

- 호출 워크플로: `.github/workflows/dev-document-hub-release.yml`. 되돌리기: `.github/workflows/dev-document-hub-rollback.yml`(사람이 수동 실행).
- **켜면 dev push마다 시험·빌드가 돈다. 배포마다 검토자 승인은 없다.** 경로 필터를 두지 않는다. 공용 ZIP에는 identity·shared-ai 등 다른 모듈도 들어가므로, 문서 경로만 보면 실제 배포 입력이 바뀐 커밋이 빠진다. 시험·빌드 중에 더 새 커밋이 병합되면 `superseded`로 끝난다.
- 공용 배포 본체는 `ranikun-labs/platform-infra`의 `dev-lambda-release.yml`을 커밋 `412c089e18b2f91de3cac9dcca904140fddd0448`에 고정해 부른다. 이 커밋이 `document-hub`를 지원한다(`scripts/dev-lambda-release/lib.sh`). 고정 커밋을 바꾸면 그 커밋의 `docs/dev-lambda-release.md` 12절을 다시 읽는다.
- 켜기 전에 필요한 것(사람이 만든다. 이 변경은 아무것도 만들지 않았다):
  1. AWS(DEV 계정): 제품별 릴리스 역할 `dev-lambda-release-document-hub`, 아티팩트 버킷(버저닝 켜짐, 접두사 `dev-lambda/document-hub/`). 신뢰 정책의 `sub`는 `repo:ranikun-labs@<소유자 ID>/platform-services@<저장소 ID>:environment:dev-lambda`(숫자 ID는 GitHub 저장소 정보에서 확인해 넣는다), `job_workflow_ref`는 위 고정 커밋으로 맞춘다. 권한과 조건은 platform-infra `docs/dev-lambda-release.md` 8.2절.
  2. GitHub environment `dev-lambda`(공용, 저장소당 1개): 배포 브랜치 `dev`만 허용, 배포마다 검토자 승인 없음. 없으면 보호 규칙 없이 생길 수 있으므로 호출 전에 먼저 만든다. 이미 있으면 보호 규칙을 덮어쓰지 않는다.
  새 AWS 역할과 공용 환경을 적용하기 전에는 이 변경을 병합하지 않는다.
  3. platform-services 저장소 변수: `DEV_LAMBDA_RELEASE_ENABLED`(공용 스위치, 로그인 배포와 공유, 켤 때만 `true`), `DEV_LAMBDA_ARTIFACT_BUCKET`(공유 가능), `DEV_AWS_ACCOUNT_ID`, `AWS_REGION`.
  4. 역할 ARN 환경 변수(`DEV_LAMBDA_RELEASER_ROLE_ARN`)는 이 고정 커밋에서 쓰지 않는다. 공용 워크플로가 `dev-lambda-release-document-hub`를 계산하므로 따로 설정하지 않는다. 되돌리기도 같은 역할과 공용 환경 `dev-lambda`를 쓴다.
  5. 동시 실행과 웹 별칭 확인(12.3.1절, 2026-12-29부터 켜짐): 호출 워크플로는 `caller-dev-document-hub-release` 그룹으로 한 번에 한 실행만 한다(다른 제품 저장소의 같은 함수 변경은 막지 못하며, RevisionId 충돌이 마지막 방어선이다). 웹 확인은 문서 허브 동시 실행 상한(`reserved_concurrency`)이 1 이상이고 `release-iam`과 `release-boundaries`의 `document_hub_invoke_web_alias`가 모두 `true`일 때 동작한다. 셋 중 하나라도 되돌리면 배포가 `deployed_unverified`(실패)로 끝난다. 이 값은 Owner가 정한다. 권한은 `web` 별칭 ARN의 `lambda:InvokeFunction` 하나뿐이다. 이 문서 변경은 스위치를 켜지 않는다.
- 결과 해석: 성공은 `deployed`(새 버전을 별칭에 옮기고 공개 확인 통과)와 `already_deployed`(같은 파일이 이미 배포돼 있고 별칭을 옮기지 않았으며 공개 확인 통과)뿐이다. 문서 허브의 성공 판정은 `web` 별칭의 401 확인(12.3.1절)이다. 통과하면 `deployed`로 끝난다. 확인 권한이나 동시 실행 상한이 없으면(호출 거부, 429 등) 성공 배포도 `deployed_unverified`(실패)로 끝난다. 2026-12-29부터 켜져 있고 배포에서 통과했다(run 52542470896). 401 통과는 저장·조회와 mcp를 증명하지 않는다. 요약의 "배포 안 함"은 성공도 실패도 아니다.
- 상태 없이 실패하면 요약에 "쓰기 여부 확인 필요"가 붙는다. 중간에 멈췄을 수 있으므로 함수와 별칭을 먼저 확인한다.
- 옛 역할 변수 `DEV_LAMBDA_RELEASER_ROLE_ARN`의 값과 옛 환경은 이 변경으로 지우지 않는다. 되돌리기에 필요할 수 있으므로 남긴다.
- `already_at_target`(되돌리기 대상이 이미 현재 버전)과 `superseded`(dev에 더 새 커밋이 있어 이 실행은 별칭을 옮기지 않음)는 건너뜀이다. 성공으로 적지 않는다.
- 되돌리기: 되돌릴 게시 버전 번호와 사유를 적고 dev 브랜치에서 `dev-document-hub-rollback.yml`을 수동 실행한다. 스위치는 `DEV_LAMBDA_RELEASE_ENABLED`만 보며, 꺼져 있으면 되돌리지 않고 실패(exit 1)로 끝난다. 저장 형식이 바뀐 배포는 되돌리기 전에 옛 코드가 새 데이터를 읽어도 되는지 먼저 확인한다.
- 2026-12-29에 켰다. 끄고 켜는 결정은 Owner가 한다.

## 되돌리기 제약과 비상 복구 (RPL-647)

- 제약: 공용 스위치 `DEV_LAMBDA_RELEASE_ENABLED`를 끄면 배포뿐 아니라 되돌리기도 멈춘다. 되돌리기 workflow는 실행할 때마다 이 스위치를 읽고, 정확히 `true`가 아니면 되돌리지 않고 실패(exit 1)로 끝난다. 배포만 따로 멈추는 수단은 없다.
- 동시 실행: 호출 workflow의 시험·빌드는 되돌리기와 같은 시각에 돌 수 있다. 별칭을 옮기는 공용 workflow는 문서 허브 전체를 한 줄로 세우므로 배포와 되돌리기가 동시에 별칭을 옮기지 않는다. 대신 줄을 선 배포가 되돌린 뒤에 실행되면 별칭이 다시 새 버전으로 간다. 줄에서 기다리던 되돌리기가 더 늦게 온 배포에 밀려 취소될 수도 있다. 그래서 되돌리기 동안에는 dev 병합을 멈춘다.
- 비상 복구 절차 (스위치가 꺼진 상태에서 되돌려야 할 때):
  1. 두 workflow(`DEV document hub release (caller)`, `DEV document hub rollback (manual)`)의 진행·대기 실행을 확인한다. 시험·빌드 단계이거나 대기 중인 배포 실행은 아직 별칭을 옮기지 않았으므로 취소한다. `release` 작업이나 `rollback` 작업이 이미 시작됐으면 취소하지 않고 끝날 때까지 기다린다(최대 30분, 15분). 중간에 끊으면 별칭 상태를 알 수 없다. 남은 실행이 없음을 확인한 뒤 2단계로 간다.
  2. 스위치 `DEV_LAMBDA_RELEASE_ENABLED`를 정확히 `true`로 다시 켠다(Owner 결정). 이 순간부터 dev push는 배포를 시작할 수 있으므로, 되돌리기가 끝날 때까지 dev 병합을 멈춘다.
  3. `dev-document-hub-rollback.yml`을 dev 브랜치에서 수동 실행한다. 입력은 세 개다.
     - `rollback_version`: 되돌릴 게시 버전 번호(숫자만, `$LATEST` 불가). 직전 버전은 별칭을 마지막으로 옮긴 배포 실행에서 찾는다. 성공한 배포는 요약의 `(previous N)`에 있다. 실패했거나 확인되지 않은 배포는 요약에 없으므로 `release` 작업 로그의 `previous alias version recorded: N`을 본다. `already_deployed`나 `superseded`로 끝난 실행은 별칭을 옮기지 않았으므로 그 앞의 실행을 본다. 저장 형식이 바뀐 배포였다면 옛 코드가 새 데이터를 읽어도 되는지 먼저 확인한다. 두 별칭(`web`, `mcp`)이 이 버전으로 옮겨진다.
     - `reason`: 되돌리는 사유(한 줄, 200바이트 이하).
     - `confirm_config_diff`: 대상 버전과 현재 설정이 다를 때 사람이 확인했는지. 기본 `false`, 확인했으면 `true`.
     - 결과: 성공은 `rolled_back`이다. `already_at_target`은 두 별칭이 이미 그 버전이라 옮기지 않았다는 뜻이므로, 고른 버전이 맞는지 다시 본다. `superseded`는 배포에만 있는 결과다. 두 별칭의 시작 버전이 서로 다르면 공용 도구가 아무것도 바꾸지 않고 멈춘다. 이때는 이 절차로 되돌릴 수 없으므로 Owner에게 알린다.
  4. 별칭을 확인한다. `web`과 `mcp`가 같은 게시 버전을 가리키는지 본다. `rolled_back`이어도 공개 응답은 확인하지 않는다. 되돌리기 workflow는 401을 확인하지 않으므로, 로그인 없는 요청이 401로 거절되는지 사람이 확인한다(12.3.1절). 401 통과는 저장·조회와 mcp를 증명하지 않는다.
  5. 스위치를 켜 둔 채 dev 병합을 다시 시작하면 다음 dev push가 최신 코드를 다시 배포해 되돌린 결과를 덮는다. 고친 코드가 준비되기 전이면 병합을 다시 시작하기 전에 스위치를 끈다. 끄면 배포와 되돌리기가 함께 멈춘다. 배포를 다시 허용할지는 Owner가 정한다.

## 변경 이력

- RPL-647 (PR 260): 문서 허브 전용 스위치 `DEV_LAMBDA_RELEASE_DOCUMENT_HUB_ENABLED`를 배포·되돌리기 workflow에서 뺐다. 배포 제어는 `DEV_LAMBDA_RELEASE_ENABLED` 하나다. 계약 시험은 두 workflow 안에서 이 이름이 없는지만 확인한다.
- 저장소 변수 `DEV_LAMBDA_RELEASE_DOCUMENT_HUB_ENABLED`는 PR 260 병합과 그 배포 실행이 끝나고, 대기 중인 실행이 없음을 확인한 뒤 지운다. 되돌려야 하면 변수를 먼저 다시 만든다.
