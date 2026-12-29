# Dev AI 비밀번호 재설정 운영 문서 (RPL-631)

이메일로 가입한 Dev AI 이용자가 메일로 받은 코드로 새 비밀번호를 정하는 기능이다. Dev AI 인증이 켜져 있고 하루 메일 한도가 정해져 있으면 항상 제공한다(RPL-673).
규칙의 정본은 `platform-v2-auth-contract.md` 부록 P다. 배포, 설정 변경, 권한 변경은 각각 따로 승인받는다.

## 설정

| 환경변수 | 필수 | 뜻 |
|---|---|---|
| `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_DAILYMAILLIMIT` | 예 | 재설정 메일의 하루 전체 한도. 비용과 남용을 막는 값이다. 하루의 기준은 UTC라 한국 시간 오전 9시에 다시 센다. 기본값이 없다. 없거나 1보다 작거나 숫자가 아니면 재설정만 닫힌다 |
| `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_MAILTIMEOUTMILLIS` | 아니오(기본 900) | 메일 호출의 최대 대기 시간. 처리 여유 500을 더한 값이 `PLATFORM_IDENTITY_DEVAIAUTH_VERIFICATIONMINRESPONSEMILLIS`(기본 1500)보다 작지 않으면 재설정만 닫힌다. 여유는 저장소 호출 최대 14번을 한 번에 35ms로 잡은 추정이며 DEV 측정으로 확인한다 |

`PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_ENABLED` 는 더 이상 읽지 않는다. 어떤 값으로 남아 있어도 기동과 동작에 영향이 없다.
다만 이전 서버 버전은 이 값을 읽는다. 배포와 함께 지우지 말고, 새 버전이 안정된 뒤 정리한다. 배포 순서와 되돌리기는 `dev-ai-auth-config.md` 의 "Features that need no switch" 를 따른다.

위 두 값을 쓸 수 없으면 서버는 기동하고, 재설정 두 경로만 404로 닫힌다. 로그인과 가입은 그대로다.
이때 기동 로그에 오류 `PASSWORD_RESET_CLOSED` 와 문제가 된 설정 이름이 한 번 남는다. 배포 뒤 이 줄이 없는지 확인하고, 알림에 연결한다.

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

앞의 네 행은 계정 삭제 도구가 처리할 수 있어야 한다. 도구가 이 이름을 모르면 삭제를 거부하므로, 이 서버를 배포하기 전에 도구부터 맞춘다.
새 IAM 동작은 쓰지 않는다(`GetItem`, `PutItem`, `UpdateItem`, `ConditionCheckItem`, `ses:SendEmail`).

## 바뀌는 순간 일어나는 일

- 한 트랜잭션으로 코드를 소비하고, 비밀번호를 바꾸고, 계정의 폐기 시각 두 개를 올리고, 로그인 잠금을 풀고, 감사를 남긴다.
- 옛 로그인의 갱신과 AI 연결은 폐기 시각 비교로 거부된다. 기기별 갱신 기록은 다음에 제시될 때 닫히거나 `ttl` 로 정리된다.
- 이미 발급된 웹 access 는 회수하지 않는다. 자기 만료(최대 30분)까지 남을 수 있다.
- 새 로그인은 응답의 `loginAvailableAfter` 초가 지나야 된다. 서버 시계 오차 값에 1초를 더한 값이다.

## 열기 전 확인

재설정이 아직 열리지 않은 환경에서는, 이 서버를 하루 메일 한도와 함께 배포하는 순간 열린다. 배포 전에 확인한다.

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

재설정만 급히 닫아야 하면 하루 메일 한도 값을 비운다. 로그인은 계속된다.
한도를 비운 상태에서 이전 서버 버전으로 되돌리기 전에는, 한도를 유효한 값으로 되돌리거나 `PLATFORM_IDENTITY_DEVAIAUTH_PASSWORDRESET_ENABLED` 를 `false` 로 바꾼다. 그러지 않으면 이전 버전이 기동하지 않아 로그인까지 멈춘다.
이 주의는 지금 설정으로 이전 코드를 새로 게시할 때 적용된다. 이미 게시된 Lambda 버전은 게시할 때의 환경 변수를 그대로 가지므로, 별칭을 그 버전으로 옮기는 되돌리기는 지금 비운 한도의 영향을 받지 않는다.
이미 게시된 버전으로 별칭을 옮기기 전에 그 버전의 설정을 확인한다. 지금 닫아 둔 기능(신규 가입, 재설정)이 열려 있던 버전이면 옮기지 말고, 닫는 설정으로 새로 게시한다.
이미 바뀐 비밀번호와 폐기 시각은 되돌리지 않는다.

## 로그 코드

| 코드 | 뜻 |
|---|---|
| `PASSWORD_RESET_CLOSED` | 설정값을 쓸 수 없어 재설정이 닫힌 채 기동했다. 알림 대상 |
| `PASSWORD_RESET_MAIL_LIMIT_80_PERCENT`, `PASSWORD_RESET_MAIL_LIMIT_REACHED` | 하루 전체 한도의 80%, 100%. 알림 대상 |
| `PASSWORD_RESET_STORE_UNAVAILABLE`, `_KEY_UNAVAILABLE`, `_MAIL_UNAVAILABLE`, `_CHANGE_UNAVAILABLE` | 503 으로 끝난 요청 |
| `PASSWORD_RESET_REQUEST_STEP_FAILED`, `_CONFIRM_STEP_FAILED`, `_CODE_MAIL_FAILED`, `_GOOGLE_NOTICE_FAILED` | 이용자에게는 평소 응답으로 보이는 실패. 알림 대상 |
| `PASSWORD_RESET_CHANGED_MAIL_FAILED`, `PASSWORD_RESET_AUDIT_FAILED` | 처리는 끝났고 완료 메일이나 감사만 실패 |

로그에는 고정 코드와 예외 종류만 남는다. 이메일, 아이디, 코드, 비밀번호, 계정 ID 는 남기지 않는다.
