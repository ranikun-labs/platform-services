package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Finance 이용 자격 이관 규칙(RPL-565 G-7, 계약 문서 §3.19).
 *
 * <p>원천 {@code external_identities}의 {@code provider = 'finance-reference'} 행은 외부 로그인이 아니라 Finance 이용 자격이다.
 * 항목 모양은 회원 서비스 코드와 명세 §1.2b를 따른다.
 *
 * <p>회수 판정은 회수 목록 한 덩어리({@link RevocationList})로만 받는다. 목록에 완전성 표식이 있고, 계정별 답은 그 목록에서만 나온다.
 * 기본 입력({@link #UNKNOWN_SOURCE})은 불완전 목록이라 모든 계정이 모름이다.
 */
public final class IdentityFinanceEntitlement {

    /** 원천 provider 값. 외부 로그인 provider와 섞이지 않게 이 값만 자격으로 본다. */
    public static final String PROVIDER = "finance-reference";
    /** 회원 서비스 읽기·부여 코드와 같은 정렬 키. */
    public static final String SK = "ENT#FINANCE_HARNESS";
    public static final String STATE = "state";
    public static final String STATE_GRANTED = "GRANTED";
    public static final String STATE_REVOKED = "REVOKED";
    /** 이관이 쓴 자격의 출처. 부여 코드가 쓰는 {@code operator}와 구분한다. */
    public static final String SOURCE = "finance-reference";
    public static final String SOURCE_ATTRIBUTE = "source";
    public static final String GRANTED_AT = "grantedAt";
    public static final String GRANTED_AT_MICROS = "grantedAtMicros";
    public static final String REVOKED_AT = "revokedAt";

    /** 회수 판정 세 가지. {@link #UNKNOWN}은 쓰지 않는다는 뜻이다. */
    public enum Verdict {
        REVOKED,
        NOT_REVOKED,
        UNKNOWN
    }

    /**
     * 계정 하나의 답. 생성자가 형식을 강제한다: {@code REVOKED}에는 회수 시각(epoch 초)이 반드시 있고,
     * {@code NOT_REVOKED}와 {@code UNKNOWN}에는 회수 시각이 없다. 시각 없는 회수 답은 만들 수 없다.
     */
    public record Answer(Verdict verdict, Long revokedAtEpochSeconds) {
        public Answer {
            Objects.requireNonNull(verdict, "verdict");
            if (verdict == Verdict.REVOKED && revokedAtEpochSeconds == null) {
                throw new IllegalArgumentException("REVOKED answer requires revokedAt");
            }
            if (verdict != Verdict.REVOKED && revokedAtEpochSeconds != null) {
                throw new IllegalArgumentException("revokedAt is only allowed with REVOKED");
            }
        }

        public static Answer notRevoked() {
            return new Answer(Verdict.NOT_REVOKED, null);
        }

        public static Answer revoked(long revokedAtEpochSeconds) {
            return new Answer(Verdict.REVOKED, revokedAtEpochSeconds);
        }

        public static Answer unknown() {
            return new Answer(Verdict.UNKNOWN, null);
        }
    }

    /**
     * 회수 목록 한 덩어리. {@code complete}가 거짓이면 목록 전체가 믿을 수 없다는 뜻이고, 모든 계정 답이 모름이다.
     * {@code revokedAtByAccount}는 회수된 계정과 목록의 회수 시각(epoch 초)이다. 해제 표시는 이 목록 형식에 아직 없다(O-28).
     */
    public record RevocationList(boolean complete, Map<UUID, Long> revokedAtByAccount) {
        public RevocationList {
            revokedAtByAccount = Map.copyOf(Objects.requireNonNull(revokedAtByAccount, "revokedAtByAccount"));
            if (!complete && !revokedAtByAccount.isEmpty()) {
                throw new IllegalArgumentException("an incomplete list must not carry entries");
            }
        }

        public static RevocationList incomplete() {
            return new RevocationList(false, Map.of());
        }

        public static RevocationList complete(Map<UUID, Long> revokedAtByAccount) {
            return new RevocationList(true, revokedAtByAccount);
        }

        /** 이 목록에서 계정 하나의 답. 불완전하면 모름이다. */
        public Answer answerFor(UUID accountId) {
            if (!complete) {
                return Answer.unknown();
            }
            Long revokedAt = revokedAtByAccount.get(accountId);
            return revokedAt == null ? Answer.notRevoked() : Answer.revoked(revokedAt);
        }

        /** 목록에는 있지만 원천에 Finance 행이 없는 계정 수. 불완전한 목록이면 셀 수 없다(empty). */
        public java.util.OptionalInt countNotInSource(Set<UUID> sourceFinanceAccounts) {
            if (!complete) {
                return java.util.OptionalInt.empty();
            }
            int count = 0;
            for (UUID id : revokedAtByAccount.keySet()) {
                if (!sourceFinanceAccounts.contains(id)) {
                    count++;
                }
            }
            return java.util.OptionalInt.of(count);
        }
    }

    /**
     * 한 번만 읽고 같은 목록을 돌려주는 입력. 이관 실행과 재비교가 실행 내내 같은 목록을 쓰게 한다.
     * 실행 뒤 재비교는 새 입력으로 다시 읽으므로, 실행 중 목록이 바뀌었으면 재비교가 잡는다.
     */
    public static RevocationSource once(RevocationSource source) {
        Objects.requireNonNull(source, "source");
        return new RevocationSource() {
            private RevocationList cached;

            @Override
            public synchronized RevocationList read() {
                if (cached == null) {
                    cached = Objects.requireNonNull(source.read(), "revocation list");
                }
                return cached;
            }
        };
    }

    /** 회수 목록 입력. 구현이 없으면 호출자가 {@link #UNKNOWN_SOURCE}를 쓴다. */
    @FunctionalInterface
    public interface RevocationSource {
        RevocationList read();
    }

    /** 기본 입력. 불완전 목록이므로 Finance 행이 있는 계정은 모두 거부된다. */
    public static final RevocationSource UNKNOWN_SOURCE = RevocationList::incomplete;

    private IdentityFinanceEntitlement() {
    }

    static boolean isFinance(ExternalRow external) {
        return PROVIDER.equals(external.provider());
    }

    /** 판정에 맞는 {@code state} 값. 모름이면 null이다. */
    static String stateOf(Verdict verdict) {
        return switch (verdict) {
            case REVOKED -> STATE_REVOKED;
            case NOT_REVOKED -> STATE_GRANTED;
            case UNKNOWN -> null;
        };
    }
}
