# RPL-559 Identity 통합 준비

이 기록은 PostgreSQL Identity의 DynamoDB 이전을 준비하는 작업 기록이다. 인증 계약이나 배포·이관 절차의 승인을 대신하지 않는다.

## 비교 기준

| 저장소 | dev | Identity 에픽 |
| --- | --- | --- |
| platform-services | `32edb11d08e04cc3af026627481cd03bcffa87cc` | `69598276ebfbdae7a3c9db38402c0464ce7a7b05` |
| harness-foundation-docs | `04a590d647b8ebcf8fc9a42229825b3b51e10523` | `57547f44c9b0116b7f6e8934b63c9c99c42ef63b` |

## 통합 후보

서비스 저장소의 모의 병합에서 탈퇴 런북, 탈퇴 도구 시험, DEV 배포 계약 시험의 충돌 3건을 격리 Worktree에서 해소했다. 병합 커밋을 생성하기 전에 아래 구현·문서 결정을 마쳐야 한다.

| 남은 충돌 | 위임 뒤 통합할 조건과 검증 |
| --- | --- |
| DynamoAccountRegistrationAdapter, DevAiSignupService, GoogleSignupService | 서버가 발급한 가입 마커와 기존 미인증 이메일의 잠금 규칙을 모두 보존한다. 같은 트랜잭션의 항목 순서와 취소 사유를 검증하고 마커 불일치에서 쓰기가 없음을 확인한다. |
| DynamoEmailVerificationAdapter, DevAiEmailVerificationService | 검증 성공 시 가입 마커 정리와 기존 미인증 이메일의 검증 차단을 함께 보존한다. 불일치·재시도·성공에서 호출자 기준 최소 응답 시간의 적용을 확인한다. |
| DynamoTermsConsent, TermsConsent | 제품·연령 기준과 사용자에게 표시한 약관·고지의 문서 해시를 보존한다. 제품별 동의 레코드 왕복과 필수 필드 누락을 검증한다. |
| Foundation 인증 계약 및 결정 기록 | 문서 허브 삭제와 Finance 회수 보존에 동일하게 사용된 N.10 번호를 분리한다. 겹치는 부록 번호와 교차 참조를 검증하고, 양쪽 결정 기록의 승인·발효 상태를 보존한다. |

인증·권한·계정 상태·탈퇴 구현과 계약 해결은 명시적 위임 이후 진행한다. 기존 Toolkit의 내보내기, 체크포인트, 대상 쓰기, 재비교·롤백 포트를 재사용한다.

## 합성 검증

- 에픽 고정 커밋에서 기존 Finance 이용 자격 매핑, 이전 검증기, 정·역변환 및 상태 쓰기 속도 단위 시험 76건 통과. Gradle 플러그인 및 의존성 해결이 로컬에서 지연되어 Java 21용 ECJ와 JUnit Console로 선택 실행했다.
- 서비스 통합 후보의 DEV 배포 계약 시험과 합성 삭제 속도 제한 시험 11건 통과.
- 전체 DynamoDB Local·PostgreSQL 왕복, checkpoint 저장소·재개, 실제 데이터 이전과 복구는 별도 검증이다. 이 기록의 시험에는 AWS·운영 데이터가 사용되지 않았다.
