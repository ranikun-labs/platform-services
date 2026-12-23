package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 세션을 처음 열 때 refresh family와 함께 기록할 값(인증 계약 L.8, RPL-557).
 *
 * @param audit 세션을 여는 트랜잭션에 함께 쓸 감사. 이메일 로그인은 null
 * @param credentialVersion 비밀번호를 확인할 때 읽은 자격증명 버전(부록 P.5). 세션을 여는 트랜잭션에서 그대로인지 확인한다.
 *                          비밀번호를 쓰지 않은 로그인은 null
 */
public record SessionOpening(Audit audit, Long credentialVersion) {

    /** 추가 감사가 없는 세션. */
    public static final SessionOpening PLAIN = new SessionOpening(null, null);

    public SessionOpening(Audit audit) {
        this(audit, null);
    }

    /** 비밀번호 로그인. 버전을 모르면 만들 수 없다. */
    public static SessionOpening password(Long credentialVersion) {
        if (credentialVersion == null) {
            throw new IllegalStateException("password login needs the checked credential version");
        }
        return new SessionOpening(null, credentialVersion);
    }

    /**
     * @param action 고정 사건 이름
     * @param entry  진입 종류: web 또는 connect
     */
    public record Audit(String action, String entry) {
    }
}
