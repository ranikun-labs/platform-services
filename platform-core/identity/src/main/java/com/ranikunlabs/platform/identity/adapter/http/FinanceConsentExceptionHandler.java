package com.ranikunlabs.platform.identity.adapter.http;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ranikunlabs.platform.identity.application.FinanceConsentException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Finance 로그인과 동의 요청의 약관 관련 응답(인증 계약 부록 R.5). 두 경로가 같은 코드를 쓴다. */
@RestControllerAdvice(assignableTypes = {FinanceReferenceAuthController.class, FinanceReferenceConsentController.class})
public class FinanceConsentExceptionHandler {

    /** @param data 지금 동의받을 약관 버전. 시행 중인 버전이 없으면 없다 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Body(int status, String message, Terms data) {
    }

    record Terms(String termsVersion) {
    }

    @ExceptionHandler(FinanceConsentException.class)
    ResponseEntity<Body> handle(FinanceConsentException refused) {
        return switch (refused.reason()) {
            case TERMS_UNAVAILABLE -> answer(HttpStatus.SERVICE_UNAVAILABLE, "finance_terms_unavailable", null);
            case AGREEMENT_MISSING -> answer(HttpStatus.BAD_REQUEST, "finance_agreement_missing", refused);
            case TERMS_CHANGED -> answer(HttpStatus.CONFLICT, "finance_terms_changed", refused);
            case CONSENT_REQUIRED -> answer(HttpStatus.FORBIDDEN, "finance_consent_required", refused);
        };
    }

    private static ResponseEntity<Body> answer(HttpStatus status, String code, FinanceConsentException refused) {
        return FinanceReferenceConsentController.noStore(status).body(new Body(status.value(), code,
                refused == null ? null : new Terms(refused.termsVersion())));
    }
}
