package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;
import java.util.UUID;

/**
 * 이메일 인증 저장소 포트(store=dynamodb). 코드는 해시만 저장한다.
 *
 * <p>{@link #confirm}은 한 Transact로 코드 소비, INACTIVE→ACTIVE(version+1), EMAIL# 잠금의 verifiedAt, 감사를 쓴다.
 * Open Beta(RPL-446): devAiAccess가 비어 있고 회수 미완료 표식이 없으면 같은 Transact에서 GRANTED를 쓴다.
 * 값이 이미 있거나 표식이 열려 있으면 인증만 완료하고 자격은 바꾸지 않는다.
 * 읽은 뒤 계정 상태·자격·표식이 바뀌면 다시 읽어 1회만 재판정하고, 그래도 경합하면 AccountStatusStoreException이다.
 */
public interface EmailVerificationStore {

    /** @param lastAttemptAt 마지막으로 시도를 예약한 시각(epoch seconds). 시도가 한 번도 없으면 0 */
    record PendingCode(String codeHash, long expiresAt, int attempts, long issuedAt, long lastAttemptAt) {
    }

    Optional<PendingCode> read(UUID accountId);

    /** 저장된 가입 표식(RPL-673). 원문은 없다. */
    record SignupMarker(String markerHash, long expiresAt) {
    }

    /** 이 계정의 가입 표식. 이용자가 로그인 ID를 정한 계정, 인증을 마친 계정, 읽을 수 없는 행은 빈 값이다. */
    Optional<SignupMarker> readSignupMarker(UUID accountId);

    /**
     * 코드를 새로 쓴다(이전 코드는 대체). 누적 시도 횟수는 보통 되돌리지 않고 읽은 값({@code expectedAttempts})을 이어받는다
     * (재발급으로 시도 상한을 우회하지 못하게 한다). 임시 제한 시간이 지난 뒤에만 서비스가 {@code writtenAttempts}를 0으로 낮춘다.
     * 읽은 상태 그대로일 때만 쓴다: {@code previousIssuedAt}이 null이면 행이 없어야 하고,
     * 아니면 저장된 {@code issuedAt}과 시도 횟수가 읽은 값과 같아야 한다(동시 재발급이 쿨다운을 우회해 메일이 여러 통 나가지 않게 한다).
     *
     * @return 쓰면 true. 그 사이 다른 요청이 시도 횟수를 올려 조건이 어긋나면 false(코드를 보내지 않는다)
     */
    boolean issue(UUID accountId, String codeHash, long issuedAt, long expiresAt, int expectedAttempts, int writtenAttempts,
                  long lastAttemptAt, Long previousIssuedAt);

    /**
     * 코드를 비교하기 전에 시도 1회를 원자적으로 예약한다(UpdateItem attempts+1, lastAttemptAt=now). 코드 행이 있고 소비·만료되지 않았고
     * 시도 횟수가 상한 미만일 때만 성공한다. 동시 요청이 몇 건이든 성공 횟수는 상한을 넘지 않는다.
     *
     * @return 예약했으면 true. false면 즉시 거부한다
     */
    boolean reserveAttempt(UUID accountId, int maxAttempts, long now);

    /**
     * 같은 이메일(색인 기준)의 인증 코드 확인 실패 총량이 기간 안에서 상한에 닿았는지 본다(읽기 전용). 계정·코드·잠금 해제·재가입과 무관하다.
     * 닿았으면 서비스는 새 코드를 발급·발송하지 않는다.
     *
     * @param windowSeconds 기간 길이. 기간은 첫 시도 시각에서 시작해 고정이다(슬라이딩이 아니다)
     */
    boolean emailAttemptsExhausted(String email, long now, int limit, long windowSeconds);

    /**
     * 확인 시도 1회를 이메일 단위 총량에 원자적으로 기록한다. 기간 안 횟수가 상한 미만일 때만 1 증가하므로 상한을 넘지 않는다.
     * 기간이 끝났거나 행이 없으면 새 기간을 연다.
     *
     * @return 기록했으면 true. false면 상한에 닿아 확인을 거부한다(코드 비교 전)
     */
    boolean reserveEmailAttempt(String email, long now, int limit, long windowSeconds);

    /** 가입 표식이 없는 계정(이용자가 로그인 ID를 정한 계정)의 확인. */
    default ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts) {
        return confirm(accountId, codeHash, maxAttempts, null);
    }

    /**
     * @param markerHash 확인을 마칠 가입 표식의 해시. 같은 Transact에서 저장된 표식이 이 값이고 만료 전인지 다시 보고, 해시와 만료 시각을 지운다.
     *                   null이면 표식을 다루지 않는다
     */
    ConfirmResult confirm(UUID accountId, String codeHash, int maxAttempts, String markerHash);

    enum ConfirmResult {
        CONFIRMED,
        /** 코드·횟수·만료·계정 상태 조건이 맞지 않았다(원인은 구분하지 않는다). */
        REJECTED
    }
}
