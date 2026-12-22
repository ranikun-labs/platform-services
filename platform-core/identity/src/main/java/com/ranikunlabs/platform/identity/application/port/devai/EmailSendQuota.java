package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 한 이메일 주소로 보내는 메일 수의 상한(RPL-450). 요청 IP·계정과 무관하게 주소 하나로 합산한다.
 * 상한과 기간은 구현 한 곳에만 둔다. 주소로 메일을 보내는 경로는 발송 직전에 이 예약을 거친다.
 */
@FunctionalInterface
public interface EmailSendQuota {

    /** 상한 기본값(통). */
    int DEFAULT_LIMIT = 10;
    /** 가입 안내 메일만의 상한(통). 같은 안내를 반복해 보낼 이유가 없고, 안내에는 재발송 간격이 없다(RPL-621). */
    int SIGNUP_NOTICE_LIMIT = 1;
    /** 기간(24시간). 첫 발송에서 시작하는 고정 기간이다. */
    long WINDOW_SECONDS = 86_400;

    /**
     * 발송 1통을 원자적으로 예약한다. 예약은 되돌리지 않으므로 이후 발송이 실패해도 한도에 포함된다.
     * 저장소 장애는 AccountStatusStoreException이며, 호출자는 발송하지 않는다.
     *
     * @return 예약했으면 true. false면 상한에 닿았으므로 보내지 않는다
     */
    boolean reserve(String normalizedEmail);
}
