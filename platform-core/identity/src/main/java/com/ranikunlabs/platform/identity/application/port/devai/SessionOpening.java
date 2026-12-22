package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 세션을 처음 열 때 refresh family와 함께 기록할 값(인증 계약 L.8, RPL-557).
 *
 * @param audit 세션을 여는 트랜잭션에 함께 쓸 감사. 이메일 로그인은 null
 */
public record SessionOpening(Audit audit) {

    /** 추가 감사가 없는 세션. */
    public static final SessionOpening PLAIN = new SessionOpening(null);

    /**
     * @param action 고정 사건 이름
     * @param entry  진입 종류: web 또는 connect
     */
    public record Audit(String action, String entry) {
    }
}
