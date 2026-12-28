package com.ranikunlabs.platform.identity.application.port.devai;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 비밀번호 재설정 저장소(인증 계약 부록 P). 가입 인증 코드와 행·횟수를 나눠 쓴다.
 * 모든 판정은 저장된 시각으로 한다. 저장소 장애는 AccountStatusStoreException이다.
 */
public interface PasswordResetStore {

    /** 요청 처리에 쓰는 저장소를 계정과 무관하게 확인한다. 아무것도 남기지 않는다. */
    void requireAvailable();

    /** 이메일 잠금의 현재 주인. 인증을 마쳤고 ACTIVE인 계정만 돌려준다. */
    Optional<Account> activeOwner(String normalizedEmail);

    /**
     * @param loginId 이용자가 정한 로그인 아이디. 비밀번호가 없는 계정(Google 가입)과 서버가 아이디를 만든 계정(RPL-673)은 null이다.
     *                서버가 만든 아이디는 저장소 밖으로 내보내지 않는다
     */
    record Account(UUID accountId, String email, String loginId, boolean hasPassword) {

        /** 이용자가 아이디를 정한 계정이거나, 아이디와 비밀번호가 모두 없는 계정. */
        public Account(UUID accountId, String email, String loginId) {
            this(accountId, email, loginId, loginId != null);
        }

        @Override
        public String toString() {
            return "Account[redacted]";
        }
    }

    Optional<Code> readCode(UUID accountId);

    record Code(String hash, long expiresAt, int attempts, boolean consumed) {
        @Override
        public String toString() {
            return "Code[redacted]";
        }
    }

    /**
     * 새 코드를 저장한다. 이전 코드는 그 순간 무효다. 읽은 뒤 이전 코드가 바뀌었으면(시도 증가 포함) 쓰지 않고 false다.
     *
     * @param previous 읽은 이전 코드. 없었으면 null
     */
    boolean replaceCode(UUID accountId, Code previous, Code next, Instant now);

    /**
     * 비교 전에 시도를 1 올리고 그 순간의 코드를 돌려준다. 코드가 없거나 만료·사용·상한이면 올리지 않고 빈 값이다.
     */
    Optional<Code> reserveCodeAttempt(UUID accountId, int maxAttempts, Instant now);

    /** 이메일별 확인 시도. 계정이 없는 이메일도 같은 방식으로 센다. 상한이면 false다. */
    boolean reserveEmailAttempt(String normalizedEmail, Instant now);

    /** 이메일별 발송 한도(간격과 하루 통수). 되돌리지 않는다. 한도에 닿았으면 false다. */
    boolean reserveEmailSend(String normalizedEmail, Instant now);

    /** 재설정 메일의 하루 전체 한도. 예약했으면 오늘 몇 번째인지, 한도에 닿았으면 빈 값이다. */
    Optional<Integer> reserveDailyMail(int limit, Instant now);

    /**
     * 비밀번호 변경을 한 번에 확정한다(부록 P.5): 코드 소비, 비밀번호 교체, 로그인과 AI 연결 무효, 이메일 잠금 확인,
     * 로그인 잠금 초기화, 감사. 하나라도 어긋나면 아무것도 바뀌지 않는다.
     *
     * @return 새 로그인이 가능해질 때까지 남은 초. 조건이 맞지 않아 바꾸지 않았으면 빈 값이다
     */
    Optional<Long> changePassword(Change change);

    record Change(Account account, String codeHash, int maxAttempts, String passwordHash, Instant now) {
        @Override
        public String toString() {
            return "Change[redacted]";
        }
    }

    enum AuditEvent { DEV_AI_PASSWORD_RESET_REQUESTED, DEV_AI_PASSWORD_RESET_LOCKED }

    /** 변경 트랜잭션 밖의 감사. 이메일, 아이디, 코드, 비밀번호와 그 해시는 남기지 않는다. */
    void audit(UUID accountId, AuditEvent event, Instant now);
}
