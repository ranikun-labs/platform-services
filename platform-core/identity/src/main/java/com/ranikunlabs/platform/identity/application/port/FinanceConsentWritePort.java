package com.ranikunlabs.platform.identity.application.port;

import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;

import java.util.UUID;

/**
 * Finance 동의 기록(인증 계약 부록 R.5). 계정이 ACTIVE이고 Finance 이용 자격이 GRANTED인 동안에만 쓴다.
 * 자격과 계정 상태는 바꾸지 않는다. 저장 결과를 알 수 없으면 예외다.
 */
public interface FinanceConsentWritePort {

    enum Result {
        RECORDED,
        /** 같은 버전의 기록이 이미 있다. 처음 기록을 그대로 둔다. */
        ALREADY_RECORDED,
        /** 계정 상태나 이용 자격이 맞지 않는다. 아무것도 쓰지 않았다. */
        REFUSED
    }

    Result record(UUID accountId, TermsConsent consent);
}
