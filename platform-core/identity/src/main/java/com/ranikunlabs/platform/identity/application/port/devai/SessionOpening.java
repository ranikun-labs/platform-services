package com.ranikunlabs.platform.identity.application.port.devai;

import com.ranikunlabs.platform.identity.core.LoginEvidence;

import java.util.Objects;

/**
 * 세션을 처음 열 때 refresh family와 함께 기록할 값(인증 계약 부록 M.3·M.4, RPL-557).
 *
 * @param login 이 로그인의 증거. 최근 인증 시각을 확인하지 못했으면 그 값이 비어 있다
 * @param audit 세션을 여는 트랜잭션에 함께 쓸 감사. 이메일 로그인은 null
 */
public record SessionOpening(LoginEvidence login, Audit audit) {

    /** 증거도 추가 감사도 없는 세션. 연결 동의에는 쓸 수 없다. */
    public static final SessionOpening PLAIN = new SessionOpening(LoginEvidence.NONE, null);

    public SessionOpening {
        Objects.requireNonNull(login);
    }

    /**
     * @param action 고정 사건 이름
     * @param entry  진입 종류: web 또는 connect
     * @param reason 고정 사유 코드. 없으면 null
     */
    public record Audit(String action, String entry, String reason) {
    }
}
