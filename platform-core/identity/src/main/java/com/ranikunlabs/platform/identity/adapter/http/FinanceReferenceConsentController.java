package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.adapter.http.dto.response.ApiResponse;
import com.ranikunlabs.platform.identity.adapter.http.dto.response.FinanceReferenceAccessTokenResponse;
import com.ranikunlabs.platform.identity.application.FinanceReferenceAccessService;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.IssuedFinanceReferenceAccessToken;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.format.DateTimeFormatter;

/**
 * Finance 최초 이용 동의(인증 계약 부록 R.5, RPL-559). 동의를 기록하고 같은 요청에서 로그인까지 마친다.
 * 본문 모양과 길이는 {@link FinanceReferenceRequestBodyLimitFilter}가 먼저 검사한다. 동의를 저장하는 저장소에서만 등록한다.
 */
@RestController
@RequestMapping(FinanceReferenceConsentController.PATH)
public final class FinanceReferenceConsentController {

    public static final String PATH = "/api/v1/auth/finance-reference/consent";

    record Request(String userId, String password, boolean termsAgreed, String termsVersion) {
    }

    private final FinanceReferenceAccessService service;

    public FinanceReferenceConsentController(FinanceReferenceAccessService service) {
        this.service = service;
    }

    @PostMapping
    ResponseEntity<ApiResponse<FinanceReferenceAccessTokenResponse>> agree(@RequestBody Request request) {
        try {
            IssuedFinanceReferenceAccessToken issued = service.agreeAndAuthenticate(
                    request.userId(), request.password(), request.termsAgreed(), request.termsVersion());
            return noStore(HttpStatus.OK).body(ApiResponse.ok(new FinanceReferenceAccessTokenResponse(
                    issued.value(), "Bearer", DateTimeFormatter.ISO_INSTANT.format(issued.expiresAt()))).getBody());
        } catch (InvalidCredentialsException rejected) {
            return noStore(HttpStatus.UNAUTHORIZED).body(ApiResponse.of(HttpStatus.UNAUTHORIZED, "Invalid credentials."));
        } catch (AccountStatusStoreException unavailable) {
            return noStore(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.of(HttpStatus.SERVICE_UNAVAILABLE, "identity_verification_unavailable"));
        }
    }

    static ResponseEntity.BodyBuilder noStore(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache");
    }
}
