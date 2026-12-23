# Dev AI 비밀번호 재설정 운영 문서 (RPL-631)

이메일로 가입한 Dev AI 이용자가 메일로 받은 코드로 새 비밀번호를 정하는 기능이다. 기본은 꺼짐이다.
규칙의 정본은 `platform-v2-auth-contract.md` 부록 P다. 켜기, 배포, 권한 변경은 각각 따로 승인받는다.

## 설정

| 환경변수 | 필수 | 뜻 |
|---|---|---|
| `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_ENABLED` | 아니오(기본 `false`) | 꺼져 있으면 두 경로는 404다. 신규 가입 스위치와는 관계없다 |
| `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_DAILYMAILLIMIT` | 켤 때 필수 | 재설정 메일의 하루 전체 한도. 하루의 기준은 UTC라 한국 시간 오전 9시에 다시 센다. 값이 정해지지 않아 기본값이 없다. 없거나 1보다 작으면 기동하지 않는다 |
| `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_MAILTIMEOUTMILLIS` | 아니오(기본 900) | 메일 호출의 최대 대기 시간. 처리 여유 500을 더한 값이 `PLATFORM_IDENTITY_DEVAIAUTH_VERIFICATIONMINRESPONSEMILLIS`(기본 1500)보다 작지 않으면 기동하지 않는다. 여유는 저장소 호출 최대 14번을 한 번에 35ms로 잡은 추정이며 DEV 측정으로 확인한다 |

테이블, 키, 발신 주소, 허용 Origin, 최소 응답 시간, 서버 시계 오차(`PLATFORM_IDENTITY_ACCOUNT_STATUS_*`)는 기존 설정을 그대로 쓴다.
코드 유효 시간, 시도와 발송 한도, 주소별 한도는 계약 값이라 코드에 고정했다.

## 저장하는 기록 (identity 테이블)

| pk | sk | 내용 | 정리(`ttl`) |
|---|---|---|---|
| `ACCT#<계정>` | `PWRESETCODE` | 코드의 HMAC, 만료, 시도 횟수, 사용 시각 | 만료 1일 뒤 |
| `EMAIL#<색인>` | `PWRESETATTEMPTS` | 24시간 확인 시도(20회) | 기간 끝 |
| `EMAIL#<색인>` | `PWRESETSENDS` | 24시간 발송(5통) | 기간 끝 |
| `EMAIL#<색인>` | `PWRESETGAP` | 발송 간격(60초) | 기간 끝 |
| `MAILLIMIT#PWRESET` | `DAY#<UTC 날짜>` | 하루 전체 발송 수 | 그날이 끝나고 1일 뒤 |

앞의 네 행은 계정 삭제 도구가 처리할 수 있어야 한다. 도구가 이 이름을 모르면 삭제를 거부하므로, 기능을 켜기 전에 도구부터 맞춘다.
새 IAM 동작은 쓰지 않는다(`GetItem`, `PutItem`, `UpdateItem`, `ConditionCheckItem`, `ses:SendEmail`).

## 바뀌는 순간 일어나는 일

- 한 트랜잭션으로 코드를 소비하고, 비밀번호를 바꾸고, 계정의 폐기 시각 두 개를 올리고, 로그인 잠금을 풀고, 감사를 남긴다.
- 옛 로그인의 갱신과 AI 연결은 폐기 시각 비교로 거부된다. 기기별 갱신 기록은 다음에 제시될 때 닫히거나 `ttl` 로 정리된다.
- 이미 발급된 웹 access 는 회수하지 않는다. 자기 만료(최대 30분)까지 남을 수 있다.
- 새 로그인은 응답의 `loginAvailableAfter` 초가 지나야 된다. 서버 시계 오차 값에 1초를 더한 값이다.

## 켜기 전 확인

1. OAuth 서버의 핸드오프 소비와 Grant 발급이 폐기 시각을 비교하는 버전으로 배포돼 있다.
2. Identity 서버의 연결 동의·해제 경로가 access 발급 시각을 폐기 시각과 비교하는 버전으로 배포돼 있다.
3. 삭제 도구가 위 기록을 처리한다.
4. API Gateway 가 `/api/v1/auth/dev-ai/password-reset/request` 와 `/api/v1/auth/dev-ai/password-reset/confirm` 의 `POST`·`OPTIONS` 를 Identity Lambda 로 보낸다.
5. OAuth Lambda 역할의 계정 상태 테이블 `dynamodb:ConditionCheckItem` 이 코드뿐 아니라 실제 AWS 에 적용돼 있다.
6. P-T17–P-T20 을 통과한다.
7. P-T1, P-T18, P-T19, P-T32 를 실제 환경에서 확인한다.
8. DEV 에서 계정 종류별 응답 시간을 30회 이상 재고 분포가 갈리지 않음을 확인한다(P-T4).
   막 깨어난 상태와 데워진 상태를 나눠 재고, 첫 메일 발송이 시간 제한에 끊긴 비율도 함께 확인한다.
9. 아래 알림을 연결한다.

끌 때는 스위치만 내린다. 이미 바뀐 비밀번호와 폐기 시각은 되돌리지 않는다.

## 로그 코드

| 코드 | 뜻 |
|---|---|
| `PASSWORD_RESET_MAIL_LIMIT_80_PERCENT`, `PASSWORD_RESET_MAIL_LIMIT_REACHED` | 하루 전체 한도의 80%, 100%. 알림 대상 |
| `PASSWORD_RESET_STORE_UNAVAILABLE`, `_KEY_UNAVAILABLE`, `_MAIL_UNAVAILABLE`, `_CHANGE_UNAVAILABLE` | 503 으로 끝난 요청 |
| `PASSWORD_RESET_REQUEST_STEP_FAILED`, `_CONFIRM_STEP_FAILED`, `_CODE_MAIL_FAILED`, `_GOOGLE_NOTICE_FAILED` | 이용자에게는 평소 응답으로 보이는 실패. 알림 대상 |
| `PASSWORD_RESET_CHANGED_MAIL_FAILED`, `PASSWORD_RESET_AUDIT_FAILED` | 처리는 끝났고 완료 메일이나 감사만 실패 |

로그에는 고정 코드와 예외 종류만 남는다. 이메일, 아이디, 코드, 비밀번호, 계정 ID 는 남기지 않는다.
